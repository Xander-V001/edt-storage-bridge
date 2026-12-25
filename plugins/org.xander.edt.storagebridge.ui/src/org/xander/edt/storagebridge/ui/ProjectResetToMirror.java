package org.xander.edt.storagebridge.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.xander.edt.storagebridge.core.EdtPathObjectMapper;
import org.xander.edt.storagebridge.core.GitCli;
import org.xander.edt.storagebridge.core.StorageMirror;

/**
 * «Вернуть проект к хранилищу»: discard ALL project changes (committed and
 * not committed, including new untracked files under src/) by making the
 * project's src/ equal to the storage mirror, then commit that. The
 * repository and the intermediary infobase are not touched; Git history
 * keeps the discarded commits.
 */
final class ProjectResetToMirror {

    private static final String TITLE = "Вернуть проект к хранилищу";

    private ProjectResetToMirror() {}

    static void start(Shell shell, IProject project, StorageProjectSettings.Snapshot settings) {
        Path dir = Path.of(project.getLocation().toOSString());
        final String mirror;
        final long revision;
        final Map<String, List<String>> owners;
        try {
            mirror = StorageMirror.head(dir);
            if (mirror == null) {
                MessageDialog.openInformation(shell, TITLE, "Зеркало хранилища не создано. "
                    + "Создайте его командой «Зеркало хранилища: создать и сверить с проектом».");
                return;
            }
            revision = StorageMirror.revision(dir, mirror);
            owners = changes(dir, mirror);
        } catch (Exception ex) {
            MessageDialog.openWarning(shell, TITLE, "Не удалось сравнить проект с зеркалом: "
                + ex.getMessage());
            return;
        }
        if (owners.isEmpty()) {
            MessageDialog.openInformation(shell, TITLE, "Проект уже совпадает с хранилищем "
                + "(версия " + revision + "). Возвращать нечего.");
            return;
        }
        var text = new StringBuilder("Все изменения проекта относительно хранилища (версия ")
            .append(revision).append(") будут ПОТЕРЯНЫ: закоммиченные и незакоммиченные, ")
            .append("а также новые файлы.\n\nОбъектов: ").append(owners.size()).append('\n');
        int shown = 0;
        for (var e : owners.entrySet()) {
            if (shown++ == 25) { text.append("  …\n"); break; }
            text.append("  ").append(e.getKey()).append(" — файлов ").append(e.getValue().size())
                .append('\n');
        }
        text.append("\nХранилище и база-посредник не изменяются. Отменённые коммиты "
            + "останутся в истории Git.\n\nВернуть проект к хранилищу?");
        if (!MessageDialog.openQuestion(shell, TITLE, text.toString())) return;

        final AutoCloseable lease;
        try {
            lease = ReceiveChangesCoordinator.acquireOutgoingReview(project, settings);
        } catch (IOException ex) {
            MessageDialog.openInformation(shell, TITLE,
                "Для проекта уже выполняется другая операция.");
            return;
        }
        Display display = shell.getDisplay();
        Job job = new Job("1С: Вернуть проект к хранилищу — " + project.getName()) {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                String result;
                boolean ok = true;
                try {
                    if (!mirror.equals(StorageMirror.head(dir))) {
                        throw new IOException("Зеркало изменилось, повторите команду.");
                    }
                    GitCli.run(dir, Map.of(), null, "restore", "--source=" + mirror,
                        "--staged", "--worktree", "--", "src");
                    GitCli.run(dir, Map.of(), null, "clean", "-f", "-d", "-q", "--", "src");
                    project.refreshLocal(IResource.DEPTH_INFINITE, monitor);
                    byte[] staged = GitCli.run(dir, Map.of(), null,
                        "diff", "--cached", "--name-only", "-z", "--", "src");
                    if (staged.length > 0) {
                        String message = "// Проект возвращён к состоянию хранилища: ревизия "
                            + revision + "\n"
                            + "// Все изменения src относительно зеркала хранилища ("
                            + mirror.substring(0, 8) + ") отменены командой плагина; "
                            + "объектов: " + owners.size() + "\n";
                        Path file = Files.createTempFile("edt-storage-reset-", ".txt");
                        try {
                            Files.writeString(file, message, StandardCharsets.UTF_8);
                            GitCli.run(dir, Map.of(), null, "-c", "i18n.commitEncoding=UTF-8",
                                "commit", "--no-verify", "-F", file.toString(), "--", "src");
                        } finally {
                            Files.deleteIfExists(file);
                        }
                        result = "Проект возвращён к хранилищу (версия " + revision
                            + "), коммит " + GitCli.text(dir, "rev-parse", "--short", "HEAD") + ".";
                    } else {
                        result = "Незакоммиченные изменения отменены, проект совпадает "
                            + "с хранилищем (версия " + revision + ").";
                    }
                    int left = changes(dir, mirror).size();
                    if (left != 0) result += "\nОсталось отличий: " + left + ".";
                    BridgeActivator.getDefault().getLog().info("Project reset to mirror: revision="
                        + revision + "; owners=" + owners.size() + "; left=" + left);
                } catch (Exception ex) {
                    ok = false;
                    result = "Не выполнено: " + (ex.getMessage() == null
                        ? ex.getClass().getSimpleName() : ex.getMessage());
                } finally {
                    try { lease.close(); } catch (Exception ignored) { }
                }
                final String text = result;
                final boolean success = ok;
                display.asyncExec(() -> {
                    if (shell.isDisposed()) return;
                    if (success) MessageDialog.openInformation(shell, TITLE, text);
                    else MessageDialog.openWarning(shell, TITLE, text);
                });
                return Status.OK_STATUS;
            }
        };
        job.setUser(true);
        job.schedule();
    }

    /**
     * Everything that differs from the mirror in src/: committed and
     * uncommitted (working tree vs mirror) plus untracked files, by object.
     */
    static Map<String, List<String>> changes(Path dir, String mirror)
            throws IOException, InterruptedException {
        var paths = new ArrayList<String>();
        List<String> records = GitCli.nul(GitCli.run(dir, Map.of(), null,
            "diff", "--name-only", "-z", "--no-renames", "--relative", mirror, "--", "src"));
        paths.addAll(records);
        paths.addAll(GitCli.nul(GitCli.run(dir, Map.of(), null,
            "ls-files", "--others", "--exclude-standard", "-z", "--", "src")));
        var owners = new LinkedHashMap<String, List<String>>();
        for (String p : paths) {
            String owner = EdtPathObjectMapper.topObject(Path.of(p));
            owners.computeIfAbsent(owner == null ? p : owner, k -> new ArrayList<>()).add(p);
        }
        return owners;
    }
}
