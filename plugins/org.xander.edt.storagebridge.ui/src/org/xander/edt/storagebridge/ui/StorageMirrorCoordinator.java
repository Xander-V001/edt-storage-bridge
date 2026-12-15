package org.xander.edt.storagebridge.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.IResource;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.xander.edt.storagebridge.core.GitCli;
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
 * "Зеркало хранилища: создать и сверить с проектом" — menu command and MCP
 * tool create_storage_mirror.
 *
 * Builds the storage mirror ({@link StorageMirror}) from a complete XML dump
 * of the intermediary infobase, attested to be exactly the reviewed
 * repository revision, converted by the native EDT importer; sets the branch
 * base to it; reports which objects of HEAD differ from the mirror. Optional
 * zero point: make the project's src/ byte-identical to the mirror and commit.
 *
 * Changes nothing in the intermediary infobase or the repository.
 */
final class StorageMirrorCoordinator {

    private static final Duration PROBE_TIMEOUT = Duration.ofMinutes(30);
    private static final Duration DUMP_TIMEOUT = Duration.ofHours(2);
    private static final String TITLE = "Зеркало хранилища";

    private record Outcome(long revision, String mirror,
            Map<String, List<StorageMirror.Difference>> owners, int files, Path report) {}

    private StorageMirrorCoordinator() {}

    /** Menu command: confirmation, then the job; results in dialogs. */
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
        schedule(shell.getDisplay(), shell, project, settings, git, null, false);
    }

    /** MCP tool: no dialogs; result and errors go to the operation. */
    static void startFromMcp(Display display, IProject project,
            StorageProjectSettings.Snapshot settings, BridgeMcpOperations.Operation operation,
            boolean alignProject) {
        final GitReceiveGuard.Baseline git;
        try {
            git = GitReceiveGuard.requireCleanBranch(project);
        } catch (Exception ex) {
            BridgeMcpOperations.failed(operation, "GIT", ex.getMessage() == null
                ? "Проверка Git не пройдена." : ex.getMessage(), false);
            return;
        }
        schedule(display, null, project, settings, git, operation, alignProject);
    }

    private static void schedule(Display display, Shell shell, IProject project,
            StorageProjectSettings.Snapshot settings, GitReceiveGuard.Baseline git,
            BridgeMcpOperations.Operation operation, boolean alignProject) {
        final AutoCloseable lease;
        try {
            lease = ReceiveChangesCoordinator.acquireOutgoingReview(project, settings);
        } catch (IOException ex) {
            report(display, shell, operation, false, "BUSY",
                "Для проекта или базы-посредника уже выполняется операция.");
            return;
        }
        if (operation != null) BridgeMcpOperations.stage(operation, "MIRROR");
        Job job = new Job("1С: Зеркало хранилища — " + project.getName()) {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                try {
                    Outcome outcome = build(project, settings, git, monitor);
                    String summary = summary(outcome);
                    if (outcome.owners().isEmpty()) {
                        report(display, shell, operation, true, "MIRROR", summary);
                    } else if (operation != null) {
                        if (alignProject) {
                            String head = align(project, git, outcome.mirror(),
                                outcome.revision(), monitor);
                            report(display, null, operation, true, "ZERO_POINT", summary
                                + "\nНулевой отсчёт выполнен: коммит " + head.substring(0, 8)
                                + ". Отличий от зеркала: " + StorageMirror.diff(
                                    projectDir(project), outcome.mirror(), head).size() + ".");
                        } else {
                            report(display, null, operation, true, "MIRROR", summary
                                + "\nНулевой отсчёт не выполнялся (alignProject=false).");
                        }
                    } else {
                        display.asyncExec(() -> askZeroPoint(shell, project, git, outcome,
                            summary));
                    }
                    return Status.OK_STATUS;
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    report(display, shell, operation, false, "MIRROR", "Отменено.");
                    return Status.CANCEL_STATUS;
                } catch (Exception ex) {
                    String message = ex.getMessage() == null
                        ? ex.getClass().getSimpleName() : ex.getMessage();
                    BridgeActivator.getDefault().getLog().warn("Storage mirror failed: "
                        + ex.getClass().getSimpleName() + ": " + message);
                    report(display, shell, operation, false, "MIRROR",
                        "Зеркало не записано.\n" + message);
                    return Status.OK_STATUS;
                } finally {
                    try { lease.close(); } catch (Exception ignored) { }
                }
            }
        };
        job.setUser(operation == null);
        job.schedule();
    }

    private static Outcome build(IProject project, StorageProjectSettings.Snapshot settings,
            GitReceiveGuard.Baseline git, IProgressMonitor monitor) throws Exception {
        SelectiveDumpRunner.ExportResult export = null;
        Path conversionRoot = null;
        try {
            Path dir = projectDir(project);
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
            String mirror = StorageMirror.writeFullSource(dir, converted, git.head(), latest,
                StorageMirror.head(dir));
            // The branch has received exactly this revision (checked above).
            StorageMirror.setBase(dir, git.branch(), mirror);

            var differences = StorageMirror.diff(dir, mirror, git.head());
            var owners = StorageMirror.byOwner(differences);
            Path report = writeReport(project, latest, mirror, git, owners);
            BridgeActivator.getDefault().getLog().info("Storage mirror written: revision="
                + latest + "; commit=" + mirror + "; differingFiles=" + differences.size()
                + "; differingOwners=" + owners.size() + "; report=" + report);
            return new Outcome(latest, mirror, owners, differences.size(), report);
        } finally {
            if (export != null) {
                try { export.close(); } catch (Exception ignored) { }
            }
            deleteTree(conversionRoot);
        }
    }

    private static String summary(Outcome o) {
        var text = new StringBuilder("Зеркало записано: ревизия хранилища ")
            .append(o.revision()).append(", коммит ").append(o.mirror(), 0, 8)
            .append(".\nОбъектов, у которых проект (HEAD) отличается от хранилища: ")
            .append(o.owners().size()).append(" (файлов: ").append(o.files()).append(").\n");
        int shown = 0;
        for (var e : o.owners().entrySet()) {
            if (shown++ == 25) { text.append("…\n"); break; }
            text.append("  ").append(e.getKey()).append(" — файлов ")
                .append(e.getValue().size()).append('\n');
        }
        return text.append("Полный список: ").append(o.report()).toString();
    }

    private static void askZeroPoint(Shell shell, IProject project, GitReceiveGuard.Baseline git,
            Outcome outcome, String summary) {
        if (shell.isDisposed()) return;
        String text = summary + "\n\nНУЛЕВОЙ ОТСЧЁТ. Если у вас нет непомещённых правок "
            + "(проект совпадает с хранилищем), можно привести файлы src проекта к "
            + "зеркалу и закоммитить. Перечисленные отличия тогда исчезнут.\nЕсли "
            + "непомещённые правки ЕСТЬ, ответьте «Нет»: они будут потеряны.\n\n"
            + "Привести файлы проекта к зеркалу?";
        if (!MessageDialog.openQuestion(shell, TITLE, text)) return;
        Display display = shell.getDisplay();
        Job job = new Job("1С: Нулевой отсчёт зеркала — " + project.getName()) {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                try {
                    String head = align(project, git, outcome.mirror(), outcome.revision(),
                        monitor);
                    int left = StorageMirror.diff(projectDir(project), outcome.mirror(), head)
                        .size();
                    report(display, shell, null, true, "ZERO_POINT",
                        "Нулевой отсчёт выполнен: коммит " + head.substring(0, 8)
                        + ".\nОсталось отличий от зеркала: " + left + ".");
                } catch (Exception ex) {
                    String message = ex.getMessage() == null
                        ? ex.getClass().getSimpleName() : ex.getMessage();
                    report(display, shell, null, false, "ZERO_POINT",
                        "Нулевой отсчёт не выполнен.\n" + message);
                }
                return Status.OK_STATUS;
            }
        };
        job.setUser(true);
        job.schedule();
    }

    /**
     * Zero point: make the project's src/ byte-identical to the mirror and
     * commit only src/. Git must still be exactly at the checked HEAD.
     */
    private static String align(IProject project, GitReceiveGuard.Baseline git, String mirror,
            long revision, IProgressMonitor monitor) throws Exception {
        Path dir = projectDir(project);
        GitReceiveGuard.requireUnchanged(project, git);
        GitCli.run(dir, Map.of(), null, "restore", "--source=" + mirror,
            "--staged", "--worktree", "--", "src");
        project.refreshLocal(IResource.DEPTH_INFINITE, monitor);
        String message = "// Нулевой отсчёт зеркала хранилища: ревизия " + revision + "\n"
            + "// Файлы src проекта приведены к записи EDT зеркала " + StorageMirror.REF
            + " (" + mirror.substring(0, 8) + ")\n"
            + "// Причина: часть файлов была записана прежними версиями EDT; содержимое "
            + "объектов совпадает с хранилищем, отличается только запись файлов\n"
            + "// Выполнено командой «Зеркало хранилища» с подтверждением, что непомещённых "
            + "правок нет\n";
        Path file = Files.createTempFile("edt-storage-zero-", ".txt");
        try {
            Files.writeString(file, message, StandardCharsets.UTF_8);
            GitCli.run(dir, Map.of(), null, "-c", "i18n.commitEncoding=UTF-8",
                "commit", "--no-verify", "-F", file.toString(), "--", "src");
        } finally {
            Files.deleteIfExists(file);
        }
        String head = GitCli.text(dir, "rev-parse", "HEAD");
        BridgeActivator.getDefault().getLog().info("Storage mirror zero point: commit=" + head);
        return head;
    }

    private static void report(Display display, Shell shell,
            BridgeMcpOperations.Operation operation, boolean ok, String phase, String text) {
        if (operation != null) {
            if (ok) BridgeMcpOperations.completed(operation, phase, text);
            else BridgeMcpOperations.failed(operation, phase, text, false);
            return;
        }
        if (shell == null) return;
        display.asyncExec(() -> {
            if (shell.isDisposed()) return;
            if (ok) MessageDialog.openInformation(shell, TITLE, text);
            else MessageDialog.openWarning(shell, TITLE, text);
        });
    }

    private static Path projectDir(IProject project) {
        return Path.of(project.getLocation().toOSString());
    }

    private static void requireIntermediary(ChangeDetectionRequest probe,
            Map<String, ConfigDumpInfoIndex.Version> expected,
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
            GitReceiveGuard.Baseline git, Map<String, List<StorageMirror.Difference>> owners)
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
