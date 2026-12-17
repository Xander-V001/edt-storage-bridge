package org.xander.edt.storagebridge.edt;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.stream.Stream;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;

import com._1c.g5.v8.dt.core.platform.IV8Project;
import com._1c.g5.v8.dt.core.platform.IV8ProjectManager;
import com._1c.g5.v8.dt.import_.IImportService;
import com._1c.g5.v8.dt.import_.IImportServiceRegistry;
import com._1c.g5.wiring.ServiceAccess;

/**
 * Converts 1C platform XML into EDT project files in an external directory
 * (target/src/...), with the same native importer and the same DCS picture
 * normalization as the comparison preparation, but without building any
 * comparison. Used by the storage mirror. The active project is not changed.
 */
public final class EdtXmlConverter {

    private EdtXmlConverter() {}

    public static void convert(IProject project, Path platformXml, Path target,
            IProgressMonitor monitor) throws IOException {
        Objects.requireNonNull(project);
        Objects.requireNonNull(monitor);
        if (!project.isAccessible() || project.getLocation() == null) {
            throw new IOException("Проект EDT недоступен");
        }
        Path xml = platformXml.toRealPath();
        Path out = target.toRealPath();
        Path projectDir = project.getLocation().toFile().toPath().toRealPath();
        if (!Files.isDirectory(xml) || !Files.isDirectory(out)
                || out.startsWith(projectDir) || projectDir.startsWith(out)
                || out.startsWith(xml) || xml.startsWith(out)) {
            throw new IOException("Unsafe directory for EDT conversion");
        }
        try (Stream<Path> existing = Files.list(out)) {
            if (existing.findAny().isPresent()) {
                throw new IOException("EDT conversion target is not empty");
            }
        }
        IV8Project active = ServiceAccess.get(IV8ProjectManager.class).getProject(project);
        if (active == null) throw new IOException("EDT project model is unavailable");
        IImportService importer;
        try {
            importer = ServiceAccess.get(IImportServiceRegistry.class)
                .getImportService(active.getVersion());
        } catch (Exception ex) {
            throw new IOException("No EDT XML importer for this project's 1C version", ex);
        }
        EdtSelectiveReviewService.normalizeDcsPictures(xml);
        IStatus status = importer.work(project, xml, out, monitor);
        if (monitor.isCanceled()) {
            throw new java.io.InterruptedIOException("EDT XML import cancelled");
        }
        if (status == null || !status.isOK()) {
            throw EdtSelectiveReviewService.NativeEdtImportFailure.from(status, true);
        }
    }
}
