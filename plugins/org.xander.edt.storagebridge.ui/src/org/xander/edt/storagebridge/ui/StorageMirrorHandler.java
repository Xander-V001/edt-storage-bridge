package org.xander.edt.storagebridge.ui;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.core.resources.IProject;
import org.eclipse.equinox.security.storage.StorageException;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.viewers.ISelection;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.handlers.HandlerUtil;

/** Menu command "Зеркало хранилища: создать и сверить с проектом". */
public final class StorageMirrorHandler extends AbstractHandler {
    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        ISelection selection = HandlerUtil.getActiveMenuSelection(event);
        if (selection == null) selection = HandlerUtil.getCurrentSelection(event);
        IProject project = InspectProjectHandler.findProject(selection);
        Shell shell = HandlerUtil.getActiveShell(event);
        if (project == null || !project.isAccessible()) {
            MessageDialog.openInformation(shell, "Зеркало хранилища",
                "Выберите открытый проект EDT в навигаторе.");
            return null;
        }
        try {
            var settings = StorageProjectSettings.load(project);
            if (settings.address().isBlank() || settings.infobaseAddress().isBlank()
                    || settings.platformExecutable().isBlank()) {
                MessageDialog.openInformation(shell, "Зеркало хранилища",
                    "Сначала настройте подключение в окне «Работа с хранилищем».");
                return null;
            }
            StorageMirrorCoordinator.start(shell, project, settings);
        } catch (StorageException | RuntimeException ex) {
            MessageDialog.openError(shell, "Зеркало хранилища",
                "Не удалось прочитать настройки проекта.");
        }
        return null;
    }
}
