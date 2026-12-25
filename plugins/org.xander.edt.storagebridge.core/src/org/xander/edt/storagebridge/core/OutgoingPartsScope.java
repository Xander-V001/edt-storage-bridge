package org.xander.edt.storagebridge.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Scope of a "changed parts only" publication: the difference between the
 * storage mirror and HEAD expressed in 1C repository objects.
 *
 * Verified with Designer 8.5.1.1621: an owner (properties, modules, commands),
 * each form, each template and each nested subsystem are separate repository
 * objects; commands are not. Loading an owner's XML silently loads every
 * form/template lying next to it, even a not captured one, therefore the
 * export must be reduced to {@link Selection#keeps(String)} before Load.
 *
 * Nothing is skipped silently: a change that cannot be attributed to one
 * part turns its owner into a whole-object item, or fails before any write.
 */
public final class OutgoingPartsScope {

    /** Content of a project file on both sides; null when there is no file. */
    public interface Source {
        byte[] before(String path) throws IOException, InterruptedException;
        byte[] after(String path) throws IOException, InterruptedException;
    }

    /** The message is meant for the user; nothing has been written to 1C. */
    public static final class PartsException extends IOException {
        private static final long serialVersionUID = 1L;
        public PartsException(String message) { super(message); }
    }

    public enum Kind {
        /** The owner without its forms, templates and nested subsystems. */
        OWNER,
        /** One form, template or nested subsystem. */
        PART,
        /** The owner with everything below it, as in the regular mode. */
        WHOLE
    }

    /**
     * @param name       1C full name (Document.X, Document.X.Form.Y)
     * @param owner      EDT owner (Documents/X)
     * @param exportBase native XML path without the .xml extension
     * @param reason     why the owner is published as a whole, else empty
     * @param key        block of the owner's .mdo this item changes, or null
     * @param nested     native files a whole owner must bring along
     */
    public record Item(String name, String owner, Kind kind, String exportBase,
            String reason, boolean added, boolean removed, String key,
            Set<String> nested, List<OutgoingDeltaScanner.Change> changes) {
        public Item {
            nested = java.util.Collections.unmodifiableSet(new LinkedHashSet<>(nested));
            changes = List.copyOf(changes);
        }
        public String description() {
            return kind == Kind.WHOLE ? name + " (целиком: " + reason + ")" : name;
        }
    }

    /** Exact content of the next mirror commit relative to the previous one. */
    public record MirrorUpdate(Set<String> wholeOwners, Set<String> paths,
            Map<String, byte[]> contents) {}

    private record Descriptor(OutgoingDeltaScanner.Change change,
            EdtDescriptorSections before, EdtDescriptorSections after) {}

    private static final String ROOT = "Configuration/Configuration";
    /** Subdirectories that belong to the owner itself (observed in EDT sources). */
    private static final Set<String> OWNER_DIRECTORIES =
        Set.of("Commands", "Help", "Attributes", "Items", "_files");

    private final List<Item> items;
    private final Map<String, Descriptor> descriptors;

    private OutgoingPartsScope(List<Item> items, Map<String, Descriptor> descriptors) {
        this.items = List.copyOf(items);
        this.descriptors = Map.copyOf(descriptors);
    }

    public List<Item> items() { return items; }

    public static OutgoingPartsScope analyze(List<OutgoingDeltaScanner.Change> changes,
            Source source) throws IOException, InterruptedException {
        var byOwner = new TreeMap<String, List<OutgoingDeltaScanner.Change>>();
        for (var change : changes) {
            byOwner.computeIfAbsent(change.edtOwner(), k -> new ArrayList<>()).add(change);
        }
        var items = new ArrayList<Item>();
        var descriptors = new LinkedHashMap<String, Descriptor>();
        for (var entry : byOwner.entrySet()) {
            if (ROOT.equals(entry.getKey())) {
                items.add(new Item("Configuration", ROOT, Kind.OWNER, "Configuration",
                    "", false, false, null, Set.of(), entry.getValue()));
            } else {
                analyzeOwner(entry.getKey(), entry.getValue(), source, items, descriptors);
            }
        }
        return new OutgoingPartsScope(items, descriptors);
    }

    private static void analyzeOwner(String owner, List<OutgoingDeltaScanner.Change> changes,
            Source source, List<Item> items, Map<String, Descriptor> descriptors)
            throws IOException, InterruptedException {
        String simple = owner.substring(owner.indexOf('/') + 1);
        OutgoingDeltaScanner.Change own = null;
        for (var change : changes) {
            if (!OutgoingMetadataObjectPlan.isPrimaryDescriptor(change.relativePath(), owner)) {
                continue;
            }
            if (own != null) {
                throw new PartsException("Описание объекта " + owner
                    + " изменено в двух файлах. Помещение не начато.");
            }
            own = change;
        }
        boolean added = own != null && own.kind() == OutgoingDeltaScanner.Kind.ADDED;
        boolean removed = own != null && own.kind() == OutgoingDeltaScanner.Kind.DELETED;
        String path = own != null ? path(own) : "src/" + owner + "/" + simple + ".mdo";
        byte[] raw = removed ? source.before(path) : source.after(path);
        if (raw == null && own == null) {
            path = "src/" + owner + ".mdo";
            raw = source.after(path);
        }
        EdtDescriptorSections after = parse(raw, path);
        EdtDescriptorSections before = own == null || added || removed
            ? after : parse(source.before(path), path);
        String name = after.type() + "." + simple;

        String whole = added ? "объект добавлен" : removed ? "объект удалён" : null;
        if (whole == null && !before.keys().equals(after.keys())) {
            whole = "изменён состав форм или макетов";
        }
        if (whole == null && (after.type().equals("ExternalDataSource")
                || before.hasElement("recalculations") || after.hasElement("recalculations"))) {
            whole = "вложенные объекты этого вида помещаются только вместе с владельцем";
        }

        var parts = new LinkedHashMap<String, Part>();
        var nested = new LinkedHashSet<String>();
        for (var change : changes) {
            if (change == own) continue;
            Part part = part(owner, name, change, after);
            if (part == null) {
                if (whole == null) whole = "не определена часть для файла " + path(change);
                continue;
            }
            if (part.membership && whole == null) {
                whole = "изменён состав вложенных подсистем";
            }
            if (!part.base.equals(owner) && (!part.subsystem
                    || source.after("src/" + part.base + "/" + last(part.base) + ".mdo") != null)) {
                nested.add(part.base);
            }
            parts.computeIfAbsent(part.name, k -> part).changes.add(change);
        }
        if (own != null && !added && !removed && before.keys().equals(after.keys())) {
            for (String key : EdtDescriptorSections.changed(before, after)) {
                Part part = key.equals(EdtDescriptorSections.OWN) ? new Part(name, owner)
                    : section(owner, name, key);
                parts.computeIfAbsent(part.name, k -> part).key = key;
                if (!part.base.equals(owner)) nested.add(part.base);
            }
        }
        if (whole != null) {
            items.add(new Item(name, owner, Kind.WHOLE, owner, whole, added, removed, null,
                removed ? Set.of() : nested, changes));
            return;
        }
        if (own != null) descriptors.put(owner, new Descriptor(own, before, after));
        Part self = parts.remove(name);
        if (self != null) items.add(self.item(owner, Kind.OWNER));
        parts.values().stream().sorted(java.util.Comparator.comparing(p -> p.name))
            .forEach(p -> items.add(p.item(owner, Kind.PART)));
    }

    private static final class Part {
        final String name;
        final String base;
        final List<OutgoingDeltaScanner.Change> changes = new ArrayList<>();
        boolean subsystem;
        boolean membership;
        String key;

        Part(String name, String base) {
            this.name = name;
            this.base = base;
        }

        Item item(String owner, Kind kind) {
            return new Item(name, owner, kind, base, "", false, false, key, Set.of(), changes);
        }
    }

    private static Part section(String owner, String ownerName, String key) {
        boolean form = key.startsWith("forms/");
        String name = EdtDescriptorSections.name(key);
        return new Part(ownerName + (form ? ".Form." : ".Template.") + name,
            owner + (form ? "/Forms/" : "/Templates/") + name);
    }

    /** The part a resource belongs to, or null when it cannot be determined. */
    private static Part part(String owner, String ownerName,
            OutgoingDeltaScanner.Change change, EdtDescriptorSections descriptor) {
        String path = path(change);
        String prefix = "src/" + owner + "/";
        if (!path.startsWith(prefix)) return null;
        String[] segments = path.substring(prefix.length()).split("/", -1);
        if (segments.length > 2
                && (segments[0].equals("Forms") || segments[0].equals("Templates"))) {
            String key = descriptor.key(segments[0].equals("Forms") ? "forms" : "templates",
                segments[1]);
            return key == null ? null : section(owner, ownerName, key);
        }
        int at = 0;
        String name = ownerName;
        String base = owner;
        if (descriptor.type().equals("Subsystem")) {
            while (segments.length > at + 2 && segments[at].equals("Subsystems")) {
                name += ".Subsystem." + segments[at + 1];
                base += "/Subsystems/" + segments[at + 1];
                at += 2;
            }
        }
        boolean file = segments.length == at + 1;
        if (!file && !OWNER_DIRECTORIES.contains(segments[at])) return null;
        var part = new Part(name, base);
        if (at > 0) part.subsystem = true;
        if (file && segments[at].endsWith(".mdo")) {
            if (at == 0 || !segments[at].equals(segments[at - 1] + ".mdo")) return null;
            part.membership = change.kind() != OutgoingDeltaScanner.Kind.MODIFIED;
        }
        return part;
    }

    /**
     * @param names 1C full names to publish, or null for all changed parts.
     *              An owner's name means the owner itself, not its forms.
     */
    public Selection select(Collection<String> names) throws PartsException {
        var selected = new LinkedHashSet<Item>();
        if (names == null) {
            selected.addAll(items);
        } else {
            var unknown = new ArrayList<String>();
            for (String name : names) {
                Item found = null;
                for (Item item : items) {
                    if (item.name().equalsIgnoreCase(name.strip())) found = item;
                }
                if (found == null) unknown.add(name);
                else selected.add(found);
            }
            if (!unknown.isEmpty()) {
                throw new PartsException("Среди изменений относительно хранилища нет: "
                    + String.join("; ", unknown) + ". Доступны: "
                    + (items.isEmpty() ? "изменений нет" : descriptions(items)) + ".");
            }
            if (selected.isEmpty()) throw new PartsException("Не указаны объекты для помещения.");
        }
        // Configuration.xml lists all top-level objects, so additions and
        // removals cannot be loaded separately from each other.
        if (items.stream().anyMatch(i -> i.added() || i.removed())) {
            var together = items.stream().filter(i -> i.added() || i.removed()
                || ROOT.equals(i.owner())).toList();
            if (together.stream().anyMatch(selected::contains)
                    && !selected.containsAll(together)) {
                throw new PartsException("Изменяют состав конфигурации и помещаются только "
                    + "вместе: " + descriptions(together) + ".");
            }
        }
        return new Selection(items.stream().filter(selected::contains).toList(),
            items.stream().filter(i -> !selected.contains(i)).toList(), descriptors);
    }

    /** Items chosen for one publication and the changes that stay unpublished. */
    public static final class Selection {
        private final List<Item> items;
        private final List<Item> remaining;
        private final Map<String, Descriptor> descriptors;

        private Selection(List<Item> items, List<Item> remaining,
                Map<String, Descriptor> descriptors) {
            this.items = items;
            this.remaining = remaining;
            this.descriptors = descriptors;
        }

        public List<Item> items() { return items; }
        public List<Item> remaining() { return remaining; }

        /** Changed files of the selected items, for the owner-level plan. */
        public List<OutgoingDeltaScanner.Change> changes() {
            var result = new LinkedHashSet<OutgoingDeltaScanner.Change>();
            for (Item item : items) {
                result.addAll(item.changes());
                if (item.key() != null) {
                    result.add(descriptors.get(item.owner()).change());
                }
            }
            return List.copyOf(result);
        }

        /** Whether a natively exported file belongs to the selected items. */
        public boolean keeps(String file) {
            for (Item item : items) {
                if (item.removed()) continue;
                if (ROOT.equals(item.owner())) {
                    if (rootFile(file)) return true;
                    continue;
                }
                if (file.equals(item.exportBase() + ".xml")) return true;
                if (!file.startsWith(item.exportBase() + "/")) continue;
                String rest = file.substring(item.exportBase().length() + 1);
                if (item.kind() == Kind.WHOLE || !(rest.startsWith("Forms/")
                        || rest.startsWith("Templates/") || rest.startsWith("Subsystems/"))) {
                    return true;
                }
            }
            return false;
        }

        static boolean rootFile(String file) {
            return file.equals("Configuration.xml") || file.startsWith("Ext/");
        }

        /** Exactly the published files; the rest stays different from HEAD. */
        public MirrorUpdate mirrorUpdate() throws IOException {
            var whole = new LinkedHashSet<String>();
            var paths = new LinkedHashSet<String>();
            var contents = new LinkedHashMap<String, byte[]>();
            var keys = new LinkedHashMap<String, Set<String>>();
            for (Item item : items) {
                if (item.kind() == Kind.WHOLE) {
                    whole.add(item.owner());
                    continue;
                }
                for (var change : item.changes()) paths.add(path(change));
                if (item.key() != null) {
                    keys.computeIfAbsent(item.owner(), k -> new LinkedHashSet<>())
                        .add(item.key());
                }
            }
            for (var entry : keys.entrySet()) {
                Descriptor d = descriptors.get(entry.getKey());
                String path = path(d.change());
                if (entry.getValue().equals(
                        EdtDescriptorSections.changed(d.before(), d.after()))) {
                    paths.add(path);
                } else {
                    contents.put(path, EdtDescriptorSections.compose(d.before(), d.after(),
                        entry.getValue()).getBytes(StandardCharsets.UTF_8));
                }
            }
            return new MirrorUpdate(whole, paths, contents);
        }

        /**
         * Outcome for the user: what was published and what was not.
         *
         * @param logged  objects named by Designer's own Commit log
         * @param left    descriptions of the changes still not published
         * @param limit   maximum number of names in each list
         */
        public String report(List<String> logged, List<String> left, int limit) {
            var text = new StringBuilder("Точечное помещение. Помещено (")
                .append(items.size()).append("): ")
                .append(names(items.stream().map(Item::description).toList(), limit))
                .append('.');
            if (!logged.isEmpty()) {
                text.append("\nПо журналу Конфигуратора помещено (").append(logged.size())
                    .append("): ").append(names(logged, limit)).append('.');
            }
            if (left.isEmpty()) {
                text.append("\nНепомещённых изменений относительно хранилища не осталось.");
            } else {
                text.append("\nНЕ помещено, осталось в отличиях от хранилища (")
                    .append(left.size()).append("): ").append(names(left, limit)).append('.');
            }
            return text.toString();
        }
    }

    private static String names(List<String> names, int limit) {
        if (names.size() <= limit) return String.join("; ", names);
        return String.join("; ", names.subList(0, limit)) + "; ещё " + (names.size() - limit);
    }

    private static String descriptions(List<Item> items) {
        return String.join("; ", items.stream().map(Item::description).toList());
    }

    private static String last(String base) {
        return base.substring(base.lastIndexOf('/') + 1);
    }

    static String path(OutgoingDeltaScanner.Change change) {
        return change.relativePath().toString().replace('\\', '/');
    }

    private static EdtDescriptorSections parse(byte[] raw, String path) throws PartsException {
        if (raw == null) {
            throw new PartsException("Не найдено описание объекта " + path
                + ". Помещение не начато.");
        }
        try {
            return EdtDescriptorSections.parse(StandardCharsets.UTF_8.newDecoder()
                .decode(ByteBuffer.wrap(raw)).toString());
        } catch (CharacterCodingException ex) {
            throw new PartsException("Описание объекта " + path
                + " не в кодировке UTF-8. Помещение не начато.");
        } catch (IOException ex) {
            throw new PartsException("Не удалось разобрать " + path + ": " + ex.getMessage()
                + ". Помещение не начато.");
        }
    }
}
