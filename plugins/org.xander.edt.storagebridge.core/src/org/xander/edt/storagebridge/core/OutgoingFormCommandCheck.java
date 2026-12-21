package org.xander.edt.storagebridge.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Checks the native EDT XML export of managed forms before it is loaded
 * into the intermediary infobase and committed to the repository.
 *
 * EDT writes {@code <CommandName>0</CommandName>} for a form item whose
 * command reference cannot be resolved in the EDT model (stale derived
 * data of the form; the standard EDT XML export produces the same value,
 * EDT "Clean project" repairs it). Loading such XML clears the command of
 * the button in 1C. A violation is an exported "0" for an element whose
 * project {@code Form.form} names a real command. An element that is "0"
 * in the project as well, or is absent there, is not a violation.
 *
 * Paths are taken from the export scope itself: every exported file lies
 * under its EDT owner directory ({@code <owner>/...}), and the project source
 * of that owner is {@code src/<owner>/...}. Both XML files are read by a
 * parser; element identity is the item name.
 */
public final class OutgoingFormCommandCheck {
    private static final String FORM_XML = "Form.xml";
    private static final String FORM_SOURCE = "Form.form";
    private static final String UNRESOLVED = "0";
    private static final int MAX_FORMS_IN_MESSAGE = 10;
    private static final int MAX_ITEMS_PER_FORM = 8;

    private OutgoingFormCommandCheck() {
    }

    /** One exported form item whose command was lost by the EDT export. */
    public record Violation(String form, String element, String projectCommand) {
        public Violation {
            Objects.requireNonNull(form);
            Objects.requireNonNull(element);
            Objects.requireNonNull(projectCommand);
        }
    }

    /** Stops publication before any write to the intermediary/repository. */
    public static final class EmptyFormCommandsException extends IOException {
        private static final long serialVersionUID = 1L;
        private final List<Violation> violations;

        EmptyFormCommandsException(List<Violation> violations) {
            super(message(violations));
            this.violations = List.copyOf(violations);
        }

        public List<Violation> violations() {
            return violations;
        }
    }

    /**
     * Throws {@link EmptyFormCommandsException} when the export lost commands
     * that the project defines; otherwise returns without side effects.
     */
    public static void require(Path exportRoot, Path projectSrc,
            Map<String, String> owners, Collection<String> exportedFiles)
            throws IOException {
        List<Violation> found = find(exportRoot, projectSrc, owners, exportedFiles);
        if (!found.isEmpty()) {
            throw new EmptyFormCommandsException(found);
        }
    }

    /**
     * @param exportRoot    native export directory
     * @param projectSrc    {@code src} directory of the EDT project
     * @param owners        exported EDT owner (e.g. {@code Documents/X}) to
     *                      its 1C full name returned by the EDT export
     *                      (e.g. {@code Document.X}); used for messages only
     * @param exportedFiles export-relative files, separated by {@code /}
     */
    public static List<Violation> find(Path exportRoot, Path projectSrc,
            Map<String, String> owners, Collection<String> exportedFiles)
            throws IOException {
        Objects.requireNonNull(exportRoot, "exportRoot");
        Objects.requireNonNull(projectSrc, "projectSrc");
        Objects.requireNonNull(owners, "owners");
        Objects.requireNonNull(exportedFiles, "exportedFiles");
        var result = new ArrayList<Violation>();
        DocumentBuilder parser = parser();
        for (String file : exportedFiles) {
            if (file == null || !file.endsWith("/" + FORM_XML)) continue;
            FormLocation location = locate(file, owners);
            if (location == null) continue;
            Path exported = resolve(exportRoot, file);
            Map<String, String> lost = unresolvedItems(parse(parser, exported));
            if (lost.isEmpty()) continue;
            Path source = resolve(projectSrc, location.sourcePath());
            if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) continue;
            Map<String, String> named = projectCommands(parse(parser, source));
            for (String element : lost.keySet()) {
                String command = named.get(element);
                if (command != null) {
                    result.add(new Violation(location.display(), element, command));
                }
            }
        }
        return List.copyOf(result);
    }

    /** User text for the operation result; the list is bounded. */
    public static String message(List<Violation> violations) {
        var byForm = new LinkedHashMap<String, List<String>>();
        for (Violation v : violations) {
            byForm.computeIfAbsent(v.form(),
                k -> new ArrayList<>()).add(v.element());
        }
        var text = new StringBuilder(
            "EDT выгрузил пустые команды у кнопок форм: ");
        int shown = 0;
        for (var entry : byForm.entrySet()) {
            if (shown == MAX_FORMS_IN_MESSAGE) break;
            if (shown > 0) text.append("; ");
            List<String> items = entry.getValue();
            text.append(entry.getKey()).append(": ")
                .append(String.join(", ",
                    items.subList(0, Math.min(items.size(), MAX_ITEMS_PER_FORM))));
            if (items.size() > MAX_ITEMS_PER_FORM) {
                text.append(" и ещё ").append(items.size() - MAX_ITEMS_PER_FORM);
            }
            shown++;
        }
        if (byForm.size() > MAX_FORMS_IN_MESSAGE) {
            text.append("; и ещё форм: ").append(byForm.size() - MAX_FORMS_IN_MESSAGE);
        }
        text.append(" (всего элементов: ").append(violations.size())
            .append(", форм: ").append(byForm.size()).append(")")
            .append(". Выполните Clean проекта в EDT и повторите помещение.");
        return text.toString();
    }

    private record FormLocation(String display, String sourcePath) {
    }

    /**
     * Native export layout under an owner: {@code <owner>/Forms/<form>/Ext/Form.xml}
     * for object forms and {@code <owner>/Ext/Form.xml} for a common form.
     * The EDT project keeps them as {@code <owner>/Forms/<form>/Form.form}
     * and {@code <owner>/Form.form}.
     */
    private static FormLocation locate(String file, Map<String, String> owners) {
        for (var entry : owners.entrySet()) {
            String owner = entry.getKey();
            if (owner == null || owner.isEmpty() || !file.startsWith(owner + "/")) {
                continue;
            }
            String fullName = entry.getValue() == null || entry.getValue().isEmpty()
                ? owner : entry.getValue();
            String[] rest = file.substring(owner.length() + 1).split("/", -1);
            if (rest.length == 4 && "Forms".equals(rest[0]) && !rest[1].isEmpty()
                    && "Ext".equals(rest[2]) && FORM_XML.equals(rest[3])) {
                return new FormLocation(fullName + "." + rest[1],
                    owner + "/Forms/" + rest[1] + "/" + FORM_SOURCE);
            }
            if (rest.length == 2 && "Ext".equals(rest[0]) && FORM_XML.equals(rest[1])) {
                return new FormLocation(fullName, owner + "/" + FORM_SOURCE);
            }
        }
        return null;
    }

    /** Exported items: element name attribute -> "0" command. */
    private static Map<String, String> unresolvedItems(Document form) {
        var result = new LinkedHashMap<String, String>();
        NodeList all = form.getElementsByTagNameNS("*", "*");
        for (int i = 0; i < all.getLength(); i++) {
            Element command = (Element) all.item(i);
            if (!"CommandName".equals(localName(command))
                    || !UNRESOLVED.equals(command.getTextContent().trim())) {
                continue;
            }
            Node parent = command.getParentNode();
            if (parent instanceof Element item) {
                String name = item.getAttribute("name");
                if (!name.isEmpty()) result.putIfAbsent(name, UNRESOLVED);
            }
        }
        return result;
    }

    /** Project items with a real command: {@code <name>} -> {@code <commandName>}. */
    private static Map<String, String> projectCommands(Document form) {
        var result = new HashMap<String, String>();
        NodeList all = form.getElementsByTagNameNS("*", "*");
        for (int i = 0; i < all.getLength(); i++) {
            Element item = (Element) all.item(i);
            String command = directChildText(item, "commandName");
            if (command == null || command.isEmpty() || UNRESOLVED.equals(command)) {
                continue;
            }
            String name = directChildText(item, "name");
            if (name != null && !name.isEmpty()) result.putIfAbsent(name, command);
        }
        return result;
    }

    private static String directChildText(Element parent, String localName) {
        for (Node child = parent.getFirstChild(); child != null;
                child = child.getNextSibling()) {
            if (child instanceof Element element
                    && localName.equals(localName(element))) {
                return element.getTextContent().trim();
            }
        }
        return null;
    }

    private static String localName(Element element) {
        String local = element.getLocalName();
        return local != null ? local : element.getTagName();
    }

    private static Path resolve(Path root, String relative) throws IOException {
        Path target = root;
        for (String segment : relative.split("/")) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment)) {
                throw new IOException("Unsafe form path in native export");
            }
            target = target.resolve(segment);
        }
        return target;
    }

    private static Document parse(DocumentBuilder parser, Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            parser.reset();
            return parser.parse(in);
        } catch (SAXException ex) {
            throw new IOException("Form XML cannot be parsed: " + file.getFileName(), ex);
        }
    }

    private static DocumentBuilder parser() throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setErrorHandler(null);
            return builder;
        } catch (ParserConfigurationException ex) {
            throw new IOException("XML parser unavailable", ex);
        }
    }
}
