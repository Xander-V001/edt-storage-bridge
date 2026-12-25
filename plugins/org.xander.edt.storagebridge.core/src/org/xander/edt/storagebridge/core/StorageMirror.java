package org.xander.edt.storagebridge.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Mirror of the configuration repository kept in the project's own Git
 * repository under a hidden ref ({@value #REF}): not a branch, never checked
 * out, invisible in EDT branch lists. Each mirror commit holds the EDT
 * project sources exactly as they are in the configuration repository at one
 * revision. Only the plugin writes it; the working tree, the index and the
 * user's branches are never touched (a separate temporary index is used).
 *
 * The mirror is the common ancestor for three-way receive and the reference
 * for "what is not yet in the repository" (mirror..HEAD).
 */
public final class StorageMirror {

    public static final String REF = "refs/storagebridge/mirror";
    private static final String TRAILER = "StorageBridge-Mirror-Revision:";
    private static final Pattern REVISION = Pattern.compile(
        "(?m)^" + Pattern.quote(TRAILER) + "\\s*(\\d+)\\s*$");
    private static final String ZERO = "0000000000000000000000000000000000000000";

    /** A changed file, path relative to the EDT project directory (src/...). */
    public record Difference(String status, String path) {}

    private StorageMirror() {}

    /** Current mirror commit, or null when the mirror does not exist yet. */
    public static String head(Path projectDir) throws IOException, InterruptedException {
        var r = GitCli.exec(projectDir, Map.of(), null,
            "rev-parse", "-q", "--verify", REF + "^{commit}");
        if (r.exit() != 0) return null;
        String sha = new String(r.output(), StandardCharsets.UTF_8).strip();
        return sha.isEmpty() ? null : sha;
    }

    /** Repository revision recorded in a mirror commit, or -1. */
    public static long revision(Path projectDir, String commit)
            throws IOException, InterruptedException {
        if (commit == null) return -1;
        Matcher m = REVISION.matcher(GitCli.text(projectDir,
            "-c", "i18n.logOutputEncoding=UTF-8", "log", "-1", "--format=%B", commit));
        return m.find() ? Long.parseLong(m.group(1)) : -1;
    }

    /**
     * True when the mirror commit itself or one of its first-parent ancestors
     * records exactly the given revision, and all commits in between record
     * higher revisions (a continuous chain, e.g. own publications written
     * after the last processed revision).
     */
    public static boolean descendsFrom(Path projectDir, String mirrorCommit, long revision)
            throws IOException, InterruptedException {
        if (mirrorCommit == null || revision < 1) return false;
        String list = GitCli.text(projectDir, "rev-list", "--first-parent", "--max-count=50",
            mirrorCommit);
        for (String commit : list.split("\\R")) {
            if (commit.isBlank()) continue;
            long r = revision(projectDir, commit.strip());
            if (r == revision) return true;
            if (r < revision) return false;
        }
        return false;
    }

    /**
     * Write a mirror commit whose project src/ is exactly convertedRoot/src.
     * Everything outside the project's src/ is taken from baseTreeish
     * (project settings, other projects), so the commit is a complete
     * project that EDT can read as a comparison source.
     *
     * @param expectedOld mirror commit expected now (null = must not exist);
     *                    the ref is updated atomically against it
     * @return the new mirror commit
     */
    public static String writeFullSource(Path projectDir, Path convertedRoot,
            String baseTreeish, long revision, String expectedOld)
            throws IOException, InterruptedException {
        Path src = convertedRoot.resolve("src");
        if (!Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("В преобразованном каталоге нет src/");
        }
        String prefix = GitCli.text(projectDir, "rev-parse", "--show-prefix");
        Path index = Files.createTempFile("edt-storage-mirror-", ".index");
        Files.delete(index);
        var env = Map.of("GIT_INDEX_FILE", index.toString());
        try {
            GitCli.run(projectDir, env, null, "read-tree", baseTreeish);
            GitCli.run(projectDir, env, null, "rm", "--cached", "-r", "-q", "-f",
                "--ignore-unmatch", "--", "src");
            List<Path> files;
            try (Stream<Path> walk = Files.walk(src)) {
                files = walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .sorted().toList();
            }
            addFiles(projectDir, env, src, files, prefix);
            return commit(projectDir, env, revision, expectedOld);
        } finally {
            Files.deleteIfExists(index);
        }
    }

    /**
     * Write the next mirror commit on top of previousMirror: every top-level
     * object present in convertedRoot/src replaces the same object in the
     * mirror completely (all its files), all other objects stay as they are.
     * The converted directory of a selective receive contains complete
     * objects (with forms/templates) and the complete configuration root.
     */
    public static String writeObjects(Path projectDir, Path convertedRoot,
            String previousMirror, long revision)
            throws IOException, InterruptedException {
        if (previousMirror == null) throw new IOException("Зеркало ещё не создано");
        Path src = convertedRoot.resolve("src");
        if (!Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("В преобразованном каталоге нет src/");
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(src)) {
            files = walk.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                .sorted().toList();
        }
        var ownerPaths = new java.util.LinkedHashSet<String>();
        for (Path f : files) {
            String rel = "src/" + src.relativize(f).toString().replace('\\', '/');
            String owner = EdtPathObjectMapper.topObject(Path.of(rel));
            if (owner == null) {
                throw new IOException("Файл преобразования не относится к объекту: " + rel);
            }
            ownerPaths.addAll(objectPaths(owner));
        }
        String prefix = GitCli.text(projectDir, "rev-parse", "--show-prefix");
        Path index = Files.createTempFile("edt-storage-mirror-", ".index");
        Files.delete(index);
        var env = Map.of("GIT_INDEX_FILE", index.toString());
        try {
            GitCli.run(projectDir, env, null, "read-tree", previousMirror);
            removeFromIndex(projectDir, env, ownerPaths);
            addFiles(projectDir, env, src, files, prefix);
            return commit(projectDir, env, revision, previousMirror);
        } finally {
            Files.deleteIfExists(index);
        }
    }

    /** src paths of a top-level object, as used for whole-object replacement. */
    public static List<String> objectPaths(String owner) {
        if ("Configuration/Configuration".equals(owner)) return List.of("src/Configuration");
        return List.of("src/" + owner, "src/" + owner + ".mdo");
    }

    /**
     * Next mirror commit after a successful publication: the published
     * objects are taken exactly from the published Git commit (their files
     * are what was exported to the repository), all other objects stay.
     */
    public static String writeFromCommit(Path projectDir, String previousMirror,
            String sourceCommit, java.util.Collection<String> owners, long revision)
            throws IOException, InterruptedException {
        return writeParts(projectDir, previousMirror, sourceCommit,
            new OutgoingPartsScope.MirrorUpdate(new java.util.LinkedHashSet<>(owners),
                java.util.Set.of(), Map.of()), revision);
    }

    /** File content in a commit, or null when the commit has no such file. */
    public static byte[] content(Path projectDir, String commit, String path)
            throws IOException, InterruptedException {
        if (GitCli.run(projectDir, Map.of(), null, "ls-tree", "-z", commit, "--", path)
                .length == 0) return null;
        return GitCli.run(projectDir, Map.of(), null, "cat-file", "blob",
            commit + ":./" + path);
    }

    /**
     * Next mirror commit after a publication of changed parts: whole owners
     * and single files are taken from the published commit (a file deleted
     * there disappears), partly published descriptors get the given content.
     * Everything else stays, so unpublished edits remain in mirror..HEAD.
     */
    public static String writeParts(Path projectDir, String previousMirror,
            String sourceCommit, OutgoingPartsScope.MirrorUpdate update, long revision)
            throws IOException, InterruptedException {
        if (previousMirror == null) throw new IOException("Зеркало ещё не создано");
        var paths = new java.util.LinkedHashSet<String>(update.paths());
        for (String owner : update.wholeOwners()) paths.addAll(objectPaths(owner));
        Path index = Files.createTempFile("edt-storage-mirror-", ".index");
        Files.delete(index);
        var env = Map.of("GIT_INDEX_FILE", index.toString());
        try {
            GitCli.run(projectDir, env, null, "read-tree", previousMirror);
            if (!paths.isEmpty()) {
                removeFromIndex(projectDir, env, paths);
                var entries = new ByteArrayOutputStream();
                for (List<String> chunk : chunks(paths)) {
                    var ls = new ArrayList<String>(List.of("ls-tree", "-r", "-z",
                        "--full-name", sourceCommit, "--"));
                    ls.addAll(chunk);
                    entries.writeBytes(GitCli.run(projectDir, Map.of(), null,
                        ls.toArray(String[]::new)));
                }
                if (entries.size() > 0) {
                    GitCli.run(projectDir, env, entries.toByteArray(),
                        "update-index", "-z", "--index-info");
                }
            }
            if (!update.contents().isEmpty()) {
                String prefix = GitCli.text(projectDir, "rev-parse", "--show-prefix");
                var entries = new ByteArrayOutputStream();
                for (var e : update.contents().entrySet()) {
                    String sha = new String(GitCli.run(projectDir, Map.of(), e.getValue(),
                        "hash-object", "-w", "--no-filters", "--stdin"),
                        StandardCharsets.UTF_8).strip();
                    entries.writeBytes(("100644 " + sha + "\t" + prefix + e.getKey())
                        .getBytes(StandardCharsets.UTF_8));
                    entries.write(0);
                }
                GitCli.run(projectDir, env, entries.toByteArray(),
                    "update-index", "-z", "--index-info");
            }
            return commit(projectDir, env, revision, previousMirror);
        } finally {
            Files.deleteIfExists(index);
        }
    }

    /** Result of {@link #alignUntouched}: local files kept, files taken from the mirror. */
    public record Alignment(List<String> localChanges, List<String> restored,
            List<String> deleted) {}

    /**
     * After the EDT three-way merge: every src file the project did NOT change
     * since the branch base (base..head) must be exactly as in the received
     * mirror commit - that is plain three-way semantics. EDT's model merge
     * may serialize such a file differently or recompute it (observed
     * 22.12.2026: Configuration.distr support modes of 134 new library
     * objects lost). Those files are written from the mirror; files the
     * project changed keep the EDT merge result.
     *
     * @param head project HEAD before the merge (the working tree was clean)
     */
    public static Alignment alignUntouched(Path projectDir, String base, String head,
            String next) throws IOException, InterruptedException {
        var local = new java.util.LinkedHashSet<String>(GitCli.nul(GitCli.run(projectDir,
            Map.of(), null, "diff", "--name-only", "-z", "--no-renames", "--relative",
            base, head, "--", "src")));
        var differing = new java.util.LinkedHashSet<String>(GitCli.nul(GitCli.run(projectDir,
            Map.of(), null, "diff", "--name-only", "-z", "--no-renames", "--relative",
            next, "--", "src")));
        differing.addAll(GitCli.nul(GitCli.run(projectDir, Map.of(), null,
            "ls-files", "--others", "--exclude-standard", "-z", "--", "src")));
        differing.removeAll(local);
        var inMirror = new java.util.HashSet<String>();
        for (List<String> chunk : chunks(differing)) {
            var ls = new ArrayList<String>(List.of("ls-tree", "-r", "-z", "--name-only",
                next, "--"));
            ls.addAll(chunk);
            // Without --full-name ls-tree prints paths relative to -C projectDir.
            inMirror.addAll(GitCli.nul(GitCli.run(projectDir, Map.of(), null,
                ls.toArray(String[]::new))));
        }
        var restored = new ArrayList<String>();
        var deleted = new ArrayList<String>();
        for (String p : differing) (inMirror.contains(p) ? restored : deleted).add(p);
        for (List<String> chunk : chunks(restored)) {
            var co = new ArrayList<String>(List.of("checkout", next, "--"));
            co.addAll(chunk);
            GitCli.run(projectDir, Map.of(), null, co.toArray(String[]::new));
        }
        if (!deleted.isEmpty()) {
            removeFromIndex(projectDir, Map.of(), deleted);
            for (String p : deleted) Files.deleteIfExists(projectDir.resolve(p));
        }
        return new Alignment(List.copyOf(local), restored, deleted);
    }

    /**
     * Windows limits a command line to 32767 characters; a receive with its
     * referenced import context easily names hundreds of objects (757 on
     * 17.12.2026). Path arguments are therefore passed in bounded chunks.
     */
    private static final int MAX_ARGS_CHARS = 8000;

    static List<List<String>> chunks(java.util.Collection<String> paths) {
        var result = new ArrayList<List<String>>();
        var current = new ArrayList<String>();
        int length = 0;
        for (String p : paths) {
            if (!current.isEmpty() && length + p.length() + 3 > MAX_ARGS_CHARS) {
                result.add(current);
                current = new ArrayList<>();
                length = 0;
            }
            current.add(p);
            length += p.length() + 3;
        }
        if (!current.isEmpty()) result.add(current);
        return result;
    }

    private static void removeFromIndex(Path projectDir, Map<String, String> env,
            java.util.Collection<String> paths) throws IOException, InterruptedException {
        for (List<String> chunk : chunks(paths)) {
            var rm = new ArrayList<String>(List.of("rm", "--cached", "-r", "-q", "-f",
                "--ignore-unmatch", "--"));
            rm.addAll(chunk);
            GitCli.run(projectDir, env, null, rm.toArray(String[]::new));
        }
    }

    private static void addFiles(Path projectDir, Map<String, String> env, Path src,
            List<Path> files, String prefix) throws IOException, InterruptedException {
        if (files.isEmpty()) return;
        var paths = new StringBuilder();
        for (Path f : files) paths.append(f.toAbsolutePath()).append('\n');
        List<String> shas = hash(projectDir, paths);
        if (shas.size() != files.size()) {
            throw new IOException("git hash-object вернул неполный список");
        }
        var info = new ByteArrayOutputStream();
        for (int i = 0; i < files.size(); i++) {
            String rel = src.relativize(files.get(i)).toString().replace('\\', '/');
            info.writeBytes(("100644 " + shas.get(i) + "\t" + prefix + "src/" + rel)
                .getBytes(StandardCharsets.UTF_8));
            info.write(0);
        }
        GitCli.run(projectDir, env, info.toByteArray(), "update-index", "-z", "--index-info");
    }

    private static String commit(Path projectDir, Map<String, String> env, long revision,
            String expectedOld) throws IOException, InterruptedException {
        String tree = new String(GitCli.run(projectDir, env, null, "write-tree"),
            StandardCharsets.UTF_8).strip();
        String message = "Хранилище: ревизия " + revision + "\n\n"
            + TRAILER + " " + revision + "\n";
        var args = new ArrayList<String>(List.of("commit-tree", tree));
        if (expectedOld != null) {
            args.add("-p");
            args.add(expectedOld);
        }
        String commit = new String(GitCli.run(projectDir, IDENTITY,
            message.getBytes(StandardCharsets.UTF_8), args.toArray(String[]::new)),
            StandardCharsets.UTF_8).strip();
        GitCli.run(projectDir, Map.of(), null, "update-ref",
            "-m", "storagebridge mirror " + revision, REF, commit,
            expectedOld == null ? ZERO : expectedOld);
        return commit;
    }

    private static final Map<String, String> IDENTITY = Map.of(
        "GIT_AUTHOR_NAME", "EDT StorageBridge",
        "GIT_AUTHOR_EMAIL", "storagebridge@localhost",
        "GIT_COMMITTER_NAME", "EDT StorageBridge",
        "GIT_COMMITTER_EMAIL", "storagebridge@localhost");

    /**
     * Base of a branch: the mirror commit whose storage state the branch
     * has completely received. Common ancestor of three-way receive.
     */
    public static String baseRef(String branch) {
        if (branch == null || branch.isBlank()) throw new IllegalArgumentException("branch");
        return "refs/storagebridge/base/" + branch;
    }

    public static String base(Path projectDir, String branch)
            throws IOException, InterruptedException {
        var r = GitCli.exec(projectDir, Map.of(), null,
            "rev-parse", "-q", "--verify", baseRef(branch) + "^{commit}");
        if (r.exit() != 0) return null;
        String sha = new String(r.output(), StandardCharsets.UTF_8).strip();
        return sha.isEmpty() ? null : sha;
    }

    public static void setBase(Path projectDir, String branch, String commit)
            throws IOException, InterruptedException {
        GitCli.run(projectDir, Map.of(), null, "update-ref",
            "-m", "storagebridge base", baseRef(branch), commit);
    }

    private static List<String> hash(Path projectDir, StringBuilder paths)
            throws IOException, InterruptedException {
        String out = new String(GitCli.run(projectDir, Map.of(),
            paths.toString().getBytes(StandardCharsets.UTF_8),
            "hash-object", "-w", "--no-filters", "--stdin-paths"),
            StandardCharsets.UTF_8);
        return out.lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    /** Files of the project's src/ that differ between two commits. */
    public static List<Difference> diff(Path projectDir, String from, String to)
            throws IOException, InterruptedException {
        List<String> records = GitCli.nul(GitCli.run(projectDir, Map.of(), null,
            "diff", "--name-status", "-z", "--no-renames", "--relative",
            from, to, "--", "src"));
        if (records.size() % 2 != 0) throw new IOException("Некорректный вывод git diff");
        var result = new ArrayList<Difference>();
        for (int i = 0; i < records.size(); i += 2) {
            result.add(new Difference(records.get(i), records.get(i + 1)));
        }
        return result;
    }

    /** Group differences by EDT top-level owner (Documents/Больничный, ...). */
    public static Map<String, List<Difference>> byOwner(List<Difference> differences) {
        var owners = new LinkedHashMap<String, List<Difference>>();
        for (var d : differences) {
            String owner = EdtPathObjectMapper.topObject(Path.of(d.path()));
            owners.computeIfAbsent(owner == null ? "(не определён) " + d.path() : owner,
                k -> new ArrayList<>()).add(d);
        }
        return owners;
    }
}
