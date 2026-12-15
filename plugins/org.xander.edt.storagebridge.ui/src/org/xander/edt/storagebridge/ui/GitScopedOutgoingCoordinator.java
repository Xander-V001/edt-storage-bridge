package org.xander.edt.storagebridge.ui;

import java.util.List;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.viewers.LabelProvider;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.dialogs.ElementListSelectionDialog;

/**
 * Outgoing route of the optional mode "Определять состав помещения по
 * Git-коммитам". Replaces ONLY the scope detection (full intermediary export
 * and EDT model comparison); preview, Lock, Load and Commit are the existing
 * OutgoingMetadataExportCoordinator / OutgoingWholeObjectWriteCoordinator.
 */
final class GitScopedOutgoingCoordinator {

    private GitScopedOutgoingCoordinator() {}

    static void start(Shell shell, IProject project,
            StorageProjectSettings.Snapshot settings,
            GitReceiveGuard.Baseline git, long latest,
            BridgeMcpOperations.Operation operation) {
        String intermediary = settings.infobaseType().name() + ":"
            + settings.infobaseAddress().trim();
        var baseline = OutgoingPublishedGitStore.read(project, settings.address(),
            intermediary, git.branch());
        if (baseline != null) {
            run(shell, project, settings, git, latest, baseline.head(), operation);
            return;
        }
        if (operation != null) {
            BridgeMcpOperations.failed(operation, "GIT_SCOPE_BASELINE",
                "Режим «Определять состав помещения по Git-коммитам»: ещё нет "
                + "отметки последнего помещения. Выполните первое помещение из "
                + "меню EDT и выберите коммит, с которого считать изменения.", false);
            return;
        }
        chooseBaseline(shell, project, settings, git, latest);
    }

    private static void chooseBaseline(Shell shell, IProject project,
            StorageProjectSettings.Snapshot settings,
            GitReceiveGuard.Baseline git, long latest) {
        final List<String[]> commits;
        try {
            commits = GitScopedOutgoing.recentCommits(project, 50);
        } catch (Exception ex) {
            MessageDialog.openWarning(shell, "Помещение не начато",
                "Не удалось прочитать историю Git: " + ex.getMessage());
            return;
        }
        if (commits.size() < 2) {
            MessageDialog.openWarning(shell, "Помещение не начато",
                "В истории Git недостаточно коммитов для выбора базы.");
            return;
        }
        var dialog = new ElementListSelectionDialog(shell, new LabelProvider() {
            @Override
            public String getText(Object element) {
                String[] c = (String[]) element;
                return c[1] + "   " + c[0].substring(0, 8) + "   " + c[2];
            }
        });
        dialog.setTitle("Первое помещение по Git-коммитам");
        dialog.setMessage("Выберите ПОСЛЕДНИЙ коммит, изменения которого уже есть "
            + "в хранилище.\nБудут помещены объекты из ваших коммитов ПОСЛЕ него "
            + "(коммиты получения из хранилища исключаются).");
        dialog.setElements(commits.toArray());
        dialog.setMultipleSelection(false);
        dialog.setMatchEmptyString(true);
        if (dialog.open() != ElementListSelectionDialog.OK
                || dialog.getFirstResult() == null) {
            return;
        }
        String base = ((String[]) dialog.getFirstResult())[0];
        if (base.equalsIgnoreCase(git.head())) {
            MessageDialog.openInformation(shell, "Помещение по Git-коммитам",
                "Выбран текущий HEAD: помещать нечего.");
            return;
        }
        run(shell, project, settings, git, latest, base, null);
    }

    private static void run(Shell shell, IProject project,
            StorageProjectSettings.Snapshot settings,
            GitReceiveGuard.Baseline git, long latest, String base,
            BridgeMcpOperations.Operation operation) {
        if (operation != null) BridgeMcpOperations.stage(operation, "GIT_SCOPE");
        Display display = shell.getDisplay();
        Job job = new Job("1С: Состав помещения по Git-коммитам — " + project.getName()) {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                try {
                    GitReceiveGuard.requireUnchanged(project, git);
                    var scope = GitScopedOutgoing.compute(project, base, git.head());
                    BridgeActivator.getDefault().getLog().info(
                        "Git-scoped outgoing scope: base=" + base
                        + "; head=" + git.head()
                        + "; ownCommits=" + scope.ownCommits().size()
                        + "; owners=" + scope.plan().owners().size()
                        + "; addedOrRemoved=" + scope.plan().changesTopLevelMembership()
                        + "; ignoredNonSource=" + scope.ignoredNonSourceFiles());
                    display.asyncExec(() -> {
                        if (shell.isDisposed()) return;
                        if (scope.plan().owners().isEmpty()) {
                            String text = "В ваших коммитах после последнего помещения "
                                + "нет изменённых объектов метаданных."
                                + " Ваших коммитов: " + scope.ownCommits().size() + ".";
                            if (operation != null) {
                                BridgeMcpOperations.completed(operation, "NO_CHANGES", text);
                            } else {
                                MessageDialog.openInformation(shell,
                                    "Помещение по Git-коммитам", text);
                            }
                            return;
                        }
                        if (operation == null) {
                            OutgoingMetadataExportCoordinator.preview(shell, project,
                                settings, git, latest, scope.plan());
                        } else {
                            OutgoingMetadataExportCoordinator.previewFromMcp(shell,
                                project, settings, git, latest, scope.plan(), operation);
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
                        "Git-scoped outgoing scope failed: " + message);
                    if (operation != null) {
                        BridgeMcpOperations.failed(operation, "GIT_SCOPE",
                            message + " Ничего не записано в 1С.", false);
                    } else {
                        display.asyncExec(() -> {
                            if (!shell.isDisposed()) MessageDialog.openWarning(shell,
                                "Помещение не начато",
                                message + "\nНичего не записано в 1С.");
                        });
                    }
                    return Status.OK_STATUS;
                }
            }
        };
        job.setUser(true);
        job.schedule();
    }
}
