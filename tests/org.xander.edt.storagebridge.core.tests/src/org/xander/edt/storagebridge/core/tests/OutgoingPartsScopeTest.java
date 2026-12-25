package org.xander.edt.storagebridge.core.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.Test;
import org.xander.edt.storagebridge.core.EdtPathObjectMapper;
import org.xander.edt.storagebridge.core.GitCli;
import org.xander.edt.storagebridge.core.OutgoingDeltaScanner.Change;
import org.xander.edt.storagebridge.core.OutgoingDeltaScanner.Kind;
import org.xander.edt.storagebridge.core.OutgoingMetadataObjectPlan;
import org.xander.edt.storagebridge.core.OutgoingPartsScope;
import org.xander.edt.storagebridge.core.OutgoingPartsScope.PartsException;
import org.xander.edt.storagebridge.core.OutgoingWholeObjectWritePlan;
import org.xander.edt.storagebridge.core.StorageMirror;

/** Scope, native lists and mirror content of "changed parts only". */
public class OutgoingPartsScopeTest {

    private static final String DOC = "src/Documents/Doc/Doc.mdo";
    private static final String MODULE = "src/Documents/Doc/ObjectModule.bsl";
    private static final String F1 = "src/Documents/Doc/Forms/F1/Module.bsl";
    private static final String F2 = "src/Documents/Doc/Forms/F2/Module.bsl";
    private static final String T1 = "src/Documents/Doc/Templates/T1/Template.txt";
    private static final String REG = "src/InformationRegisters/Reg/Reg.mdo";
    private static final String ROOT = "src/Configuration/Configuration.mdo";

    private static final List<String> EXPORT = List.of(
        "Documents/Doc.xml", "Documents/Doc/Ext/ObjectModule.bsl",
        "Documents/Doc/Commands/C/Ext/CommandModule.bsl",
        "Documents/Doc/Forms/F1.xml", "Documents/Doc/Forms/F1/Ext/Form.xml",
        "Documents/Doc/Forms/F1/Ext/Form/Module.bsl",
        "Documents/Doc/Forms/F2.xml", "Documents/Doc/Forms/F2/Ext/Form.xml",
        "Documents/Doc/Templates/T1.xml", "Documents/Doc/Templates/T1/Ext/Template.txt");

    private static String form(String name, String synonym) {
        return "  <forms uuid=\"id-" + name + "\">\r\n    <name>" + name + "</name>\r\n"
            + "    <synonym>\r\n      <key>ru</key>\r\n      <value>" + synonym
            + "</value>\r\n    </synonym>\r\n  </forms>\r\n";
    }

    private static String doc(String attribute, String... children) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n"
            + "<mdclass:Document xmlns:mdclass=\"http://g5.1c.ru/v8/dt/metadata/mdclass\""
            + " uuid=\"d\">\r\n  <name>Doc</name>\r\n  <!-- <forms> a > b -->\r\n"
            + "  <attributes uuid=\"a\">\r\n    <name>" + attribute + "</name>\r\n"
            + "  </attributes>\r\n" + String.join("", children)
            + "  <templates uuid=\"id-T1\">\r\n    <name>T1</name>\r\n  </templates>\r\n"
            + "</mdclass:Document>\r\n";
    }

    private static String plain(String type, String name, String note) {
        return "<mdclass:" + type + " uuid=\"" + name + "\">\n  <name>" + name
            + "</name>\n  <comment>" + note + "</comment>\n</mdclass:" + type + ">\n";
    }

    private static Map<String, String> base() {
        var files = new TreeMap<String, String>();
        files.put(DOC, doc("A", form("F1", "one"), form("F2", "two")));
        files.put(MODULE, "module");
        files.put(F1, "form 1");
        files.put(F2, "form 2");
        files.put(T1, "template");
        files.put(REG, plain("InformationRegister", "Reg", ""));
        files.put(ROOT, "root");
        return files;
    }

    private static OutgoingPartsScope analyze(Map<String, String> before,
            Map<String, String> after) throws Exception {
        var paths = new TreeSet<String>(before.keySet());
        paths.addAll(after.keySet());
        var changes = new ArrayList<Change>();
        for (String p : paths) {
            String a = before.get(p);
            String b = after.get(p);
            if (a != null && a.equals(b)) continue;
            changes.add(new Change(Path.of(p), EdtPathObjectMapper.topObject(Path.of(p)),
                a == null ? Kind.ADDED : b == null ? Kind.DELETED : Kind.MODIFIED));
        }
        return OutgoingPartsScope.analyze(changes, new OutgoingPartsScope.Source() {
            @Override public byte[] before(String path) { return bytes(before.get(path)); }
            @Override public byte[] after(String path) { return bytes(after.get(path)); }
        });
    }

    private static byte[] bytes(String text) {
        return text == null ? null : text.getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> names(List<OutgoingPartsScope.Item> items) {
        return items.stream().map(i -> i.kind() == OutgoingPartsScope.Kind.WHOLE
            ? i.name() + "*" : i.name()).toList();
    }

    @Test
    public void resourcesBelongToOwnerFormOrTemplate() throws Exception {
        var after = base();
        after.put(MODULE, "module 2");
        after.put("src/Documents/Doc/Commands/C/CommandModule.bsl", "new");
        after.put(F1, "form 1 changed");
        after.remove(F2);
        after.put(T1, "template 2");
        assertEquals(List.of("Document.Doc", "Document.Doc.Form.F1", "Document.Doc.Form.F2",
            "Document.Doc.Template.T1"), names(analyze(base(), after).items()));
    }

    @Test
    public void formPropertiesInOwnerDescriptorBelongToTheForm() throws Exception {
        var after = base();
        after.put(DOC, doc("A", form("F1", "renamed"), form("F2", "two")));
        var scope = analyze(base(), after);
        assertEquals(List.of("Document.Doc.Form.F1"), names(scope.items()));
        // The descriptor is published completely, no composed content needed.
        var update = scope.select(null).mirrorUpdate();
        assertEquals(Set.of(DOC), update.paths());
        assertTrue(update.contents().isEmpty());

        after.put(DOC, doc("B", form("F1", "renamed"), form("F2", "two")));
        assertEquals(List.of("Document.Doc", "Document.Doc.Form.F1"),
            names(analyze(base(), after).items()));
    }

    @Test
    public void membershipChangeMakesOnlyThisOwnerWhole() throws Exception {
        var after = base();
        after.put(DOC, doc("A", form("F1", "one"), form("F2", "two"), form("F3", "new")));
        after.put("src/Documents/Doc/Forms/F3/Module.bsl", "form 3");
        after.put(REG, plain("InformationRegister", "Reg", "changed"));
        var items = analyze(base(), after).items();
        assertEquals(List.of("Document.Doc*", "InformationRegister.Reg"), names(items));
        assertTrue(items.get(0).reason().contains("состав форм"));
        assertEquals(Set.of("Documents/Doc/Forms/F3"), items.get(0).nested());

        var recreated = base();
        recreated.put(DOC, recreated.get(DOC).replace("id-F1", "other"));
        assertEquals(List.of("Document.Doc*"), names(analyze(base(), recreated).items()));
    }

    @Test
    public void unknownResourceIsNeverSkipped() throws Exception {
        var after = base();
        after.put("src/Documents/Doc/Unknown/X/file.bin", "?");
        var items = analyze(base(), after).items();
        assertEquals(List.of("Document.Doc*"), names(items));
        assertTrue(items.get(0).reason().contains("Unknown/X/file.bin"));
        // A form that the descriptor does not name.
        after = base();
        after.put("src/Documents/Doc/Forms/Ghost/Module.bsl", "?");
        assertEquals(List.of("Document.Doc*"), names(analyze(base(), after).items()));
        // A broken descriptor stops before any write.
        var broken = base();
        broken.put(DOC, "<mdclass:Document><name>Doc</name>");
        assertThrows(PartsException.class, () -> analyze(base(), broken));
    }

    @Test
    public void nestedSubsystemIsAPart() throws Exception {
        String top = "src/Subsystems/A/A.mdo";
        String nested = "src/Subsystems/A/Subsystems/B/B.mdo";
        var before = Map.of(top, plain("Subsystem", "A", ""),
            nested, plain("Subsystem", "B", ""));
        var after = Map.of(top, plain("Subsystem", "A", ""),
            nested, plain("Subsystem", "B", "changed"));
        var selection = analyze(before, after).select(null);
        assertEquals(List.of("Subsystem.A.Subsystem.B"), names(selection.items()));
        assertTrue(selection.keeps("Subsystems/A/Subsystems/B.xml"));
        assertFalse(selection.keeps("Subsystems/A.xml"));
        assertFalse(selection.keeps("Subsystems/A/Subsystems/B/Subsystems/C.xml"));
        assertEquals(List.of("Subsystem.A*"),
            names(analyze(Map.of(top, before.get(top)), before).items()));
    }

    @Test
    public void objectsFilterIsExactAndNamesWhatIsAvailable() throws Exception {
        var after = base();
        after.put(F1, "changed");
        after.put(REG, plain("InformationRegister", "Reg", "changed"));
        var scope = analyze(base(), after);
        var selection = scope.select(List.of("document.doc.form.f1"));
        assertEquals(List.of("Document.Doc.Form.F1"), names(selection.items()));
        assertEquals(List.of("InformationRegister.Reg"), names(selection.remaining()));
        // The owner itself is not changed: its name must not mean its forms.
        var error = assertThrows(PartsException.class,
            () -> scope.select(List.of("Document.Doc")));
        assertTrue(error.getMessage().contains("Document.Doc.Form.F1"));
        assertTrue(error.getMessage().contains("InformationRegister.Reg"));
    }

    @Test
    public void addedAndRemovedOwnersGoTogetherWithTheRoot() throws Exception {
        var after = base();
        after.remove(REG);
        after.put("src/Catalogs/New/New.mdo", plain("Catalog", "New", ""));
        after.put(ROOT, "root 2");
        after.put(F1, "changed");
        var scope = analyze(base(), after);
        assertEquals(List.of("Catalog.New*", "Configuration", "Document.Doc.Form.F1",
            "InformationRegister.Reg*"), names(scope.items()));
        assertThrows(PartsException.class, () -> scope.select(List.of("Catalog.New")));
        assertEquals(1, scope.select(List.of("Document.Doc.Form.F1")).items().size());

        var plan = OutgoingWholeObjectWritePlan.qualify(
            OutgoingMetadataObjectPlan.fromParts(scope.select(null)),
            List.of("Configuration/Configuration", "Catalogs/New", "Documents/Doc"),
            List.of("Configuration", "Catalog.New", "Document.Doc"),
            concat(EXPORT, "Configuration.xml", "Ext/SessionModule.bsl", "Catalogs/New.xml",
                "Languages/Ru.xml"));
        assertEquals(List.of("Configuration.xml", "Catalogs/New.xml",
            "Documents/Doc/Forms/F1.xml"), plan.loadFiles());
        String[] xml = scopes(plan);
        assertTrue(xml[0].contains("<Configuration includeChildObjects=\"true\"/>"));
        assertFalse(xml[0].contains("Catalog.New"));
        assertTrue(xml[1].contains("\"Catalog.New\" includeChildObjects=\"true\""));
        assertTrue(xml[1].contains("\"Document.Doc.Form.F1\" includeChildObjects=\"false\""));
    }

    @Test
    public void onlySelectedPartsReachDesigner() throws Exception {
        var after = base();
        after.put(MODULE, "changed");
        after.put(F2, "changed");
        var plan = OutgoingWholeObjectWritePlan.qualify(
            OutgoingMetadataObjectPlan.fromParts(analyze(base(), after).select(null)),
            List.of("Documents/Doc"), List.of("Document.Doc"), EXPORT);
        assertEquals(List.of("Documents/Doc.xml", "Documents/Doc/Forms/F2.xml"),
            plan.loadFiles());
        String[] xml = scopes(plan);
        assertEquals(xml[0], xml[1]);
        assertFalse(xml[0].contains("includeChildObjects=\"true\""));
        assertFalse(xml[0].contains("F1"));
        assertEquals("\uFEFFDocuments/Doc.xml\r\nDocuments/Doc/Forms/F2.xml\r\n", xml[2]);

        Path root = Files.createTempDirectory("sb-parts-export");
        for (String file : EXPORT) write(root, file, "x");
        plan.removeExcludedFiles(root);
        plan.verifyFiles(root);
        try (var walk = Files.walk(root)) {
            assertEquals(Set.of("Documents/Doc.xml", "Documents/Doc/Ext/ObjectModule.bsl",
                "Documents/Doc/Commands/C/Ext/CommandModule.bsl", "Documents/Doc/Forms/F2.xml",
                "Documents/Doc/Forms/F2/Ext/Form.xml"),
                Set.copyOf(walk.filter(Files::isRegularFile)
                    .map(p -> root.relativize(p).toString().replace('\\', '/')).toList()));
        }
        assertFalse(Files.exists(root.resolve("Documents/Doc/Forms/F1")));
        assertFalse(Files.exists(root.resolve("Documents/Doc/Templates")));
    }

    @Test
    public void missingExportedPartStopsBeforeWriting() throws Exception {
        var after = base();
        after.put(F1, "changed");
        var plan = OutgoingMetadataObjectPlan.fromParts(analyze(base(), after).select(null));
        var error = assertThrows(PartsException.class, () -> OutgoingWholeObjectWritePlan
            .qualify(plan, List.of("Documents/Doc"), List.of("Document.Doc"),
                List.of("Documents/Doc.xml")));
        assertTrue(error.getMessage().contains("Documents/Doc/Forms/F1.xml"));
    }

    @Test
    public void unpublishedPartsStayDifferentAndGoWithTheNextPublication() throws Exception {
        Path repo = Files.createTempDirectory("sb-parts");
        Path project = repo.resolve("Proj");
        GitCli.text(repo, "init", "-q");
        for (var e : base().entrySet()) write(project, e.getKey(), e.getValue());
        String start = commit(repo);
        Path converted = Files.createTempDirectory("sb-parts-conv");
        for (var e : base().entrySet()) write(converted, e.getKey(), e.getValue());
        String mirror = StorageMirror.writeFullSource(project, converted, start, 10, null);

        // One .mdo holds the edits of the owner and of two forms.
        write(project, DOC, doc("B", form("F1", "one new"), form("F2", "two new")));
        write(project, MODULE, "module new");
        write(project, F1, "form 1 new");
        Files.delete(project.resolve(T1));
        write(project, REG, plain("InformationRegister", "Reg", "changed"));
        String head = commit(repo);

        var first = scope(project, mirror, head).select(List.of("Document.Doc.Form.F1"));
        String next = StorageMirror.writeParts(project, mirror, head, first.mirrorUpdate(), 11);
        assertEquals(11, StorageMirror.revision(project, next));
        assertEquals(doc("A", form("F1", "one new"), form("F2", "two")),
            new String(StorageMirror.content(project, next, DOC), StandardCharsets.UTF_8));
        assertEquals("form 1 new", new String(StorageMirror.content(project, next, F1),
            StandardCharsets.UTF_8));
        assertEquals("module", new String(StorageMirror.content(project, next, MODULE),
            StandardCharsets.UTF_8));

        var rest = scope(project, next, head);
        assertEquals(names(first.remaining()), names(rest.items()));
        assertEquals(List.of("Document.Doc", "Document.Doc.Form.F2",
            "Document.Doc.Template.T1", "InformationRegister.Reg"), names(rest.items()));

        String owner = StorageMirror.writeParts(project, next, head,
            rest.select(List.of("Document.Doc")).mirrorUpdate(), 12);
        assertEquals(doc("B", form("F1", "one new"), form("F2", "two")),
            new String(StorageMirror.content(project, owner, DOC), StandardCharsets.UTF_8));

        String last = StorageMirror.writeParts(project, owner, head,
            scope(project, owner, head).select(null).mirrorUpdate(), 13);
        assertTrue(StorageMirror.diff(project, last, head).isEmpty());
        assertEquals(head, GitCli.text(repo, "rev-parse", "HEAD"));
        assertEquals("", GitCli.text(repo, "status", "--porcelain"));
    }

    @Test
    public void reportNamesPublishedAndUnpublished() throws Exception {
        var after = base();
        after.put(F1, "changed");
        after.put(REG, plain("InformationRegister", "Reg", "changed"));
        var selection = analyze(base(), after).select(List.of("Document.Doc.Form.F1"));
        String text = selection.report(List.of("Документ.Doc.Форма.F1"),
            List.of("InformationRegister.Reg", "Document.Z"), 1);
        assertTrue(text.contains("Помещено (1): Document.Doc.Form.F1."));
        assertTrue(text.contains("Документ.Doc.Форма.F1"));
        assertTrue(text.contains("НЕ помещено"));
        assertTrue(text.contains("(2): InformationRegister.Reg; ещё 1."));
        assertTrue(selection.report(List.of(), List.of(), 9).contains("не осталось"));
    }

    private static OutgoingPartsScope scope(Path project, String mirror, String head)
            throws Exception {
        var changes = new ArrayList<Change>();
        for (var d : StorageMirror.diff(project, mirror, head)) {
            changes.add(new Change(Path.of(d.path()),
                EdtPathObjectMapper.topObject(Path.of(d.path())),
                d.status().equals("A") ? Kind.ADDED
                    : d.status().equals("D") ? Kind.DELETED : Kind.MODIFIED));
        }
        return OutgoingPartsScope.analyze(changes, new OutgoingPartsScope.Source() {
            @Override public byte[] before(String p) throws IOException, InterruptedException {
                return StorageMirror.content(project, mirror, p);
            }
            @Override public byte[] after(String p) throws IOException, InterruptedException {
                return StorageMirror.content(project, head, p);
            }
        });
    }

    private static String commit(Path repo) throws Exception {
        GitCli.text(repo, "-c", "core.autocrlf=false", "add", "-A");
        GitCli.run(repo, Map.of(), null, "-c", "user.name=t", "-c", "user.email=t@t",
            "-c", "commit.gpgsign=false", "commit", "-q", "-m", "work");
        return GitCli.text(repo, "rev-parse", "HEAD");
    }

    /** Lock XML, Commit XML and the Load list as written for Designer. */
    private static String[] scopes(OutgoingWholeObjectWritePlan plan) throws IOException {
        Path dir = Files.createTempDirectory("sb-parts-scopes");
        plan.writeScopes(dir.resolve("lock.xml"), dir.resolve("commit.xml"),
            dir.resolve("load.txt"));
        return new String[] { Files.readString(dir.resolve("lock.xml")),
            Files.readString(dir.resolve("commit.xml")),
            Files.readString(dir.resolve("load.txt")) };
    }

    private static List<String> concat(List<String> files, String... more) {
        var result = new ArrayList<String>(files);
        result.addAll(List.of(more));
        return result;
    }

    private static void write(Path root, String path, String text) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }
}
