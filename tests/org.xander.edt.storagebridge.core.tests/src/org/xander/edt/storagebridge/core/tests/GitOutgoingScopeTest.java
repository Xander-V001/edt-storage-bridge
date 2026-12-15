package org.xander.edt.storagebridge.core.tests;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import org.junit.Test;
import org.xander.edt.storagebridge.core.GitOutgoingScope;

/**
 * Scenario: base, receive R1, own W1 (module change, new catalog, root,
 * non-source file, file outside the project, temporary change), own W2
 * (reverts the temporary change), receive R2 (touches W1's module too).
 * The EDT project is a SUBDIRECTORY of the Git work tree, as in real use.
 */
public class GitOutgoingScopeTest {

    private Path repo;

    private void write(String path, String text) throws IOException {
        Path file = repo.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private String commit(String message) throws Exception {
        GitOutgoingScope.git(repo, "add", "-A");
        GitOutgoingScope.git(repo, "-c", "user.name=t", "-c", "user.email=t@t",
            "-c", "commit.gpgsign=false", "commit", "-q", "-m", message);
        return GitOutgoingScope.text(GitOutgoingScope.git(repo, "rev-parse", "HEAD"));
    }

    private String[] scenario() throws Exception {
        repo = Files.createTempDirectory("sb-git-scope");
        GitOutgoingScope.git(repo, "init", "-q");
        write("Proj/src/Documents/Doc1/Doc1.mdo", "doc1");
        write("Proj/src/Documents/Doc1/ObjectModule.bsl", "a\nb\nc\n");
        write("Proj/src/Catalogs/Cat1/Cat1.mdo", "cat1");
        write("Proj/src/Configuration/Configuration.mdo", "cfg1");
        write("Proj/src/CommonModules/M1/M1.mdo", "m1");
        write("Proj/src/CommonModules/M1/Module.bsl", "x\n");
        write("Proj/DT-INF/PROJECT.PMF", "pmf");
        write("README", "r");
        String base = commit("base");
        write("Proj/src/Catalogs/Cat1/Cat1.mdo", "cat1 v2");
        String r1 = commit("// Получено из хранилища, ревизия 10\n// StorageBridge-Receive: 10");
        write("Proj/src/Documents/Doc1/ObjectModule.bsl", "a\nb mine\nc\n");
        write("Proj/src/Catalogs/Cat2/Cat2.mdo", "cat2");
        write("Proj/src/Configuration/Configuration.mdo", "cfg2");
        write("Proj/DT-INF/PROJECT.PMF", "pmf2");
        write("README", "r2");
        write("Proj/src/CommonModules/M1/Module.bsl", "x\ntmp\n");
        commit("// W1");
        write("Proj/src/CommonModules/M1/Module.bsl", "x\n");
        commit("// W2");
        write("Proj/src/Documents/Doc1/ObjectModule.bsl", "a theirs\nb mine\nc\n");
        write("Proj/src/Catalogs/Cat1/Cat1.mdo", "cat1 v3");
        String r2 = commit("// Получено из хранилища, ревизия 11\n// StorageBridge-Receive: 11");
        return new String[] { base, r1, r2 };
    }

    @Test
    public void ownCommitsOnlyWithoutReceivedAndRevertedChanges() throws Exception {
        String[] c = scenario();
        var scope = GitOutgoingScope.compute(repo.resolve("Proj"), c[0], c[2],
            Set.of(c[1].toLowerCase(), c[2].toLowerCase()));

        assertEquals(2, scope.ownCommits().size());
        assertEquals(Set.of("Documents/Doc1", "Catalogs/Cat2", "Configuration/Configuration"),
            scope.plan().owners().keySet());
        assertTrue(scope.plan().owners().get("Catalogs/Cat2").added());
        assertTrue(scope.plan().exportableOwners().contains("Configuration/Configuration"));
        assertEquals(1, scope.ignoredNonSourceFiles());
        assertEquals("// W1\n// W2", scope.comment());
    }

    @Test
    public void unknownReceiveCommitIsRefused() throws Exception {
        String[] c = scenario();
        try {
            GitOutgoingScope.compute(repo.resolve("Proj"), c[0], c[2],
                Set.of(c[1].toLowerCase()));
            fail("A marked commit not made by the plugin must be refused");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains(c[2].substring(0, 8)));
        }
    }

    @Test
    public void baseOutsideHistoryIsRefused() throws Exception {
        String[] c = scenario();
        String branch = GitOutgoingScope.text(
            GitOutgoingScope.git(repo, "branch", "--show-current"));
        GitOutgoingScope.git(repo, "checkout", "-q", "--orphan", "other");
        write("Proj/src/Documents/Doc1/Doc1.mdo", "other");
        String foreign = commit("other root");
        GitOutgoingScope.git(repo, "checkout", "-q", "-f", branch);
        String head = GitOutgoingScope.text(GitOutgoingScope.git(repo, "rev-parse", "HEAD"));
        assertEquals(c[2], head);
        try {
            GitOutgoingScope.compute(repo.resolve("Proj"), foreign, head, Set.of());
            fail("A base that is not an ancestor of HEAD must be refused");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("не является предком"));
        }
    }
}
