package org.xander.edt.storagebridge.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Text of an EDT .mdo descriptor split into the owner's own text and the
 * blocks of its forms and templates.
 *
 * EDT keeps form/template properties inside the owner's .mdo, while 1C keeps
 * them in a separate XML file and a separate repository object. The split is
 * byte-exact: composing all blocks of one side gives that side's file back,
 * so a mirror commit can hold exactly the published blocks.
 */
final class EdtDescriptorSections {

    /** Owner's own text; the key of everything outside forms/templates. */
    static final String OWN = "";

    private final String type;
    private final Set<String> elements;
    /** Alternating own text and section keys: text, key, text, key, ..., text. */
    private final List<String> layout;
    private final Map<String, String> sections;

    private EdtDescriptorSections(String type, Set<String> elements,
            List<String> layout, Map<String, String> sections) {
        this.type = type;
        this.elements = elements;
        this.layout = layout;
        this.sections = sections;
    }

    /** Metadata type as in 1C full names: Document, InformationRegister... */
    String type() { return type; }

    boolean hasElement(String name) { return elements.contains(name); }

    /** Section keys: forms/Name/uuid or templates/Name/uuid. */
    Set<String> keys() { return Collections.unmodifiableSet(sections.keySet()); }

    /** Key of the form/template with this name, or null. */
    String key(String element, String name) {
        String prefix = element + "/" + name + "/";
        for (String key : sections.keySet()) {
            if (key.startsWith(prefix)) return key;
        }
        return null;
    }

    static String name(String key) { return key.split("/", -1)[1]; }

    /** Keys whose text differs; {@link #OWN} for the owner's own text. */
    static Set<String> changed(EdtDescriptorSections before, EdtDescriptorSections after) {
        var result = new LinkedHashSet<String>();
        if (!before.layout.equals(after.layout)) result.add(OWN);
        for (var e : after.sections.entrySet()) {
            if (!e.getValue().equals(before.sections.get(e.getKey()))) result.add(e.getKey());
        }
        return result;
    }

    /** Descriptor in which only the given keys are taken from {@code after}. */
    static String compose(EdtDescriptorSections before, EdtDescriptorSections after,
            Set<String> fromAfter) throws IOException {
        if (!before.keys().equals(after.keys())) {
            throw new IOException("Состав форм или макетов различается");
        }
        var layout = (fromAfter.contains(OWN) ? after : before).layout;
        var text = new StringBuilder();
        for (int i = 0; i < layout.size(); i++) {
            String part = layout.get(i);
            text.append(i % 2 == 0 ? part
                : (fromAfter.contains(part) ? after : before).sections.get(part));
        }
        return text.toString();
    }

    static EdtDescriptorSections parse(String text) throws IOException {
        String type = null;
        var elements = new LinkedHashSet<String>();
        var layout = new ArrayList<String>();
        var sections = new LinkedHashMap<String, String>();
        int depth = 0;
        int ownStart = 0;
        int sectionStart = -1;
        String sectionElement = null;
        String sectionUuid = null;
        String sectionName = null;
        int i = text.indexOf('<');
        while (i >= 0) {
            int end;
            if (text.startsWith("<?", i)) {
                end = after(text, "?>", i);
            } else if (text.startsWith("<!--", i)) {
                end = after(text, "-->", i);
            } else if (text.startsWith("<![CDATA[", i)) {
                end = after(text, "]]>", i);
            } else if (text.startsWith("</", i)) {
                end = after(text, ">", i);
                depth--;
                if (depth == 1 && sectionStart >= 0) {
                    if (sectionName == null || sectionUuid == null) {
                        throw new IOException("Форма или макет без имени в описании объекта");
                    }
                    String key = sectionElement + "/" + sectionName + "/" + sectionUuid;
                    for (String known : sections.keySet()) {
                        if (known.startsWith(sectionElement + "/" + sectionName + "/")) {
                            throw new IOException("Повторяется имя формы или макета: "
                                + sectionName);
                        }
                    }
                    layout.add(text.substring(ownStart, sectionStart));
                    layout.add(key);
                    sections.put(key, text.substring(sectionStart, end));
                    ownStart = end;
                    sectionStart = -1;
                }
            } else {
                end = tagEnd(text, i);
                boolean empty = text.charAt(end - 2) == '/';
                String tag = tagName(text, i + 1);
                if (depth == 0) {
                    if (type != null) throw new IOException("Несколько корневых элементов");
                    type = tag.substring(tag.indexOf(':') + 1);
                } else if (depth == 1) {
                    elements.add(tag);
                    if (tag.equals("forms") || tag.equals("templates")) {
                        if (empty) throw new IOException("Пустое описание формы или макета");
                        sectionStart = i;
                        sectionElement = tag;
                        sectionUuid = attribute(text.substring(i, end), "uuid");
                        sectionName = null;
                    }
                } else if (depth == 2 && sectionStart >= 0 && tag.equals("name") && !empty) {
                    int close = text.indexOf("</name>", end);
                    if (close < 0) throw new IOException("Не закрыт элемент name");
                    sectionName = text.substring(end, close).strip();
                }
                if (!empty) depth++;
            }
            if (depth < 0) throw new IOException("Нарушена вложенность элементов");
            i = text.indexOf('<', end);
        }
        if (type == null || type.isEmpty() || depth != 0) {
            throw new IOException("Описание объекта не является целым XML");
        }
        layout.add(text.substring(ownStart));
        return new EdtDescriptorSections(type, elements, layout, sections);
    }

    private static int after(String text, String token, int from) throws IOException {
        int at = text.indexOf(token, from);
        if (at < 0) throw new IOException("Описание объекта оборвано");
        return at + token.length();
    }

    /** Position after the closing bracket of a start tag, honoring quotes. */
    private static int tagEnd(String text, int from) throws IOException {
        char quote = 0;
        for (int i = from; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return i + 1;
            }
        }
        throw new IOException("Описание объекта оборвано");
    }

    private static String tagName(String text, int from) {
        int i = from;
        while (i < text.length() && !Character.isWhitespace(text.charAt(i))
                && text.charAt(i) != '>' && text.charAt(i) != '/') i++;
        return text.substring(from, i);
    }

    private static String attribute(String tag, String name) {
        int at = tag.indexOf(" " + name + "=\"");
        if (at < 0) return null;
        int start = at + name.length() + 3;
        int end = tag.indexOf('"', start);
        return end < 0 ? null : tag.substring(start, end);
    }
}
