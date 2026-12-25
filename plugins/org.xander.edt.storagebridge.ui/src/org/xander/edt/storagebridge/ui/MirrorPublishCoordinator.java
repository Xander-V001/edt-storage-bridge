package org.xander.edt.storagebridge.ui;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.xander.edt.storagebridge.core.EdtPathObjectMapper;
import org.xander.edt.storagebridge.core.OutgoingDeltaScanner;
import org.xander.edt.storagebridge.core.OutgoingMetadataObjectPlan;
import org.xander.edt.storagebridge.core.OutgoingPartsScope;
import org.xander.edt.storagebridge.core.StorageMirror;

/**
 * Publish scope in the mode "Синхронизация через зеркало хранилища в Git":
 * the files in which HEAD differs from the mirror (= the repository at the
 * reviewed revision) mapped to top-level objects. Replaces ONLY the full
 * intermediary dump and EDT comparison; preview, Lock, Load and Commit are
 * the existing OutgoingMetadataExportCoordinator / WholeObjectWrite route.
 */
final class MirrorPublishCoordinator {

    private MirrorPublishCoordinator() {}

    /**
     * After a successful Commit in mirror mode: if nobody else committed in
     * between (new revision = published revision + 1) and the branch base is
     * the mirror, write the published objects from the published Git commit
     * as the next mirror commit and move the base. Then receiving this very
     * revision changes nothing and is never mistaken for a double change.
     * Otherwise the next receive brings it the usual way.
     * A publication of changed parts records exactly these parts.
     */
    static Recorded recordPublished(IProject project, GitReceiveGuard.Baseline git,
            OutgoingMetadataObjectPlan plan, long publishedFrom, long newRevision)
            throws IOException, InterruptedException {
        Path dir = Path.of(project.getLocation().toOSString());
        String mirror = StorageMirror.head(dir);
        String base = StorageMirror.base(dir, git.branch());
        if (mirror == null || !mirror.equals(base)
                || StorageMirror.revision(dir, mirror) != publishedFrom) {
            return new Recorded(false, "Зеркало не продвинуто (не совпадает с базой ветки): "
                + "следующее получение принесёт помещённую версию.");
        }
        if (newRevision != publishedFrom + 1) {
            return new Recorded(false, "Между версиями " + publishedFrom + " и " + newRevision
                + " в хранилище есть чужие изменения: зеркало обновит следующее получение.");
        }
        var owners = new LinkedHashSet<String>(plan.owners().keySet());
        if (plan.changesTopLevelMembership()) owners.add("Configuration/Configuration");
        String next = plan.parts() == null
            ? StorageMirror.writeFromCommit(dir, mirror, git.head(), owners, newRevision)
            : StorageMirror.writeParts(dir, mirror, git.head(),
                plan.parts().mirrorUpdate(), newRevision);
        StorageMirror.setBase(dir, git.branch(), next);
        BridgeActivator.getDefault().getLog().info("Mirror publish recorded: revision="
            + newRevision + "; mirror=" + next + "; owners=" + owners.size());
        return new Recorded(true,
            "Зеркало и база ветки продвинуты до версии " + newRevision + ".");
    }

    /** @param advanced the mirror now contains the published revision */
    record Recorded(boolean advanced, String text) {}

    /** Difference between a mirror commit and HEAD in 1C repository objects. */
    private static OutgoingPartsScope scope(Path dir, String mirror, String head)
            throws IOException, InterruptedException {
        return OutgoingPartsScope.analyze(changes(dir, mirror, head),
            new OutgoingPartsScope.Source() {
                @Override
                public byte[] before(String path) throws IOException, InterruptedException {
                    return StorageMirror.content(dir, mirror, path);
                }
                @Override
                public byte[] after(String path) throws IOException, InterruptedException {
                    return StorageMirror.content(dir, head, path);
                }
            });
    }

    /**
     * Changes still not published. After the mirror has advanced they are
     * read from the actual mirror..HEAD difference, otherwise taken from the
     * scope that was split before the publication.
     */
    static List<String> remaining(IProject project, GitReceiveGuard.Baseline git,
            OutgoingPartsScope.Selection parts, boolean advanced) {
        List<OutgoingPartsScope.Item> left = parts.remaining();
        if (advanced) {
            try {
                Path dir = Path.of(project.getLocation().toOSString());
                left = scope(dir, StorageMirror.head(dir), git.head()).items();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (IOException ex) {
                BridgeActivator.getDefault().getLog().warn(
                    "Unpublished parts were not re-read: " + ex.getMessage());
            }
        }
        return left.stream().map(OutgoingPartsScope.Item::description).toList();
    }

    private static List<OutgoingDeltaScanner.Change> changes(Path dir, String mirror,
            String head) throws IOException, InterruptedException {
        var changes = new ArrayList<OutgoingDeltaScanner.Change>();
        for (var d : StorageMirror.diff(dir, mirror, head)) {
            Path path = Path.of(d.path());
            String owner = EdtPathObjectMapper.topObject(path);
            if (owner == null) {
                throw new IOException("Файл не относится к объекту метаданных: "
                    + d.path());
            }
            OutgoingDeltaScanner.Kind kind = switch (d.status()) {
                case "A" -> OutgoingDeltaScanner.Kind.ADDED;
                case "D" -> OutgoingDeltaScanner.Kind.DELETED;
                case "M", "T" -> OutgoingDeltaScanner.Kind.MODIFIED;
                default -> throw new IOException(
                    "Неподдерживаемое изменение Git: " + d.status() + " " + d.path());
            };
            changes.add(new OutgoingDeltaScanner.Change(path, owner, kind));
        }
        return changes;
    }

    static void start(Shell shell, IProject project, StorageProjectSettings.Snapshot settings,
            GitReceiveGuard.Baseline git, long latest, BridgeMcpOperations.Operation operation,
            OutgoingReadinessCoordinator.PartsRequest parts) {
        if (operation != null) BridgeMcpOperations.stage(operation, "MIRROR_SCOPE");
        Display display = shell.getDisplay();
        Job job = new Job("1С: Состав помещения по зеркалу — " + project.getName()) {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                try {
                    GitReceiveGuard.requireUnchanged(project, git);
                    Path dir = Path.of(project.getLocation().toOSString());
                    String mirror = StorageMirror.head(dir);
                    String base = StorageMirror.base(dir, git.branch());
                    if (parts != null && (mirror == null || base == null)) {
                        throw new IOException("Точечное помещение определяет изменённые части "
                            + "по зеркалу хранилища, а для ветки " + git.branch()
                            + " оно не создано. Выполните «Зеркало хранилища: создать и "
                            + "сверить с проектом» (MCP: create_storage_mirror) и повторите.");
                    }
                    if (mirror == null || base == null) {
                        throw new IOException("Зеркало для ветки " + git.branch()
                            + " не создано. Выполните «Зеркало хранилища: создать и сверить "
                            + "с проектом» или снимите флажок режима зеркала.");
                    }
                    long mirrorRevision = StorageMirror.revision(dir, mirror);
                    if (!mirror.equals(base) || mirrorRevision != latest) {
                        throw new IOException("Проект ещё не получил актуальную версию "
                            + "хранилища через зеркало (зеркало: " + mirrorRevision
                            + ", хранилище: " + latest + "). Сначала получите изменения.");
                    }
                    var changes = changes(dir, mirror, git.head());
                    var owners = new LinkedHashSet<String>();
                    for (var change : changes) owners.add(change.edtOwner());
                    var plan = parts == null
                        ? OutgoingMetadataObjectPlan.fromDelta(
                            new OutgoingDeltaScanner.Delta(changes, owners))
                        : OutgoingMetadataObjectPlan.fromParts(
                            scope(dir, mirror, git.head()).select(parts.objects()));
                    BridgeActivator.getDefault().getLog().info("Mirror publish scope: mirror="
                        + mirror + "; head=" + git.head() + "; files=" + changes.size()
                        + "; owners=" + plan.owners().size());
                    display.asyncExec(() -> {
                        if (shell.isDisposed()) return;
                        if (plan.owners().isEmpty()) {
                            String text = "Проект не отличается от хранилища: помещать нечего.";
                            if (operation != null) {
                                BridgeMcpOperations.completed(operation, "NO_CHANGES", text);
                            } else {
                                MessageDialog.openInformation(shell, "Помещение", text);
                            }
                            return;
                        }
                        if (operation == null) {
                            OutgoingMetadataExportCoordinator.preview(shell, project, settings,
                                git, latest, plan);
                        } else {
                            OutgoingMetadataExportCoordinator.previewFromMcp(shell, project,
                                settings, git, latest, plan, operation);
                        }
                    });
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return Status.CANCEL_STATUS;
                } catch (Exception ex) {
                    String message = ex.getMessage() == null
                        ? ex.getClass().getSimpleName() : ex.getMessage();
                    BridgeActivator.getDefault().getLog().warn("Mirror publish scope failed: "
                        + message);
                    if (operation != null) {
                        BridgeMcpOperations.failed(operation, "MIRROR_SCOPE",
                            message + " Ничего не записано в 1С.", false);
                    } else {
                        display.asyncExec(() -> {
                            if (!shell.isDisposed()) MessageDialog.openWarning(shell,
                                "Помещение не начато", message + "\nНичего не записано в 1С.");
                        });
                    }
                }
                return Status.OK_STATUS;
            }
        };
        job.setUser(true);
        job.schedule();
    }
}
