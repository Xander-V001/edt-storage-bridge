package org.xander.edt.storagebridge.core.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.Test;
import org.xander.edt.storagebridge.core.GitCli;
import org.xander.edt.storagebridge.core.StorageMirror;

/**
 * The EDT project is a SUBDIRECTORY of the Git work tree, as in real use.
 * The mirror must never touch the working tree, the index or the branches.
 */
public class StorageMirrorTest {

    private static void write(Path root, String path, String text) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private static String git(Path dir, String... args) throws Exception {
        return GitCli.text(dir, args);
    }

    @Test
    public void mirrorIsHiddenAndDiffShowsUnpublishedObjects() throws Exception {
        Path repo = Files.createTempDirectory("sb-mirror");
        git(repo, "init", "-q");
        write(repo, "Proj/DT-INF/PROJECT.PMF", "pmf");
        write(repo, "Proj/src/Documents/Doc1/Doc1.mdo", "doc1");
        write(repo, "Proj/src/Documents/Doc1/ManagerModule.bsl", "a\r\nmine\r\n");
        write(repo, "Proj/src/Catalogs/Cat1/Cat1.mdo", "cat1");
        git(repo, "add", "-A");
        GitCli.run(repo, Map.of(), null, "-c", "user.name=t", "-c", "user.email=t@t",
            "-c", "commit.gpgsign=false", "commit", "-q", "-m", "work");
        String head = git(repo, "rev-parse", "HEAD");
        String branches = git(repo, "branch", "-a");
        Path proj = repo.resolve("Proj");

        // "Storage" state: Doc1 without my line, Cat1 changed, Cat2 exists there.
        Path converted = Files.createTempDirectory("sb-mirror-conv");
        write(converted, "src/Documents/Doc1/Doc1.mdo", "doc1");
        write(converted, "src/Documents/Doc1/ManagerModule.bsl", "a\r\n");
        write(converted, "src/Catalogs/Cat1/Cat1.mdo", "cat1 storage");
        write(converted, "src/Catalogs/Cat2/Cat2.mdo", "cat2");

        assertNull(StorageMirror.head(proj));
        String mirror = StorageMirror.writeFullSource(proj, converted, head, 29703, null);

        assertEquals(mirror, StorageMirror.head(proj));
        assertEquals(29703, StorageMirror.revision(proj, mirror));
        assertEquals(head, git(repo, "rev-parse", "HEAD"));
        assertEquals(branches, git(repo, "branch", "-a"));
        assertEquals("", git(repo, "status", "--porcelain"));
        assertEquals("a\r\nmine\r\n", Files.readString(
            proj.resolve("src/Documents/Doc1/ManagerModule.bsl"), StandardCharsets.UTF_8));
        // Byte-exact content (CRLF kept) and project files outside src/ kept.
        assertEquals("a\r\n", new String(GitCli.run(repo, Map.of(), null, "show",
            mirror + ":Proj/src/Documents/Doc1/ManagerModule.bsl"), StandardCharsets.UTF_8));
        assertEquals("pmf", git(repo, "show", mirror + ":Proj/DT-INF/PROJECT.PMF"));

        var owners = StorageMirror.byOwner(StorageMirror.diff(proj, mirror, head));
        assertEquals(3, owners.size());
        assertTrue(owners.containsKey("Documents/Doc1"));
        assertTrue(owners.containsKey("Catalogs/Cat1"));
        assertTrue(owners.containsKey("Catalogs/Cat2"));
        assertEquals("D", owners.get("Catalogs/Cat2").get(0).status());
    }

    @Test
    public void receivedObjectsReplaceWholeObjectsOthersStay() throws Exception {
        Path repo = Files.createTempDirectory("sb-mirror");
        git(repo, "init", "-q");
        write(repo, "Proj/DT-INF/PROJECT.PMF", "pmf");
        write(repo, "Proj/src/Configuration/Configuration.mdo", "cfg1");
        write(repo, "Proj/src/Documents/Doc1/Doc1.mdo", "doc1");
        write(repo, "Proj/src/Documents/Doc1/Forms/Old/Form.form", "old form");
        write(repo, "Proj/src/Catalogs/Cat1/Cat1.mdo", "cat1");
        git(repo, "add", "-A");
        GitCli.run(repo, Map.of(), null, "-c", "user.name=t", "-c", "user.email=t@t",
            "-c", "commit.gpgsign=false", "commit", "-q", "-m", "work");
        String head = git(repo, "rev-parse", "HEAD");
        Path proj = repo.resolve("Proj");
        Path full = Files.createTempDirectory("sb-mirror-conv");
        write(full, "src/Configuration/Configuration.mdo", "cfg1");
        write(full, "src/Documents/Doc1/Doc1.mdo", "doc1");
        write(full, "src/Documents/Doc1/Forms/Old/Form.form", "old form");
        write(full, "src/Catalogs/Cat1/Cat1.mdo", "cat1");
        String n1 = StorageMirror.writeFullSource(proj, full, head, 100, null);
        StorageMirror.setBase(proj, "master", n1);
        assertEquals(n1, StorageMirror.base(proj, "master"));

        // Revision 101: Doc1 lost its form and got a new one; root changed.
        Path delta = Files.createTempDirectory("sb-mirror-conv");
        write(delta, "src/Configuration/Configuration.mdo", "cfg2");
        write(delta, "src/Documents/Doc1/Doc1.mdo", "doc1 v2");
        write(delta, "src/Documents/Doc1/Forms/New/Form.form", "new form");
        String n2 = StorageMirror.writeObjects(proj, delta, n1, 101);

        assertEquals(101, StorageMirror.revision(proj, n2));
        assertEquals(n1, git(repo, "rev-parse", n2 + "^"));
        var files = StorageMirror.diff(proj, n1, n2);
        var paths = files.stream().map(d -> d.status() + " " + d.path()).sorted().toList();
        assertEquals(java.util.List.of(
            "A src/Documents/Doc1/Forms/New/Form.form",
            "D src/Documents/Doc1/Forms/Old/Form.form",
            "M src/Configuration/Configuration.mdo",
            "M src/Documents/Doc1/Doc1.mdo"), paths);
        assertEquals("cat1", git(repo, "show", n2 + ":Proj/src/Catalogs/Cat1/Cat1.mdo"));
        assertEquals("pmf", git(repo, "show", n2 + ":Proj/DT-INF/PROJECT.PMF"));
        assertEquals(n1, StorageMirror.base(proj, "master"));
        assertEquals(head, git(repo, "rev-parse", "HEAD"));
        assertEquals("", git(repo, "status", "--porcelain"));
    }

    @Test
    public void publishedObjectsComeFromThePublishedCommit() throws Exception {
        Path repo = Files.createTempDirectory("sb-mirror");
        git(repo, "init", "-q");
        write(repo, "Proj/src/Documents/Doc1/Doc1.mdo", "doc1");
        write(repo, "Proj/src/Catalogs/Cat1/Cat1.mdo", "cat1");
        git(repo, "add", "-A");
        GitCli.run(repo, Map.of(), null, "-c", "user.name=t", "-c", "user.email=t@t",
            "-c", "commit.gpgsign=false", "commit", "-q", "-m", "base");
        Path proj = repo.resolve("Proj");
        Path conv = Files.createTempDirectory("sb-mirror-conv");
        write(conv, "src/Documents/Doc1/Doc1.mdo", "doc1");
        write(conv, "src/Catalogs/Cat1/Cat1.mdo", "cat1");
        String n1 = StorageMirror.writeFullSource(proj,
            conv, git(repo, "rev-parse", "HEAD"), 200, null);
        // Local work: Doc1 changed (published), Cat1 changed (not published).
        write(repo, "Proj/src/Documents/Doc1/Doc1.mdo", "doc1 mine");
        write(repo, "Proj/src/Documents/Doc1/ObjectModule.bsl", "new module");
        write(repo, "Proj/src/Catalogs/Cat1/Cat1.mdo", "cat1 mine");
        git(repo, "add", "-A");
        GitCli.run(repo, Map.of(), null, "-c", "user.name=t", "-c", "user.email=t@t",
            "-c", "commit.gpgsign=false", "commit", "-q", "-m", "work");
        String head = git(repo, "rev-parse", "HEAD");

        String n2 = StorageMirror.writeFromCommit(proj, n1, head,
            java.util.List.of("Documents/Doc1"), 201);

        assertEquals(201, StorageMirror.revision(proj, n2));
        assertEquals("doc1 mine", git(repo, "show", n2 + ":Proj/src/Documents/Doc1/Doc1.mdo"));
        assertEquals("new module",
            git(repo, "show", n2 + ":Proj/src/Documents/Doc1/ObjectModule.bsl"));
        assertEquals("cat1", git(repo, "show", n2 + ":Proj/src/Catalogs/Cat1/Cat1.mdo"));
        var left = StorageMirror.diff(proj, n2, head);
        assertEquals(1, left.size());
        assertEquals("src/Catalogs/Cat1/Cat1.mdo", left.get(0).path());
    }

    @Test
    public void updateIsAtomicAgainstExpectedOld() throws Exception {
        Path repo = Files.createTempDirectory("sb-mirror");
        git(repo, "init", "-q");
        write(repo, "Proj/src/Catalogs/Cat1/Cat1.mdo", "cat1");
        git(repo, "add", "-A");
        GitCli.run(repo, Map.of(), null, "-c", "user.name=t", "-c", "user.email=t@t",
            "-c", "commit.gpgsign=false", "commit", "-q", "-m", "work");
        String head = git(repo, "rev-parse", "HEAD");
        Path proj = repo.resolve("Proj");
        Path converted = Files.createTempDirectory("sb-mirror-conv");
        write(converted, "src/Catalogs/Cat1/Cat1.mdo", "cat1");

        String first = StorageMirror.writeFullSource(proj, converted, head, 10, null);
        String second = StorageMirror.writeFullSource(proj, converted, head, 11, first);
        assertEquals(first, git(repo, "rev-parse", second + "^"));
        try {
            StorageMirror.writeFullSource(proj, converted, head, 12, first);
            fail("A stale expected mirror commit must be refused");
        } catch (IOException expected) {
            assertEquals(second, StorageMirror.head(proj));
        }
    }
}
