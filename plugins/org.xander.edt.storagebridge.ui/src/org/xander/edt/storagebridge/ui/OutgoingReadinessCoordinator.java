package org.xander.edt.storagebridge.ui;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.xander.edt.storagebridge.platform.InfobaseLocation;
import org.xander.edt.storagebridge.platform.RepositoryHistoryRequest;
import org.xander.edt.storagebridge.platform.RepositoryLatestRevisionReader;

/**
 * Stage 1 of commit -> publish: actual latest classic repository revision
 * versus verified incoming revision for the selected Git branch.
 *
 * If remote is newer or incoming review is incomplete, offer the EXISTING
 * receive mechanism. No custom Git merge, XML export, Designer lock or
 * repository commit is performed here. A matching revision is never a
 * substitute for validating an outgoing delta before writing.
 */
public final class OutgoingReadinessCoordinator {
    private OutgoingReadinessCoordinator() {}

    public static void check(Shell shell, IProject project,
            StorageProjectSettings.Snapshot settings) {
        // The project flag concerns only the EDT interface; the manual
        // Configurator handoff always works with whole objects.
        checkInternal(shell, project, settings, null,
            settings.publishChangedParts() && !settings.manualOutgoing()
                ? PartsRequest.ALL : null);
    }

    /** "Changed parts only"; objects == null means every changed part. */
    record PartsRequest(java.util.List<String> objects) {
        static final PartsRequest ALL = new PartsRequest(null);
    }

    /** Explicit MCP command: does not read or change the project flag. */
    static void checkPartsFromMcp(Shell shell, IProject project,
            StorageProjectSettings.Snapshot settings, PartsRequest parts,
            BridgeMcpOperations.Operation operation) {
        checkInternal(shell, project, settings, operation, Objects.requireNonNull(parts));
    }

    static void checkFromMcp(Shell shell, IProject project,
            StorageProjectSettings.Snapshot settings,
            BridgeMcpOperations.Operation operation) {
        checkInternal(shell, project, settings, operation, null);
    }

    private static void checkInternal(Shell shell, IProject project,
            StorageProjectSettings.Snapshot settings,
            BridgeMcpOperations.Operation operation, PartsRequest parts) {
        Objects.requireNonNull(shell);
        if (operation != null) BridgeMcpOperations.stage(operation, "REVISION_PREFLIGHT");
        Objects.requireNonNull(project);
        Objects.requireNonNull(settings);
        Display display = shell.getDisplay();
        Job job = new Job("1С: Проверка перед помещением — " + project.getName()) {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                monitor.beginTask("Проверка коммита и версии хранилища", 3);
                try {
                    if (monitor.isCanceled()) return Status.CANCEL_STATUS;

                    // A commit is mandatory under the accepted workflow.
                    // This reads Git only and never switches branches.
                    var git = GitReceiveGuard.requireCleanBranch(project);
                    monitor.worked(1);

                    var kind = settings.infobaseType()
                        == StorageProjectSettings.InfobaseType.FILE
                            ? InfobaseLocation.Kind.FILE
                            : InfobaseLocation.Kind.SERVER;
                    var infobase = new InfobaseLocation(kind,
                        settings.infobaseAddress());
                    long latest = RepositoryLatestRevisionReader.latest(
                        RepositoryHistoryRequest.latest(
                            Path.of(settings.platformExecutable()).toAbsolutePath(),
                            infobase, Duration.ofMinutes(5)),
                        settings.infobaseUsername(), settings.infobasePassword(),
                        settings.address(), settings.username(),
                        settings.password(), monitor::isCanceled);
                    if (monitor.isCanceled()) return Status.CANCEL_STATUS;
                    monitor.worked(1);

                    // The native revision is observed, NOT accepted merely
                    // because the user pressed the outgoing command.
                    String intermediary = settings.infobaseType().name() + ":"
                        + settings.infobaseAddress().trim();
                    ReceiveRevisionStore.recordObserved(project,
                        settings.address(), intermediary, latest);
                    long reviewed = ReceiveRevisionStore.reviewed(project,
                        settings.address(), intermediary, git.branch());
                    int pending = ReceivePendingStore.get(project,
                        settings.address(), git.branch(), intermediary).size();

                    // Metadata candidates are determined only by the native
                    // EDT comparison performed in the next stage. Git is a
                    // stability guard, never an outgoing object-diff engine.
                    GitReceiveGuard.requireUnchanged(project, git);
                    monitor.worked(1);

                    // The dialog runs only after the background native report
                    // has finished. Do not start receive on the job thread.
                    display.asyncExec(() -> {
                        if (shell.isDisposed()) return;
                        if (latest != reviewed || pending != 0) {
                            String reason = reviewed < 1
                                ? "Нет подтверждения полного получения актуальной "
                                    + "версии хранилища."
                                : latest > reviewed
                                    ? "Хранилище обновилось: версия " + latest
                                        + ", обработанная версия " + reviewed + "."
                                    : "Нужно завершить обработку изменений "
                                        + "из хранилища.";
                            if (pending > 0) {
                                reason += "\nНеобработанных входящих объектов: "
                                    + pending + ".";
                            }
                            if (operation != null) {
                                BridgeMcpOperations.failed(operation, "REVISION_GUARD",
                                    reason + " HEAD=" + latest + ", REVIEWED=" + reviewed
                                    + ", PENDING=" + pending
                                    + ". Сначала обновите проект из хранилища.", false);
                                return;
                            }
                            boolean receive = MessageDialog.openQuestion(shell,
                                "Перед помещением требуется обновление",
                                reason + "\n\nЗапустить штатное получение "
                                + "из хранилища? После объединения и "
                                + "коммита повторите команду помещения.");
                            if (receive) {
                                ReceiveChangesCoordinator.receive(shell,
                                    project, settings);
                            }
                            return;
                        }
                        // The automatic command already expresses intent to
                        // compare and publish. Do not ask for permission to
                        // start its read-only preparation a second time.
                        // Keep the original review confirmation for manual
                        // Configurator handoff.
                        if (settings.manualOutgoing() && operation == null) {
                            boolean review = MessageDialog.openQuestion(shell,
                                "Сверка для ручного помещения",
                                "Актуальная версия хранилища: " + latest
                                + "\nВетка: " + git.branch()
                                + "\n\nОткрыть штатный редактор сравнения EDT "
                                + "перед ручным помещением через Конфигуратор?"
                                + "\n\nБудет выполнена полная XML-выгрузка "
                                + "базы-посредника. До отдельного подтверждения "
                                + "помещения рабочий проект и хранилище "
                                + "не изменяются.");
                            if (!review) return;
                        }
                        // Changed parts are defined only by the mirror. Without
                        // it this stops with an explanation and never falls
                        // back to whole objects.
                        if (parts != null) {
                            MirrorPublishCoordinator.start(shell, project, settings,
                                git, latest, operation, parts);
                            return;
                        }
                        // Mirror mode (off by default): scope = mirror..HEAD
                        // instead of the full dump and EDT comparison.
                        // Manual Configurator handoff keeps the old route.
                        if (settings.mirrorSync() && !settings.manualOutgoing()
                                && MirrorReceive.ready(project)) {
                            MirrorPublishCoordinator.start(shell, project, settings,
                                git, latest, operation, null);
                            return;
                        }
                        if (operation == null) {
                            OutgoingReadOnlyComparisonCoordinator.review(
                                shell, project, settings, git, latest);
                        } else {
                            OutgoingReadOnlyComparisonCoordinator.reviewFromMcp(
                                shell, project, settings, git, latest, operation);
                        }
                    });
                    return Status.OK_STATUS;
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return Status.CANCEL_STATUS;
                } catch (Exception ex) {
                    String message = ex instanceof GitReceiveGuard.UncommittedChangesException
                        ? ex.getMessage()
                        : ex instanceof java.io.IOException
                            ? "Не удалось выполнить проверку Git или хранилища. "
                                + "Проверьте ветку, состояние проекта и доступ "
                                + "к хранилищу. Подробности — в EDT Error Log."
                            : "Не удалось подтвердить актуальность "
                                + "версии хранилища. Помещение отменено.";
                    if (operation != null) {
                        BridgeMcpOperations.failed(operation, "REVISION_PREFLIGHT",
                            message, false);
                    } else {
                        display.asyncExec(() -> {
                            if (!shell.isDisposed()) {
                                MessageDialog.openWarning(shell,
                                    "Помещение не начато",
                                    message + "\nНичего не записано в 1С.");
                            }
                        });
                    }
                    return new Status(IStatus.WARNING, BridgeActivator.PLUGIN_ID,
                        "Outgoing native revision preflight failed ("
                        + ex.getClass().getSimpleName() + ")");
                } finally {
                    monitor.done();
                }
            }
        };
        if (operation != null) {
            job.addJobChangeListener(new org.eclipse.core.runtime.jobs.JobChangeAdapter() {
                @Override
                public void done(org.eclipse.core.runtime.jobs.IJobChangeEvent event) {
                    if (event.getResult() == null || !event.getResult().isOK()) {
                        BridgeMcpOperations.failed(operation, "REVISION_PREFLIGHT",
                            "Не удалось завершить проверку версии хранилища.", false);
                    }
                }
            });
        }
        job.setUser(true);
        job.schedule();
    }
}
