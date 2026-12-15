package org.xander.edt.storagebridge.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.osgi.service.prefs.BackingStoreException;
import org.osgi.service.prefs.Preferences;
import org.xander.edt.storagebridge.core.GitOutgoingScope;

/**
 * Eclipse side of the optional mode "Определять состав помещения по
 * Git-коммитам". Used ONLY when
 * {@link StorageProjectSettings.Snapshot#gitScopedOutgoing()} is enabled;
 * the default comparison-based route never calls this class.
 * Scope semantics: {@link GitOutgoingScope}.
 */
public final class GitScopedOutgoing {

    private static final String NODE = "org.xander.edt.storagebridge.ui";
    private static final Map<String, GitOutgoingScope.Scope> PREPARED =
        new ConcurrentHashMap<>();

    private GitScopedOutgoing() {}

    /**
     * After a confirmed receive: commit the changed project files with the
     * marker line and remember the commit SHA. Returns a note for the user,
     * or null when the mode is off. Never throws: a failed commit does not
     * undo the confirmed receive.
     */
    static String commitReceive(IProject project,
            StorageProjectSettings.Snapshot settings, long revision) {
        if (settings == null || !settings.gitScopedOutgoing()) return null;
        try {
            Path dir = projectDir(project);
            byte[] status = GitOutgoingScope.git(dir, "status", "--porcelain=v1", "-z",
                "--untracked-files=all", "--", ".");
            if (status.length == 0) {
                return "Файлы проекта не изменились, коммит получения не нужен.";
            }
            GitOutgoingScope.git(dir, "add", "-A", "--", ".");
            String message = "// Получено из хранилища, ревизия " + revision + "\n"
                + "// Коммит создан EDT StorageBridge автоматически после получения изменений.\n"
                + "// " + GitOutgoingScope.MARKER_PREFIX + " " + revision + "\n";
            Path file = Files.createTempFile("edt-storage-receive-commit-", ".txt");
            try {
                Files.writeString(file, message, StandardCharsets.UTF_8);
                GitOutgoingScope.git(dir, "-c", "i18n.commitEncoding=UTF-8", "commit",
                    "--only", "--no-verify", "-F", file.toString(), "--", ".");
            } finally {
                Files.deleteIfExists(file);
            }
            String sha = GitOutgoingScope.text(GitOutgoingScope.git(dir, "rev-parse", "HEAD"));
            rememberReceiveCommit(project, sha);
            BridgeActivator.getDefault().getLog().info(
                "Git-scoped outgoing: receive commit " + sha + "; revision=" + revision);
            return "Создан коммит получения " + sha.substring(0, 8) + ".";
        } catch (Exception ex) {
            BridgeActivator.getDefault().getLog().warn(
                "Git-scoped outgoing: receive commit failed: "
                + ex.getClass().getSimpleName() + ": " + ex.getMessage());
            return "Коммит получения НЕ создан: " + ex.getMessage() + "\n"
                + "Если закоммитить полученные файлы вручную, при помещении "
                + "по Git-коммитам они будут считаться вашими изменениями. "
                + "Подробности в журнале EDT.";
        }
    }

    /** Recent first-parent commits {sha, date, subject} for the first baseline. */
    static List<String[]> recentCommits(IProject project, int count)
            throws IOException, InterruptedException {
        String out = new String(GitOutgoingScope.git(projectDir(project),
            "-c", "i18n.logOutputEncoding=UTF-8", "log", "--first-parent",
            "-n", Integer.toString(count), "--format=%H%x1f%ad%x1f%s%x1e",
            "--date=format:%d.%m.%Y %H:%M"), StandardCharsets.UTF_8);
        var result = new ArrayList<String[]>();
        for (String record : out.split("\u001e")) {
            String r = record.strip();
            if (r.isEmpty()) continue;
            String[] parts = r.split("\u001f", -1);
            if (parts.length == 3) result.add(parts);
        }
        return result;
    }

    static GitOutgoingScope.Scope compute(IProject project, String base, String head)
            throws IOException, InterruptedException {
        var scope = GitOutgoingScope.compute(projectDir(project), base, head,
            receiveCommits(project));
        PREPARED.put(key(project, head), scope);
        return scope;
    }

    /** Scope prepared for exactly this HEAD in the current EDT session. */
    static GitOutgoingScope.Scope prepared(IProject project, String head) {
        return head == null ? null : PREPARED.get(key(project, head));
    }

    private static void rememberReceiveCommit(IProject project, String sha)
            throws BackingStoreException {
        Preferences node = receiveNode(project);
        node.putBoolean(sha.toLowerCase(), true);
        node.flush();
    }

    private static Set<String> receiveCommits(IProject project) throws IOException {
        try {
            return new LinkedHashSet<>(List.of(receiveNode(project).keys()));
        } catch (BackingStoreException ex) {
            throw new IOException("Не удалось прочитать журнал коммитов получения.", ex);
        }
    }

    private static Preferences receiveNode(IProject project) {
        return InstanceScope.INSTANCE.getNode(NODE).node("gitScopedReceiveCommits")
            .node(Integer.toHexString(key(project, "").hashCode()));
    }

    private static String key(IProject project, String head) {
        return project.getLocationURI().normalize() + "\0" + head.toLowerCase();
    }

    private static Path projectDir(IProject project) throws IOException {
        if (project == null || project.getLocation() == null) {
            throw new IOException("Каталог проекта EDT недоступен.");
        }
        return Path.of(project.getLocation().toOSString());
    }
}
