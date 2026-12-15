package org.xander.edt.storagebridge.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Outgoing scope of the optional mode "Определять состав помещения по
 * Git-коммитам" (Eclipse-independent core, Git CLI only, read-only).
 *
 * Scope = first-parent commits base..head without the plugin's own receive
 * commits; of the files those commits touched (inside the EDT project
 * directory), only files that really differ between base and head and lie
 * under src/. Owners are derived by EdtPathObjectMapper; additions/removals
 * of a top-level object bring the Configuration root (plan logic).
 * Related objects are not guessed: EDT writes every model change to files.
 */
public final class GitOutgoingScope {

    public static final String MARKER_PREFIX = "StorageBridge-Receive:";
    private static final Pattern MARKER = Pattern.compile(
        "(?m)^(?:// )?" + Pattern.quote(MARKER_PREFIX) + "\\s*\\d+\\s*$");
    private static final Pattern SHA = Pattern.compile("[0-9a-fA-F]{40}|[0-9a-fA-F]{64}");
    private static final int MAX_BYTES = 32 * 1024 * 1024;

    public record Scope(String base, String head, List<String> ownCommits,
            OutgoingMetadataObjectPlan plan, String comment,
            int ignoredNonSourceFiles) {}

    private GitOutgoingScope() {}

    public static boolean isReceiveMessage(String message) {
        return message != null && MARKER.matcher(message).find();
    }

    /**
     * @param projectDir EDT project directory (may be a subdirectory of
     *                   the Git work tree)
     * @param knownReceive lower-case SHAs of receive commits the plugin made
     */
    public static Scope compute(Path projectDir, String base, String head,
            Set<String> knownReceive) throws IOException, InterruptedException {
        if (base == null || !SHA.matcher(base).matches()
                || head == null || !SHA.matcher(head).matches()) {
            throw new IOException("Не определён коммит последнего помещения или HEAD.");
        }
        if (!text(git(projectDir, "rev-parse", "HEAD")).equalsIgnoreCase(head)) {
            throw new IOException("Git HEAD изменился во время подготовки помещения.");
        }
        if (exec(projectDir, "merge-base", "--is-ancestor", base, head).exit() != 0) {
            throw new IOException("Коммит последнего помещения " + base.substring(0, 8)
                + " не является предком HEAD (история переписана: amend/rebase/reset?). "
                + "Укажите базу заново или поместите в обычном режиме.");
        }
        String list = text(git(projectDir, "rev-list", "--first-parent", "--reverse",
            base + ".." + head));
        var own = new ArrayList<String>();
        var ownPaths = new LinkedHashSet<String>();
        var messages = new ArrayList<String>();
        for (String commit : list.lines().map(String::strip)
                .filter(x -> !x.isEmpty()).toList()) {
            String parents = text(git(projectDir, "rev-list", "--parents", "-n", "1", commit));
            if (parents.split("\\s+").length > 2) {
                throw new IOException("Коммит " + commit.substring(0, 8)
                    + " является merge-коммитом. Состав помещения по Git-коммитам "
                    + "для слияний веток не определяется.");
            }
            String message = new String(git(projectDir, "-c", "i18n.logOutputEncoding=UTF-8",
                "log", "-1", "--format=%B", commit), StandardCharsets.UTF_8).strip();
            if (isReceiveMessage(message)) {
                if (knownReceive == null || !knownReceive.contains(commit.toLowerCase())) {
                    throw new IOException("Коммит " + commit.substring(0, 8)
                        + " помечен как получение из хранилища, но создан не "
                        + "плагином или изменён после создания (amend/rebase). "
                        + "Происхождение изменений нельзя установить.");
                }
                continue;
            }
            own.add(commit);
            if (!message.isBlank()) messages.add(message);
            ownPaths.addAll(nulRecords(git(projectDir, "diff-tree", "-r", "--no-commit-id",
                "--name-only", "-z", "--no-renames", "--relative", commit)));
        }
        var selected = new ArrayList<OutgoingDeltaScanner.Change>();
        var owners = new LinkedHashSet<String>();
        int ignored = 0;
        List<String> records = nulRecords(git(projectDir, "diff", "--name-status", "-z",
            "--no-renames", "--relative", base, head));
        if (records.size() % 2 != 0) {
            throw new IOException("Некорректный вывод git diff.");
        }
        for (int i = 0; i < records.size(); i += 2) {
            String status = records.get(i);
            String path = records.get(i + 1);
            if (!ownPaths.contains(path)) continue;
            if (!path.startsWith("src/")) {
                ignored++;
                continue;
            }
            OutgoingDeltaScanner.Kind kind = switch (status) {
                case "A" -> OutgoingDeltaScanner.Kind.ADDED;
                case "D" -> OutgoingDeltaScanner.Kind.DELETED;
                case "M", "T" -> OutgoingDeltaScanner.Kind.MODIFIED;
                default -> throw new IOException("Неподдерживаемое состояние Git: " + status);
            };
            Path relative = Path.of(path);
            String owner = EdtPathObjectMapper.topObject(relative);
            if (owner == null) {
                throw new IOException("Не удалось определить объект метаданных для " + path);
            }
            selected.add(new OutgoingDeltaScanner.Change(relative, owner, kind));
            owners.add(owner);
        }
        var plan = OutgoingMetadataObjectPlan.fromDelta(
            new OutgoingDeltaScanner.Delta(selected, owners));
        return new Scope(base, head, List.copyOf(own), plan,
            String.join("\n", messages), ignored);
    }

    // ------------------------------------------------------------ git CLI

    public record Result(int exit, byte[] output, byte[] error) {}

    /** Run git in dir; non-zero exit is an IOException with git's stderr. */
    public static byte[] git(Path dir, String... args)
            throws IOException, InterruptedException {
        Result result = exec(dir, args);
        if (result.exit() != 0) {
            String detail = new String(result.error(), StandardCharsets.UTF_8).strip();
            if (detail.length() > 300) detail = detail.substring(0, 300);
            throw new IOException("git " + args[0] + " завершился с кодом "
                + result.exit() + (detail.isEmpty() ? "" : ": " + detail));
        }
        return result.output();
    }

    public static Result exec(Path dir, String... args)
            throws IOException, InterruptedException {
        var cmd = new ArrayList<String>();
        cmd.add("git");
        cmd.add("-C");
        cmd.add(dir.toString());
        cmd.add("-c");
        cmd.add("core.quotepath=false");
        java.util.Collections.addAll(cmd, args);
        Path output = Files.createTempFile("edt-storage-git-scope-", ".bin");
        Path error = Files.createTempFile("edt-storage-git-scope-", ".err");
        Process process = null;
        try {
            process = new ProcessBuilder(cmd).redirectError(error.toFile())
                .redirectOutput(output.toFile()).start();
            process.getOutputStream().close();
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                throw new IOException("Истекло время выполнения git " + args[0]);
            }
            if (Files.size(output) > MAX_BYTES) {
                throw new IOException("Слишком большой вывод git " + args[0]);
            }
            byte[] err = Files.size(error) > 64 * 1024 ? new byte[0] : Files.readAllBytes(error);
            return new Result(process.exitValue(), Files.readAllBytes(output), err);
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            Files.deleteIfExists(output);
            Files.deleteIfExists(error);
        }
    }

    public static List<String> nulRecords(byte[] data) {
        var result = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i < data.length; i++) {
            if (data[i] == 0) {
                if (i > start) {
                    result.add(new String(data, start, i - start, StandardCharsets.UTF_8));
                }
                start = i + 1;
            }
        }
        return result;
    }

    public static String text(byte[] data) {
        return new String(data, StandardCharsets.UTF_8).strip();
    }
}
