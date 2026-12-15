package org.xander.edt.storagebridge.platform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Import context for a selective receive: top-level metadata objects that
 * the staged native XML REFERENCES but does not contain.
 *
 * The native EDT importer converts the selective XML into an isolated
 * temporary EDT model. A reference to an object outside that model cannot
 * be resolved there: a form attribute of type CatalogRef.X degrades to a
 * plain type, a command parameter type ExchangePlanRef.X disappears and a
 * CommonPicture reference inside a DCS template becomes nil. The native
 * comparison then shows these as differences and the merge writes the
 * degraded value into the working project.
 *
 * The referenced objects are exported only as transport dependencies, like
 * the configuration root and languages: they are added to the native XML
 * patch with -listFile, but they are not part of the requested merge scope
 * (EdtSelectiveReviewService.exactScope ignores unrequested owners).
 *
 * Candidates are taken from the platform XML text and accepted ONLY when the
 * exact name exists in the current native ConfigDumpInfo inventory. Unknown
 * spellings are ignored, never guessed: a missed reference keeps the previous
 * behaviour and never widens the merge scope. Only one level is collected;
 * the caller completes each owner like a changed one (forms/templates) and
 * copies the separate export into the stage without overwriting files.
 */
public final class ReferenceDependencyPlanner {
    private ReferenceDependencyPlanner() {}

    /** Designer XML metadata class names that can be the target of a reference. */
    private static final String TYPES = String.join("|",
        "ChartOfCharacteristicTypes", "ChartOfCalculationTypes", "ChartOfAccounts",
        "DocumentJournal", "DocumentNumerator", "Document",
        "InformationRegister", "AccumulationRegister", "AccountingRegister",
        "CalculationRegister", "BusinessProcess", "ExchangePlan",
        "Catalog", "Enum", "Task", "Report", "DataProcessor", "Constant",
        "DefinedType", "CommonPicture", "StyleItem", "CommonCommand",
        "CommandGroup", "CommonModule", "CommonForm", "CommonTemplate",
        "CommonAttribute", "FunctionalOptionsParameter", "FunctionalOption",
        "SessionParameter", "SettingsStorage", "FilterCriterion",
        "XDTOPackage", "Sequence", "Role");

    /** Value-type suffixes used by the platform for the same metadata object. */
    private static final String SUFFIXES = String.join("|",
        "TabularSectionRow", "TabularSection", "RecordManager", "RecordSet",
        "RecordKey", "Selection", "Manager", "Object", "List", "Ref");

    /**
     * cfg:CatalogRef.X, CatalogObject.X, CommonPicture.X, StyleItem.X ...
     * The left boundary rejects tails of longer dotted names.
     */
    private static final Pattern METADATA_REFERENCE = Pattern.compile(
        "(?<![\\p{L}\\p{N}_.])(?:[A-Za-z][A-Za-z0-9]*:)?(" + TYPES + ")(?:"
            + SUFFIXES + ")?\\.([\\p{L}\\p{N}_]+)");

    /** Style references in forms: style:ColorName, style:FontName. */
    private static final Pattern STYLE_REFERENCE = Pattern.compile(
        "(?<![\\p{L}\\p{N}_])style:([\\p{L}\\p{N}_]+)");

    private static final long MAX_FILE_BYTES = 256L * 1024 * 1024;

    /**
     * @param nativeXml   staged native XML directory (after -update/-listFile)
     * @param inventory   all metadata names from the current ConfigDumpInfo
     * @param staged      names already requested for this XML transport
     * @return names for an additional -listFile completion, in stable order
     */
    public static List<String> plan(Path nativeXml, Set<String> inventory,
            Collection<String> staged) throws IOException {
        Objects.requireNonNull(nativeXml, "nativeXml");
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(staged, "staged");
        if (!Files.isDirectory(nativeXml, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(nativeXml)) {
            throw new IOException("Native XML directory missing");
        }
        var found = new LinkedHashSet<String>();
        try (Stream<Path> files = Files.walk(nativeXml)) {
            for (Path file : files.sorted().toList()) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || Files.isSymbolicLink(file)) {
                    continue;
                }
                String name = file.getFileName().toString();
                // The configuration root (Configuration.xml, its Ext and
                // Languages) is only import context here: a root change
                // always takes the full route, so the root is never merged
                // selectively. Its command interface/home page reference
                // hundreds of objects that would only slow the receive.
                Path relative = nativeXml.relativize(file);
                String top = relative.getName(0).toString();
                if ((relative.getNameCount() == 1 && "Configuration.xml".equals(name))
                        || (relative.getNameCount() > 1
                            && ("Ext".equals(top) || "Languages".equals(top)))) {
                    continue;
                }
                // Rights.xml of a changed role lists nearly every object of
                // the configuration; collecting it would turn a fast receive
                // into an almost complete export. EDT keeps role rights as
                // object names; their resolution is NOT verified here [?].
                if (!name.endsWith(".xml") || "ConfigDumpInfo.xml".equals(name)
                        || "Rights.xml".equals(name)
                        || Files.size(file) > MAX_FILE_BYTES) {
                    continue;
                }
                collect(Files.readString(file, StandardCharsets.UTF_8), found);
            }
        }
        return select(found, inventory, staged);
    }

    /** Candidate top-level names referenced from one XML text. */
    public static Set<String> referencedNames(String xml) {
        var found = new LinkedHashSet<String>();
        collect(Objects.requireNonNull(xml, "xml"), found);
        return found;
    }

    /**
     * Keep only real inventory objects that are not already staged and are
     * not the configuration root; add a common picture's native payload.
     */
    public static List<String> select(Collection<String> candidates,
            Set<String> inventory, Collection<String> staged) {
        var stagedOwners = new LinkedHashSet<String>();
        for (String name : staged) {
            String owner = owner(name);
            if (owner != null) {
                stagedOwners.add(owner);
            }
        }
        var result = new LinkedHashSet<String>();
        for (String candidate : candidates) {
            if (!inventory.contains(candidate)
                    || stagedOwners.contains(candidate)) {
                continue;
            }
            result.add(candidate);
            if (candidate.startsWith("CommonPicture.")) {
                String payload = candidate + ".Picture";
                if (inventory.contains(payload)) {
                    result.add(payload);
                }
            }
        }
        return List.copyOf(result);
    }

    private static void collect(String text, Set<String> found) {
        Matcher reference = METADATA_REFERENCE.matcher(text);
        while (reference.find()) {
            found.add(reference.group(1) + "." + reference.group(2));
        }
        Matcher style = STYLE_REFERENCE.matcher(text);
        while (style.find()) {
            found.add("StyleItem." + style.group(1));
        }
    }

    private static String owner(String name) {
        if (name == null) {
            return null;
        }
        String[] parts = name.split("\\.");
        return parts.length >= 2 ? parts[0] + "." + parts[1] : null;
    }
}
