package org.xander.edt.storagebridge.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IProgressMonitor;
import org.xander.edt.storagebridge.core.GitCli;
import org.xander.edt.storagebridge.core.StorageMirror;
import org.xander.edt.storagebridge.edt.MirrorThreeWayMerge;

import com._1c.g5.v8.dt.compare.core.CompareMergeProcessDescriptor;

/**
 * Receive step of the mode "Синхронизация через зеркало хранилища в Git".
 * Replaces ONLY the two-way accept-all merge of the automatic receive; the
 * transport before it (intermediary update, selective dump, reference
 * context, DCS normalization, EDT conversion) and the checks after it are
 * the existing ones.
 *
 * 1. The converted EDT files of the received revision are written to the
 *    mirror as commit N (complete objects; full rewrite for a full receive).
 * 2. EDT three-way merge: project / mirror N / branch base (the mirror commit
 *    the branch received last) — {@link MirrorThreeWayMerge}.
 * 3. Conflict: nothing is merged, {@link Conflict} carries the comparison for
 *    the editor. Otherwise after the receive is recorded, {@link #finish}
 *    commits the received project files and moves the branch base to N.
 */
final class MirrorReceive {

    record Merge(String mirrorCommit, MirrorThreeWayMerge.Result result, String note) {}

    /** Both sides changed the same place; the project was not changed. */
    static final class Conflict extends IOException {
        private static final long serialVersionUID = 1L;
        final transient CompareMergeProcessDescriptor descriptor;
        final int nodes;
        Conflict(CompareMergeProcessDescriptor descriptor, int nodes) {
            super("Конфликт трёхстороннего получения: изменено одно и то же место "
                + "в проекте и в хранилище (узлов сравнения: " + nodes + ")");
            this.descriptor = descriptor;
            this.nodes = nodes;
        }
    }

    /** A mirror-mode problem whose text is shown to the user as is. */
    static final class Problem extends IOException {
        private static final long serialVersionUID = 1L;
        Problem(String message) { super(message); }
    }

    private MirrorReceive() {}

    /**
     * The mirror route is used only when the mirror and the base of the
     * current branch exist. Until then receive and publish keep the classic
     * route even with the mode switched on (otherwise the first receive that
     * the mirror creation needs would be impossible).
     */
    static boolean ready(IProject project) {
        try {
            Path dir = Path.of(project.getLocation().toOSString());
            return StorageMirror.head(dir) != null
                && StorageMirror.base(dir, GitReceiveGuard.currentBranch(project)) != null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception ex) {
            return false;
        }
    }

    static Merge merge(IProject project, String branch, Path converted, boolean full,
            long revision, long reviewedBefore, IProgressMonitor monitor)
            throws IOException, InterruptedException {
        Path dir = Path.of(project.getLocation().toOSString());
        String mirror = StorageMirror.head(dir);
        String base = StorageMirror.base(dir, branch);
        if (mirror == null || base == null) {
            throw new Problem("Режим синхронизации через зеркало: зеркало для ветки "
                + branch + " не создано. Выполните команду «Зеркало хранилища: создать "
                + "и сверить с проектом» или снимите флажок режима.");
        }
        if (revision < 1) {
            throw new Problem("Номер версии хранилища не подтверждён; "
                + "получение через зеркало невозможно.");
        }
        long mirrorRevision = StorageMirror.revision(dir, mirror);
        String next;
        if (mirrorRevision == revision) {
            next = mirror; // repeated receive of the same revision (e.g. after a conflict)
        } else if (mirrorRevision > revision) {
            throw new Problem("Зеркало (ревизия " + mirrorRevision
                + ") новее получаемой версии " + revision + ".");
        } else if (full) {
            next = StorageMirror.writeFullSource(dir, converted, mirror, revision, mirror);
        } else {
            // A mirror AHEAD of the processed revision is normal after our own
            // publication (recordPublished advances the mirror, the
            // intermediary still stands at the old revision). The native delta
            // since reviewedBefore covers the published objects as well, so
            // writing it on top of the mirror is correct. A mirror BEHIND means
            // a receive without the mirror route: its objects are unknown.
            if (mirrorRevision < reviewedBefore
                    || !StorageMirror.descendsFrom(dir, mirror, reviewedBefore)) {
                throw new Problem("Зеркало соответствует ревизии " + mirrorRevision
                    + ", а проект обработал ревизию " + reviewedBefore + "; зеркало не "
                    + "продолжает обработанную ревизию (вероятно, получение выполнялось "
                    + "без режима зеркала). Пересоздайте зеркало командой "
                    + "«Зеркало хранилища» и повторите получение.");
            }
            next = StorageMirror.writeObjects(dir, converted, mirror, revision);
        }
        String head = GitCli.text(dir, "rev-parse", "HEAD");
        int changed = StorageMirror.diff(dir, head, next).size();
        CompareMergeProcessDescriptor descriptor =
            MirrorThreeWayMerge.descriptor(project, next, base, monitor);
        MirrorThreeWayMerge.Result result;
        if (descriptor == null) {
            result = new MirrorThreeWayMerge.Result(0, false, false, 0, null);
        } else {
            result = MirrorThreeWayMerge.run(descriptor, changed, monitor);
            if (result.conflict()) throw new Conflict(result.descriptor(), result.conflictNodes());
        }
        // Files the project did not change must end up exactly as in the
        // repository, whatever EDT's model merge wrote for them.
        var alignment = StorageMirror.alignUntouched(dir, base, head, next);
        int fixed = alignment.restored().size() + alignment.deleted().size();
        if (fixed > 0) {
            BridgeActivator.getDefault().getLog().info("Mirror receive aligned untouched files "
                + "with the repository: restored=" + alignment.restored().size()
                + "; deleted=" + alignment.deleted().size()
                + "; first=" + (alignment.restored().isEmpty()
                    ? alignment.deleted().get(0) : alignment.restored().get(0)));
            try {
                project.refreshLocal(org.eclipse.core.resources.IResource.DEPTH_INFINITE,
                    monitor);
            } catch (org.eclipse.core.runtime.CoreException ex) {
                throw new IOException("Файлы взяты из хранилища, но EDT не обновила проект: "
                    + ex.getMessage(), ex);
            }
        }
        int local = alignment.localChanges().size();
        String note = (local == 0
            ? "Непомещённых правок в проекте не было."
            : "Непомещённые правки проекта сохранены (файлов: " + local + ").")
            + (fixed == 0 ? ""
                : " Файлов, приведённых точно к хранилищу после объединения EDT: " + fixed + ".");
        return new Merge(next, result, note);
    }

    /**
     * After the receive was recorded: commit the received project files (if
     * any) and move the branch base to the received mirror commit.
     */
    static String finish(IProject project, String branch, String mirrorCommit, long revision)
            throws IOException, InterruptedException {
        Path dir = Path.of(project.getLocation().toOSString());
        String note;
        byte[] status = GitCli.run(dir, Map.of(), null, "status", "--porcelain=v1", "-z",
            "--untracked-files=all", "--", ".");
        if (status.length == 0) {
            note = "Файлы проекта не изменились.";
        } else {
            GitCli.run(dir, Map.of(), null, "add", "-A", "--", ".");
            String message = "// Получено из хранилища: ревизия " + revision + "\n"
                + "// Трёхстороннее объединение EDT через зеркало хранилища ("
                + StorageMirror.REF + " " + mirrorCommit.substring(0, 8)
                + ")\n"
                + "// Коммит создан EDT StorageBridge автоматически после получения изменений\n";
            Path file = Files.createTempFile("edt-storage-receive-", ".txt");
            try {
                Files.writeString(file, message, StandardCharsets.UTF_8);
                GitCli.run(dir, Map.of(), null, "-c", "i18n.commitEncoding=UTF-8",
                    "commit", "--only", "--no-verify", "-F", file.toString(), "--", ".");
            } finally {
                Files.deleteIfExists(file);
            }
            note = "Создан коммит «Получено из хранилища: ревизия " + revision + "» "
                + GitCli.text(dir, "rev-parse", "--short", "HEAD") + ".";
        }
        StorageMirror.setBase(dir, branch, mirrorCommit);
        BridgeActivator.getDefault().getLog().info("Mirror receive finished: revision="
            + revision + "; mirror=" + mirrorCommit + "; branch=" + branch);
        return note;
    }
}
