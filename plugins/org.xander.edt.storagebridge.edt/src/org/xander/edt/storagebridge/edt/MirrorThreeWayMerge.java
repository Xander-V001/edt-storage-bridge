package org.xander.edt.storagebridge.edt;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;

import com._1c.g5.v8.dt.compare.core.CompareMergeProcessBatch;
import com._1c.g5.v8.dt.compare.core.CompareMergeProcessBatchStatus;
import com._1c.g5.v8.dt.compare.core.CompareMergeProcessDescriptor;
import com._1c.g5.v8.dt.compare.core.ComparisonProcessHandle;
import com._1c.g5.v8.dt.compare.core.ComparisonProcessSettings;
import com._1c.g5.v8.dt.compare.core.ComparisonProcessStatus;
import com._1c.g5.v8.dt.compare.core.ComparisonScope;
import com._1c.g5.v8.dt.compare.core.IComparisonManager;
import com._1c.g5.v8.dt.compare.core.IComparisonSession;
import com._1c.g5.v8.dt.compare.datasource.GitComparisonDataSourceDescriptor;
import com._1c.g5.v8.dt.compare.datasource.V8ProjectComparisonDataSourceDescriptor;
import com._1c.g5.v8.dt.compare.git.FileDiff;
import com._1c.g5.v8.dt.compare.git.GitCompareUtils;
import com._1c.g5.v8.dt.compare.matching.MatchingStrategy;
import com._1c.g5.v8.dt.compare.model.ComparisonFlags;
import com._1c.g5.v8.dt.core.filesystem.IQualifiedNameFilePathConverter;
import com._1c.g5.v8.dt.core.platform.IV8Project;
import com._1c.g5.v8.dt.core.platform.IV8ProjectManager;
import com._1c.g5.wiring.ServiceAccess;

/**
 * Three-way receive into the EDT project, built exactly like EDT's own Git
 * merge (com._1c.g5.v8.dt.compare.git.merge.AbstractMergePerformer):
 * <ul>
 * <li>MAIN = the EDT project, OTHER = mirror commit with the new repository
 * revision, COMMON ANCESTOR = mirror commit the branch received last;</li>
 * <li>scope = GitCompareUtils.findProjectDiffs(HEAD, OTHER) +
 * buildComparisonScope;</li>
 * <li>no merge rules are forced: EDT's three-way defaults take changes made
 * only in the repository and keep changes made only in the project;</li>
 * <li>root double changes or potential merge problems = conflict: nothing is
 * merged, the descriptor is returned for the comparison editor.</li>
 * </ul>
 */
public final class MirrorThreeWayMerge {

    private static final Duration TIMEOUT = Duration.ofMinutes(30);

    /** Result: nothing to merge, merged, or conflict (project untouched). */
    public record Result(int changedFiles, boolean merged, boolean conflict,
            int conflictNodes, CompareMergeProcessDescriptor descriptor) {}

    private MirrorThreeWayMerge() {}

    /** @return null when HEAD and the mirror commit have no project differences */
    public static CompareMergeProcessDescriptor descriptor(IProject project,
            String mirrorCommit, String baseCommit, IProgressMonitor monitor)
            throws IOException {
        Objects.requireNonNull(project);
        if (project.getLocation() == null) throw new IOException("Проект EDT недоступен");
        IV8Project v8 = ServiceAccess.get(IV8ProjectManager.class).getProject(project);
        if (v8 == null) throw new IOException("EDT project model is unavailable");
        Path projectDir = project.getLocation().toFile().toPath();
        Repository repository = new FileRepositoryBuilder()
            .findGitDir(projectDir.toFile()).setMustExist(true).build();
        try (RevWalk walk = new RevWalk(repository)) {
            Path workTree = repository.getWorkTree().toPath();
            String relative = GitCompareUtils.replaceBackslash(
                workTree.relativize(projectDir).toString());
            ObjectId headId = repository.resolve("HEAD");
            if (headId == null) throw new IOException("Git HEAD не найден");
            RevCommit head = walk.parseCommit(headId);
            RevCommit other = walk.parseCommit(ObjectId.fromString(mirrorCommit));
            walk.parseCommit(ObjectId.fromString(baseCommit));
            List<FileDiff> diffs = GitCompareUtils.findProjectDiffs(repository, head, other,
                false, relative, List.of(), monitor);
            if (diffs.isEmpty()) return null;
            ComparisonScope scope = GitCompareUtils.buildComparisonScope(relative, diffs,
                ServiceAccess.get(IQualifiedNameFilePathConverter.class), true);
            var main = new V8ProjectComparisonDataSourceDescriptor(v8);
            var otherSide = new GitComparisonDataSourceDescriptor(workTree, mirrorCommit,
                projectDir);
            var ancestor = new GitComparisonDataSourceDescriptor(workTree, baseCommit,
                projectDir);
            var handle = new ComparisonProcessHandle(main, otherSide, ancestor, scope);
            var settings = ComparisonProcessSettings.builder(MatchingStrategy.UUID_THEN_NAME)
                .parseBslModuleStructure(true)
                .mainSideObjectsDeletionAllowed(true)
                .build();
            return new CompareMergeProcessDescriptor(handle, settings);
        } finally {
            repository.close();
        }
    }

    public static Result run(CompareMergeProcessDescriptor descriptor, int changedFiles,
            IProgressMonitor monitor) throws IOException, InterruptedException {
        IComparisonManager manager = ServiceAccess.get(IComparisonManager.class);
        ComparisonProcessHandle handle = descriptor.getHandle();
        if (!handle.isThreeWay()) throw new IOException("Сравнение не трёхстороннее");
        var batch = new CompareMergeProcessBatch(descriptor);
        Object signal = new Object();
        String[] status = { "UNKNOWN" };
        boolean[] compared = { false }, finished = { false }, cancelled = { false };
        var listener = new IComparisonManager.ICompareMergeStatusListener() {
            @Override public void statusChanged(ComparisonProcessHandle changed,
                    ComparisonProcessStatus s) {
                if (!handle.equals(changed) || s == null) return;
                synchronized (signal) {
                    status[0] = s.name();
                    switch (s.name()) {
                        case "COMPARISON_PROCESS_FINISHED" -> compared[0] = true;
                        case "MERGE_PROCESS_FINISHED" -> finished[0] = true;
                        case "COMPARISON_MERGE_PROCESS_CANCELLED",
                             "MERGE_PROCESS_USING_EXTERNAL_TOOL_CANCELED",
                             "MERGE_PROCESS_DISCARDED" -> cancelled[0] = true;
                        default -> { }
                    }
                    signal.notifyAll();
                }
            }
            @Override public void statusChanged(CompareMergeProcessBatch b,
                    CompareMergeProcessBatchStatus s) { }
        };
        boolean scheduled = false, terminal = false;
        manager.addStatusListener(listener);
        try {
            manager.startComparison(batch);
            await(signal, compared, cancelled, status, monitor, "comparison");
            IComparisonSession session = manager.getComparisonSession(handle);
            if (session == null) throw new IOException("Сессия сравнения EDT не создана");
            var root = session.getRootNode();
            if (root == null) throw new IOException("Сравнение EDT без корня");
            ComparisonFlags flags = root.getComparisonFlags();
            boolean problems = (flags != null && flags.hasDoubleChanges())
                || session.hasPotentialMergeProblems(root.bmGetId());
            if (problems) {
                int nodes = session.getPotentialMergeProblemsSourceNodes().size();
                return new Result(changedFiles, false, true, nodes, descriptor);
            }
            if (monitor.isCanceled()) throw new InterruptedException();
            scheduled = true;
            IStatus started = manager.startMerge(batch, monitor);
            if (started == null || !started.isOK()) {
                scheduled = false;
                throw new IOException("EDT не запустила объединение: "
                    + (started == null ? "нет статуса" : started.getMessage()));
            }
            await(signal, finished, cancelled, status, monitor, "merge");
            terminal = true;
            return new Result(changedFiles, true, false, 0, null);
        } catch (IOException ex) {
            if (cancelled[0]) terminal = true;
            if (scheduled && !terminal) {
                throw new IncomingNativeAutomaticMerge.UncertainMergeException(
                    "Состояние объединения EDT неизвестно: " + status[0], ex);
            }
            throw ex;
        } finally {
            try { manager.removeStatusListener(listener); } catch (RuntimeException ignored) { }
            if (!scheduled || terminal) {
                try { manager.stop(handle); } catch (RuntimeException ignored) { }
            }
        }
    }

    private static void await(Object signal, boolean[] done, boolean[] cancelled,
            String[] status, IProgressMonitor monitor, String phase)
            throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        synchronized (signal) {
            while (!done[0]) {
                if (cancelled[0]) {
                    throw new IOException("EDT " + phase + " cancelled; status=" + status[0]);
                }
                if (monitor.isCanceled()) throw new InterruptedException();
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IOException("EDT " + phase + " timed out; status=" + status[0]);
                }
                TimeUnit.NANOSECONDS.timedWait(signal,
                    Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(250)));
            }
        }
    }
}
