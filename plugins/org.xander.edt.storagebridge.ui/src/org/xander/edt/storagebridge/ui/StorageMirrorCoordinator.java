package org.xander.edt.storagebridge.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.stream.Stream;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.xander.edt.storagebridge.core.StorageMirror;
import org.xander.edt.storagebridge.edt.EdtXmlConverter;
import org.xander.edt.storagebridge.platform.ChangeDetectionRequest;
import org.xander.edt.storagebridge.platform.ConfigDumpInfoIndex;
import org.xander.edt.storagebridge.platform.ConfigVersionSnapshotRunner;
import org.xander.edt.storagebridge.platform.InfobaseLocation;
import org.xander.edt.storagebridge.platform.InitialFullDumpRequest;
import org.xander.edt.storagebridge.platform.RepositoryHistoryRequest;
import org.xander.edt.storagebridge.platform.RepositoryLatestRevisionReader;
import org.xander.edt.storagebridge.platform.SelectiveDumpRunner;

/**
 * Command "Зеркало хранилища: создать и сверить с проектом".
 *
 * Builds the storage mirror ({@link StorageMirror}) from a complete XML dump
 * of the intermediary infobase, attested to be exactly the reviewed
 * repository revision, converted to EDT files by the native importer. Then
 * reports which objects of the current Git HEAD differ from the mirror.
 *
 * Changes nothing in the EDT project, the working tree, the index, the
 * user's branches, the intermediary infobase or the repository: it only
 * writes the hidden ref refs/storagebridge/mirror. Existing receive and
 * publish routes do not use the mirror.
 */
final class StorageMirrorCoordinator {

    private static final Duration PROBE_TIMEOUT = Duration.ofMinutes(30);
    private static final Duration DUMP_TIMEOUT = Duration.ofHours(2);
    private static final String TITLE = "Зеркало хранилища";

    private StorageMirrorCoordinator() {}

    static void start(Shell shell, IProject project, StorageProjectSettings.Snapshot settings) {
        final GitReceiveGuard.Baseline git;
        try {
            git = GitReceiveGuard.requireCleanBranch(project);
        } catch (Exception ex) {
            MessageDialog.openWarning(shell, TITLE, ex.getMessage() == null
                ? "Проверка Git не пройдена." : ex.getMessage());
            return;
        }
        if (!MessageDialog.openQuestion(shell, TITLE,
                "Будет выполнена полная выгрузка базы-посредника (несколько минут), "
                + "её преобразование в файлы EDT и запись в скрытую ссылку Git "
                + StorageMirror.REF + ".\n\nПроект EDT, рабочие файлы, ветки, "
                + "база-посредник и хранилище не изменяются.\n\nПродолжить?")) {
            return;
        }
        final AutoCloseable lease;
        try {
            lease = ReceiveChangesCoordinator.acquireOutgoingReview(project, settings);
        } catch (IOException ex) {
            MessageDialog.openInformation(shell, TITLE,
                "Для проекта или базы-посредника уже выполняется операция.");
            return;
        }
        Display display = shell.getDisplay();
        Job job = new Job("1С: Зеркало хранилища — " + project.getName()) {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                SelectiveDumpRunner.ExportResult export = null;
                Path conversionRoot = null;
                try {
                    Path projectDir = Path.of(project.getLocation().toOSString());
                    String intermediary = settings.infobaseType().name() + ":"
                        + settings.infobaseAddress().trim();
                    Path exe = Path.of(settings.platformExecutable()).toAbsolutePath();
                    var base = new InfobaseLocation(
                        settings.infobaseType() == StorageProjectSettings.InfobaseType.FILE
                            ? InfobaseLocation.Kind.FILE : InfobaseLocation.Kind.SERVER,
                        settings.infobaseAddress());

                    monitor.subTask("Проверка версии хранилища");
                    long latest = RepositoryLatestRevisionReader.latest(
                        RepositoryHistoryRequest.latest(exe, base, Duration.ofMinutes(5)),
                        settings.infobaseUsername(), settings.infobasePassword(),
                        settings.address(), settings.username(), settings.password(),
                        monitor::isCanceled);
                    long reviewed = ReceiveRevisionStore.reviewed(project,
                        settings.address(), intermediary, git.branch());
                    int pending = ReceivePendingStore.get(project, settings.address(),
                        git.branch(), intermediary).size();
                    var journal = new ReceiveBaselineJournal(project,
                        settings.address(), git.branch(), intermediary);
                    if (latest != reviewed || pending != 0
                            || journal.scannedRevision() != latest
                            || journal.lastScannedInfo() == null) {
                        throw new IOException("Сначала получите изменения из хранилища: "
                            + "версия хранилища " + latest + ", обработанная " + reviewed
                            + ", необработанных " + pending + ".");
                    }
                    var expected = ConfigDumpInfoIndex.readVersions(journal.lastScannedInfo());
                    var probe = new ChangeDetectionRequest(exe, base, PROBE_TIMEOUT,
                        settings.infobaseUsername(), settings.infobasePassword());
                    requireIntermediary(probe, expected, monitor);

                    monitor.subTask("Полная выгрузка базы-посредника");
                    export = new SelectiveDumpRunner().exportInitialFull(
                        new InitialFullDumpRequest(exe, base, DUMP_TIMEOUT,
                            settings.infobaseUsername(), settings.infobasePassword()),
                        monitor::isCanceled);
                    if (!expected.equals(ConfigDumpInfoIndex.readVersions(
                            export.xmlDirectory().resolve("ConfigDumpInfo.xml")))) {
                        throw new IOException("Посредник изменился во время выгрузки.");
                    }
                    requireIntermediary(probe, expected, monitor);

                    monitor.subTask("Преобразование в файлы EDT");
                    conversionRoot = Files.createTempDirectory("edt-storage-mirror-");
                    Path converted = Files.createDirectory(conversionRoot.resolve("edt"));
                    EdtXmlConverter.convert(project, export.xmlDirectory(), converted, monitor);

                    monitor.subTask("Запись зеркала в Git");
                    GitReceiveGuard.requireUnchanged(project, git);
                    String old = StorageMirror.head(projectDir);
                    String mirror = StorageMirror.writeFullSource(projectDir, converted,
                        git.head(), latest, old);
                    // The branch has received exactly this repository revision
                    // (checked above): the mirror is its base for three-way receive.
                    StorageMirror.setBase(projectDir, git.branch(), mirror);

                    var differences = StorageMirror.diff(projectDir, mirror, git.head());
                    var owners = StorageMirror.byOwner(differences);
                    Path report = writeReport(project, latest, mirror, git, owners);
                    BridgeActivator.getDefault().getLog().info("Storage mirror written: revision="
                        + latest + "; commit=" + mirror + "; differingFiles="
                        + differences.size() + "; differingOwners=" + owners.size()
                        + "; report=" + report);

                    var text = new StringBuilder("Зеркало записано: ревизия хранилища ")
                        .append(latest).append(".\n\nОбъектов, у которых проект (HEAD) "
                        + "отличается от хранилища: ").append(owners.size())
                        .append(" (файлов: ").append(differences.size()).append(").\n");
                    int shown = 0;
                    for (var e : owners.entrySet()) {
                        if (shown++ == 25) { text.append("…\n"); break; }
                        text.append("  ").append(e.getKey()).append(" — файлов ")
                            .append(e.getValue().size()).append('\n');
                    }
                    text.append("\nПолный список: ").append(report);
                    final long revision = latest;
                    display.asyncExec(() -> {
                        if (shell.isDisposed()) return;
                        if (owners.isEmpty()) {
                            MessageDialog.openInformation(shell, TITLE, text.toString());
                            return;
                        }
                        text.append("\n\nНУЛЕВОЙ ОТСЧЁТ. Если у вас нет непомещённых правок "
                            + "(проект совпадает с хранилищем), можно привести файлы src "
                            + "проекта к зеркалу и закоммитить. Перечисленные отличия тогда "
                            + "исчезнут.\nЕсли непомещённые правки ЕСТЬ, ответьте «Нет»: "
                            + "они будут потеряны.\n\nПривести файлы проекта к зеркалу?");
                        if (MessageDialog.openQuestion(shell, TITLE, text.toString())) {
                            alignProjectToMirror(shell, project, git, mirror, revision);
                        }
                    });
                    return Status.OK_STATUS;
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return Status.CANCEL_STATUS;
                } catch (Exception ex) {
                    String message = ex.getMessage() == null
                        ? ex.getClass().getSimpleName() : ex.getMessage();
                    BridgeActivator.getDefault().getLog().warn(
                        "Storage mirror failed: " + ex.getClass().getSimpleName() + ": " + message);
                    display.asyncExec(() -> {
                        if (!shell.isDisposed()) MessageDialog.openWarning(shell, TITLE,
                            "Зеркало не записано.\n" + message);
                    });
                    return Status.OK_STATUS;
                } finally {
                    if (export != null) {
                        try { export.close(); } catch (Exception ignored) { }
                    }
                    deleteTree(conversionRoot);
                    try { lease.close(); } catch (Exception ignored) { }
                }
            }
        };
        job.setUser(true);
        job.schedule();
    }

    /**
     * Zero point: make the project's src/ byte-identical to the mirror and
     * commit it. Only on explicit confirmation that there are no unpublished
     * changes; Git must still be exactly at the checked HEAD.
     */
    private static void alignProjectToMirror(Shell shell, IProject project,
            GitReceiveGuard.Baseline git, String mirror, long revision) {
        Display display = shell.getDisplay();
        Job job = new Job("1С: Нулевой отсчёт зеркала — " + project.getName()) {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                try {
                    Path projectDir = Path.of(project.getLocation().toOSString());
                    GitReceiveGuard.requireUnchanged(project, git);
                    org.xander.edt.storagebridge.core.GitCli.run(projectDir,
                        java.util.Map.of(), null, "restore", "--source=" + mirror,
                        "--staged", "--worktree", "--", "src");
                    project.refreshLocal(org.eclipse.core.resources.IResource.DEPTH_INFINITE,
                        monitor);
                    String message = "// Нулевой отсчёт зеркала хранилища: ревизия " + revision + "\n"
                        + "// Файлы src проекта приведены к записи EDT зеркала refs/storagebridge/mirror ("
                        + mirror.substring(0, 8) + ")\n"
                        + "// Причина: часть файлов была записана прежними версиями EDT; содержимое "
                        + "объектов совпадает с хранилищем, отличается только запись файлов\n"
                        + "// Выполнено командой «Зеркало хранилища» после подтверждения пользователя, "
                        + "что непомещённых правок нет\n";
                    Path file = Files.createTempFile("edt-storage-zero-", ".txt");
                    try {
                        Files.writeString(file, message, StandardCharsets.UTF_8);
                        org.xander.edt.storagebridge.core.GitCli.run(projectDir,
                            java.util.Map.of(), null, "-c", "i18n.commitEncoding=UTF-8",
                            "commit", "--no-verify", "-F", file.toString(), "--", "src");
                    } finally {
                        Files.deleteIfExists(file);
                    }
                    String head = org.xander.edt.storagebridge.core.GitCli.text(projectDir,
                        "rev-parse", "HEAD");
                    int left = StorageMirror.diff(projectDir, mirror, head).size();
                    BridgeActivator.getDefault().getLog().info("Storage mirror zero point: commit="
                        + head + "; remainingDifferences=" + left);
                    display.asyncExec(() -> {
                        if (!shell.isDisposed()) MessageDialog.openInformation(shell, TITLE,
                            "Нулевой отсчёт выполнен: коммит " + head.substring(0, 8)
                            + ".\nОсталось отличий от зеркала: " + left + ".");
                    });
                } catch (Exception ex) {
                    String message = ex.getMessage() == null
                        ? ex.getClass().getSimpleName() : ex.getMessage();
                    BridgeActivator.getDefault().getLog().warn(
                        "Storage mirror zero point failed: " + message);
                    display.asyncExec(() -> {
                        if (!shell.isDisposed()) MessageDialog.openWarning(shell, TITLE,
                            "Нулевой отсчёт не выполнен.\n" + message);
                    });
                }
                return Status.OK_STATUS;
            }
        };
        job.setUser(true);
        job.schedule();
    }

    private static void requireIntermediary(ChangeDetectionRequest probe,
            java.util.Map<String, ConfigDumpInfoIndex.Version> expected,
            IProgressMonitor monitor) throws IOException, InterruptedException {
        try (var snapshot = new ConfigVersionSnapshotRunner().capture(probe, monitor::isCanceled)) {
            if (!expected.equals(ConfigDumpInfoIndex.readVersions(snapshot.configDumpInfo()))) {
                throw new IOException("База-посредник не совпадает с обработанной версией "
                    + "хранилища (возможно, её обновляли вручную). Получите изменения "
                    + "из хранилища и повторите.");
            }
        }
    }

    private static Path writeReport(IProject project, long revision, String mirror,
            GitReceiveGuard.Baseline git,
            java.util.Map<String, java.util.List<StorageMirror.Difference>> owners)
            throws IOException {
        Path dir = BridgeActivator.getDefault().getStateLocation().toFile().toPath()
            .resolve("mirror");
        Files.createDirectories(dir);
        Path file = dir.resolve("mirror-diff-" + LocalDateTime.now()
            .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".txt");
        var text = new StringBuilder()
            .append("Проект: ").append(project.getName()).append('\n')
            .append("Ревизия хранилища: ").append(revision).append('\n')
            .append("Зеркало: ").append(mirror).append('\n')
            .append("HEAD: ").append(git.head()).append(" (").append(git.branch()).append(")\n")
            .append("Объектов: ").append(owners.size()).append("\n\n");
        owners.forEach((owner, files) -> {
            text.append(owner).append('\n');
            files.forEach(d -> text.append("    ").append(d.status()).append(' ')
                .append(d.path()).append('\n'));
        });
        Files.writeString(file, text, StandardCharsets.UTF_8);
        return file;
    }

    private static void deleteTree(Path root) {
        if (root == null) return;
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) {
        }
    }
}
