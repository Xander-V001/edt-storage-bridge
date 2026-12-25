package org.xander.edt.storagebridge.ui;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;

import org.eclipse.core.resources.IProject;
import org.eclipse.equinox.security.storage.StorageException;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.jface.dialogs.TitleAreaDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Group;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.TabFolder;
import org.eclipse.swt.widgets.TabItem;
import org.eclipse.swt.widgets.Text;
import org.osgi.service.prefs.BackingStoreException;
import org.xander.edt.storagebridge.ui.StorageProjectSettings.InfobaseType;

/**
 * Per-project settings and persisted revision status.
 * A separate explicitly clicked read-only status query is available here.
 * Neither opening the dialog nor saving settings starts the 1C platform.
 */
public final class StorageSettingsDialog extends TitleAreaDialog {

    private final IProject project;
    private Text address;
    private Text username;
    private Text password;
    private Combo infobaseType;
    private Text infobaseAddress;
    private Text infobaseUsername;
    private Text infobasePassword;
    private Text platformExecutable;
    private Button manualOutgoing;
    private Button mirrorSync;
    private Button publishChangedParts;
    private Text outgoingCommentSuffix;
    private StorageProjectSettings.Snapshot saved;
    private Label observedRevisionLabel;
    private Label appliedRevisionLabel;
    private Button refreshVersionsButton;
    private Button clearLocalMarksButton;
    private Label localMarksCountLabel;
    private String activeBranch;
    private BridgeMcpPanel mcpPanel;

    public StorageSettingsDialog(Shell shell, IProject project) {
        super(shell);
        this.project = project;
        setHelpAvailable(false);
    }

    @Override
    protected void configureShell(Shell shell) {
        super.configureShell(shell);
        shell.setText("Работа с хранилищем — " + project.getName());
    }

    @Override
    protected Control createDialogArea(Composite parent) {
        Composite root = (Composite) super.createDialogArea(parent);
        setTitle("Работа с хранилищем");
        setMessage("Проект «" + project.getName() + "». EDT Storage Bridge "
            + pluginVersion() + ". Пароль хранится в Secure Storage EDT.");
        try {
            saved = StorageProjectSettings.load(project);
        } catch (StorageException | RuntimeException ex) {
            setErrorMessage("Не удалось прочитать защищённые настройки. Проверьте Secure Storage EDT.");
            saved = null;
        }

        Composite content = new Composite(root, SWT.NONE);
        content.setLayout(new GridLayout(1, false));
        content.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        TabFolder tabs = new TabFolder(content, SWT.NONE);
        tabs.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));

        TabItem mainTab = new TabItem(tabs, SWT.NONE);
        mainTab.setText("Основная");
        Composite mainContent = new Composite(tabs, SWT.NONE);
        mainContent.setLayout(new GridLayout(2, false));
        mainTab.setControl(mainContent);

        TabItem connectionTab = new TabItem(tabs, SWT.NONE);
        connectionTab.setText("Подключение к хранилищу");
        Composite connectionContent = new Composite(tabs, SWT.NONE);
        connectionContent.setLayout(new GridLayout(2, false));
        connectionTab.setControl(connectionContent);
        tabs.setSelection(mainTab);

        Group connection = new Group(connectionContent, SWT.NONE);
        connection.setText("Подключение");
        connection.setLayout(new GridLayout(2, false));
        GridData connectionData = new GridData(SWT.FILL, SWT.TOP, true, false);
        connectionData.horizontalSpan = 2;
        connection.setLayoutData(connectionData);

        address = addText(connection, "Адрес хранилища:", SWT.BORDER,
            saved == null ? "" : saved.address());
        Composite repositoryCredentials = compactRow(connection, 4);
        GridData repositoryRowData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        repositoryRowData.horizontalSpan = 2;
        repositoryCredentials.setLayoutData(repositoryRowData);
        username = addText(repositoryCredentials, "Пользователь:", SWT.BORDER,
            saved == null ? "" : saved.username());
        password = addText(repositoryCredentials, "Пароль:", SWT.BORDER | SWT.PASSWORD,
            saved == null ? "" : saved.password());
        compactWidth(username, 240);
        compactWidth(password, 240);

        Group platform = new Group(connectionContent, SWT.NONE);
        platform.setText("База 1С, подключённая к хранилищу");
        platform.setLayout(new GridLayout(1, false));
        GridData platformData = new GridData(SWT.FILL, SWT.TOP, true, false);
        platformData.horizontalSpan = 2;
        platform.setLayoutData(platformData);

        Composite infobaseLocationRow = compactRow(platform, 5);
        infobaseLocationRow.setLayoutData(
            new GridData(SWT.FILL, SWT.CENTER, true, false));
        new Label(infobaseLocationRow, SWT.NONE).setText("Тип информационной базы:");
        infobaseType = new Combo(infobaseLocationRow, SWT.DROP_DOWN | SWT.READ_ONLY);
        infobaseType.setItems(new String[] { "Файловая (/F)", "Серверная (/S)" });
        infobaseType.select(saved != null && saved.infobaseType() == InfobaseType.SERVER ? 1 : 0);
        GridData typeData = new GridData(SWT.LEFT, SWT.CENTER, false, false);
        typeData.widthHint = 165;
        infobaseType.setLayoutData(typeData);

        new Label(infobaseLocationRow, SWT.NONE).setText("Адрес базы-посредника:");
        infobaseAddress = new Text(infobaseLocationRow, SWT.BORDER);
        infobaseAddress.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        infobaseAddress.setText(saved == null ? "" : saved.infobaseAddress());
        Button browseBase = new Button(infobaseLocationRow, SWT.PUSH);
        browseBase.setText("Обзор...");
        browseBase.setEnabled(infobaseType.getSelectionIndex() == 0);
        browseBase.addListener(SWT.Selection, event -> {
            DirectoryDialog chooser = new DirectoryDialog(getShell());
            chooser.setText("Выберите каталог файловой информационной базы");
            String selection = chooser.open();
            if (selection != null) {
                infobaseAddress.setText(selection);
            }
        });
        infobaseType.addListener(SWT.Selection, event ->
            browseBase.setEnabled(infobaseType.getSelectionIndex() == 0));

        Composite infobaseCredentials = compactRow(platform, 4);
        infobaseCredentials.setLayoutData(
            new GridData(SWT.FILL, SWT.CENTER, true, false));
        infobaseUsername = addText(infobaseCredentials,
            "Пользователь информационной базы (/N):",
            SWT.BORDER, saved == null ? "" : saved.infobaseUsername());
        infobasePassword = addText(infobaseCredentials,
            "Пароль информационной базы (/P):", SWT.BORDER | SWT.PASSWORD,
            saved == null ? "" : saved.infobasePassword());
        compactWidth(infobaseUsername, 205);
        compactWidth(infobasePassword, 205);

        Composite executableRow = compactRow(platform, 3);
        executableRow.setLayoutData(
            new GridData(SWT.FILL, SWT.CENTER, true, false));
        new Label(executableRow, SWT.NONE).setText("Платформа 1С (1cv8.exe):");
        platformExecutable = new Text(executableRow, SWT.BORDER);
        platformExecutable.setLayoutData(
            new GridData(SWT.FILL, SWT.CENTER, true, false));
        platformExecutable.setText(saved == null ? "" : saved.platformExecutable());
        Button browseExecutable = new Button(executableRow, SWT.PUSH);
        browseExecutable.setText("Обзор...");
        browseExecutable.addListener(SWT.Selection, event -> {
            FileDialog chooser = new FileDialog(getShell(), SWT.OPEN);
            chooser.setText("Выберите исполняемый файл Конфигуратора 1С");
            chooser.setFilterExtensions(new String[] { "1cv8.exe", "*.exe", "*.*" });
            String selection = chooser.open();
            if (selection != null) {
                platformExecutable.setText(selection);
            }
        });

        Label hint = new Label(platform, SWT.WRAP);
        hint.setText("Учетная запись ИБ не равна пользователю хранилища. "
            + "Поля ИБ оставьте пустыми только если 1С допускает вход без пароля. "
            + "Для файловой базы — каталог с 1Cv8.1CD; для серверной — "
            + "адрес вида server/ibName. Выбирайте ту версию платформы, "
            + "которая уже работает с вашим хранилищем. "
            + "Эта база нужна для работы с хранилищем. "
            + "Другие базы, подключённые к проекту EDT, не используются. "
            + "Сохранение полей не запускает Конфигуратор.");
        GridData hintData = new GridData(SWT.FILL, SWT.TOP, true, false);
        hintData.widthHint = 470;
        hint.setLayoutData(hintData);

        Label security = new Label(platform, SWT.WRAP);
        security.setText("Безопасность: пароли сохраняются в защищённом "
            + "хранилище EDT. При запуске Конфигуратора 1С они передаются "
            + "через параметры процесса и могут быть видны администраторам "
            + "компьютера. Учитывайте это при настройке доступа.");
        GridData securityData = new GridData(SWT.FILL, SWT.TOP, true, false);
        securityData.widthHint = 470;
        security.setLayoutData(securityData);

        Group outgoing = new Group(connectionContent, SWT.NONE);
        outgoing.setText("Помещение в хранилище");
        outgoing.setLayout(new GridLayout(1, false));
        GridData outgoingData = new GridData(SWT.FILL, SWT.TOP, true, false);
        outgoingData.horizontalSpan = 2;
        outgoing.setLayoutData(outgoingData);
        manualOutgoing = new Button(outgoing, SWT.CHECK);
        manualOutgoing.setText("Ручное помещение через Конфигуратор 1С");
        manualOutgoing.setSelection(saved != null && saved.manualOutgoing());
        manualOutgoing.setToolTipText(
            "После подготовки XML сформировать кандидат .cf через "
            + "изолированную временную базу, затем открыть Конфигуратор "
            + "для ручного сравнения. Плагин не выполнит Lock, Load, Commit "
            + "в базе-посреднике.");
        Label outgoingHint = new Label(outgoing, SWT.WRAP);
        outgoingHint.setText("Если флажок снят, доступен прежний экспериментальный "
            + "автоматический путь. При установленном флажке запись выполняешь "
            + "сам в Конфигураторе; плагин только готовит файл сравнения.");
        GridData outgoingHintData = new GridData(SWT.FILL, SWT.TOP, true, false);
        outgoingHintData.widthHint = 470;
        outgoingHint.setLayoutData(outgoingHintData);

        mirrorSync = new Button(outgoing, SWT.CHECK);
        mirrorSync.setText("Синхронизация через зеркало хранилища в Git");
        mirrorSync.setSelection(saved != null && saved.mirrorSync());
        mirrorSync.setToolTipText(
            "Получение — трёхстороннее: изменения хранилища вливаются в проект, "
            + "ваши непомещённые правки сохраняются, при правке одного места с двух "
            + "сторон показывается конфликт. Плагин сам коммитит полученное. "
            + "Помещение — объекты, которыми проект отличается от зеркала. "
            + "Перед включением создайте зеркало командой «Зеркало хранилища».");
        Label mirrorHint = new Label(outgoing, SWT.WRAP);
        mirrorHint.setText("Если флажок снят, получение и помещение работают как раньше; "
            + "зеркало не используется. Ручное помещение через Конфигуратор "
            + "всегда работает по-старому.");
        GridData mirrorHintData = new GridData(SWT.FILL, SWT.TOP, true, false);
        mirrorHintData.widthHint = 470;
        mirrorHint.setLayoutData(mirrorHintData);

        publishChangedParts = new Button(outgoing, SWT.CHECK);
        publishChangedParts.setText("Помещать только изменённые части объектов");
        publishChangedParts.setSelection(saved != null && saved.publishChangedParts());
        publishChangedParts.setToolTipText(
            "Захватываются и помещаются только части, которыми проект отличается "
            + "от зеркала хранилища: сам объект (свойства, модули, команды), "
            + "отдельная форма, отдельный макет. Нужны зеркало и полученная через "
            + "него актуальная версия хранилища. Объект, у которого изменён состав "
            + "форм или макетов, а также новый или удалённый помещается целиком. "
            + "В итоге перечисляется помещённое и непомещённое.");
        Label partsHint = new Label(outgoing, SWT.WRAP);
        partsHint.setText("Действует на помещение из меню и окон EDT. Если флажок снят, "
            + "объекты помещаются целиком, со всеми формами и макетами. На команды MCP "
            + "и ручное помещение через Конфигуратор не влияет.");
        GridData partsHintData = new GridData(SWT.FILL, SWT.TOP, true, false);
        partsHintData.widthHint = 470;
        partsHint.setLayoutData(partsHintData);

        new Label(outgoing, SWT.NONE).setText(
            "Дополнительный комментарий при помещении в хранилище:");
        outgoingCommentSuffix = new Text(outgoing, SWT.BORDER | SWT.SINGLE);
        GridData suffixLayout = new GridData(SWT.FILL, SWT.CENTER, true, false);
        suffixLayout.widthHint = 360;
        outgoingCommentSuffix.setLayoutData(suffixLayout);
        outgoingCommentSuffix.setText(saved == null
            ? "" : saved.outgoingCommentSuffix());
        outgoingCommentSuffix.setMessage("Необязательная пометка");
        outgoingCommentSuffix.setToolTipText(
            "Необязательная пометка в конце первой строки описания "
            + "последнего Git-коммита при автоматическом помещении. "
            + "Пометка добавляется в конец первой строки. "
            + "Последующие строки описания Git сохраняются.");

        Button publishChanges = new Button(outgoing, SWT.PUSH);
        publishChanges.setText("Поместить изменения в хранилище");
        publishChanges.setLayoutData(new GridData(
            SWT.LEFT, SWT.CENTER, false, false));
        publishChanges.setEnabled(saved != null);
        publishChanges.setToolTipText(
            "Сохранить настройки, проверить коммит Git и актуальность "
            + "версии хранилища, затем выполнить существующий механизм "
            + "автоматического помещения (или ручной режим, если он выбран).");
        publishChanges.addListener(SWT.Selection, event -> publishFromDialog());

        Group revisions = new Group(mainContent, SWT.NONE);
        revisions.setText("Состояние синхронизации");
        revisions.setLayout(new GridLayout(2, false));
        GridData revisionsData = new GridData(SWT.FILL, SWT.TOP, true, false);
        revisionsData.horizontalSpan = 2;
        revisions.setLayoutData(revisionsData);
        activeBranch = null;
        try {
            activeBranch = GitReceiveGuard.currentBranch(project);
        } catch (IOException ex) {
            // A missing Git branch cannot be assigned a verified checkpoint.
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        long observedRevision = ReceiveRevisionStore.UNKNOWN;
        long appliedRevision = ReceiveRevisionStore.UNKNOWN;
        if (saved != null && !saved.address().isBlank()
                && !saved.infobaseAddress().isBlank()) {
            String intermediary = saved.infobaseType().name() + ":"
                + saved.infobaseAddress().trim();
            observedRevision = ReceiveRevisionStore.observed(
                project, saved.address(), intermediary);
            if (activeBranch != null) {
                appliedRevision = ReceiveRevisionStore.reviewed(
                    project, saved.address(), intermediary, activeBranch);
            }
        }
        observedRevisionLabel = addReadOnly(revisions,
            "Последняя обнаруженная версия хранилища:",
            formatVersion(observedRevision));
        appliedRevisionLabel = addReadOnly(revisions,
            "Обработанная версия хранилища в EDT"
                + (activeBranch == null ? "" : " (" + activeBranch + ")") + ":",
            formatAppliedVersion(appliedRevision, observedRevision));
        refreshVersionsButton = new Button(revisions, SWT.PUSH);
        refreshVersionsButton.setText("Проверить версию хранилища");
        refreshVersionsButton.setLayoutData(new GridData(
            SWT.LEFT, SWT.CENTER, false, false, 2, 1));
        refreshVersionsButton.setEnabled(saved != null);
        refreshVersionsButton.setToolTipText(
            "Только чтение последней версии через штатный отчёт 1С. "
            + "XML не выгружается, рабочий проект EDT не изменяется.");
        refreshVersionsButton.addListener(SWT.Selection, event -> refreshVersions());
        Button resetReceive = new Button(revisions, SWT.PUSH);
        resetReceive.setText("Очистить историю получения…");
        resetReceive.setLayoutData(new GridData(
            SWT.LEFT, SWT.CENTER, false, false, 2, 1));
        resetReceive.setEnabled(saved != null && activeBranch != null);
        resetReceive.setToolTipText(
            "Архивировать и очистить только состояние получения этого проекта, "
            + "хранилища и текущей ветки. Настройки подключения, Git и база 1С "
            + "не затрагиваются.");
        resetReceive.addListener(SWT.Selection, event -> resetReceiveHistory());

        localMarksCountLabel = addReadOnly(revisions,
            "Отметок о сохранённых локальных изменениях:", "—");
        clearLocalMarksButton = new Button(revisions, SWT.PUSH);
        clearLocalMarksButton.setText(
            "Сбросить отметки о сохранённых локальных изменениях…");
        clearLocalMarksButton.setLayoutData(new GridData(
            SWT.LEFT, SWT.CENTER, false, false, 2, 1));
        clearLocalMarksButton.setToolTipText(
            "Удалить только отметки о ранее оставленных локально изменениях. "
            + "Сам код проекта EDT, Git, ожидающие изменения, версии и "
            + "сведения о подключении не затрагиваются.");
        clearLocalMarksButton.addListener(
            SWT.Selection, event -> clearLocalMarks());
        refreshLocalMarksCount();

        Label note = new Label(mainContent, SWT.WRAP);
        note.setText("Получение обновит только существующую базу хранилища "
            + "после подтверждения. Автоматический режим применит изменения "
            + "без окна сравнения, ручной позволит выбрать объекты для "
            + "объединения с EDT. Непринятые в ручном режиме объекты "
            + "останутся в журнале до подтверждения завершения разбора. "
            + "Другие базы EDT не используются.");
        GridData noteData = new GridData(SWT.FILL, SWT.TOP, true, false);
        noteData.horizontalSpan = 2;
        noteData.widthHint = 470;
        note.setLayoutData(noteData);

        Group mirrorGroup = new Group(mainContent, SWT.NONE);
        mirrorGroup.setText("Зеркало хранилища");
        mirrorGroup.setLayout(new GridLayout(2, false));
        GridData mirrorGroupData = new GridData(SWT.FILL, SWT.TOP, true, false);
        mirrorGroupData.horizontalSpan = 2;
        mirrorGroup.setLayoutData(mirrorGroupData);
        Label mirrorState = new Label(mirrorGroup, SWT.WRAP);
        GridData mirrorStateData = new GridData(SWT.FILL, SWT.CENTER, true, false);
        mirrorStateData.widthHint = 300;
        mirrorState.setLayoutData(mirrorStateData);
        mirrorState.setText(mirrorStateText());
        Button resetToMirror = new Button(mirrorGroup, SWT.PUSH);
        resetToMirror.setText("Вернуть проект к хранилищу…");
        resetToMirror.setToolTipText("Отменить ВСЕ изменения проекта относительно "
            + "хранилища (закоммиченные, незакоммиченные и новые файлы): src проекта "
            + "приводится к зеркалу хранилища и коммитится. Перед выполнением "
            + "показывается список теряемых объектов. Хранилище не меняется.");
        resetToMirror.setEnabled(saved != null);
        resetToMirror.addListener(SWT.Selection, event -> {
            if (saved != null) ProjectResetToMirror.start(getShell(), project, saved);
        });

        Group plugin = new Group(mainContent, SWT.NONE);
        plugin.setText("Плагин");
        plugin.setLayout(new GridLayout(2, false));
        GridData pluginData = new GridData(SWT.FILL, SWT.TOP, true, false);
        pluginData.horizontalSpan = 2;
        plugin.setLayoutData(pluginData);
        new Label(plugin, SWT.NONE).setText("EDT Storage Bridge " + pluginVersion());
        Button checkUpdates = new Button(plugin, SWT.PUSH);
        checkUpdates.setText("Проверить обновления");
        checkUpdates.setToolTipText("Штатная проверка обновлений EDT (p2): найдёт "
            + "новую версию плагина на сайте обновлений и предложит установить. "
            + "После установки EDT нужно перезапустить.");
        checkUpdates.setLayoutData(new GridData(SWT.RIGHT, SWT.CENTER, true, false));
        checkUpdates.addListener(SWT.Selection, event -> checkForUpdates());

        TabItem mcpTab = new TabItem(tabs, SWT.NONE);
        mcpTab.setText("MCP");
        mcpPanel = new BridgeMcpPanel(tabs);
        mcpTab.setControl(mcpPanel);
        return root;
    }

    /**
     * Small single-line group of paired SWT fields; no dialog-sized
     * labels or redundant spacer columns.
     */
    private static Composite compactRow(Composite parent, int columns) {
        Composite row = new Composite(parent, SWT.NONE);
        GridLayout layout = new GridLayout(columns, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        row.setLayout(layout);
        return row;
    }

    /** Keep short login/password fields compact even in a wide SWT dialog. */
    private static void compactWidth(Text input, int width) {
        GridData data = new GridData(SWT.LEFT, SWT.CENTER, false, false);
        data.widthHint = width;
        input.setLayoutData(data);
    }

    private static Text addText(Composite parent, String caption, int style, String initial) {
        new Label(parent, SWT.NONE).setText(caption);
        Text input = new Text(parent, style);
        input.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        input.setText(initial);
        return input;
    }

    private static Label addReadOnly(Composite parent, String caption, String value) {
        new Label(parent, SWT.NONE).setText(caption);
        Label display = new Label(parent, SWT.NONE);
        display.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        display.setText(value);
        return display;
    }

    private void refreshVersions() {
        if (!saveSettings()) {
            return;
        }
        final StorageProjectSettings.Snapshot connection;
        try {
            connection = StorageProjectSettings.load(project);
        } catch (StorageException ex) {
            setErrorMessage("Не удалось прочитать сохранённые настройки из Secure Storage.");
            return;
        }
        if (connection.platformExecutable().isBlank()
                || connection.infobaseAddress().isBlank()
                || connection.address().isBlank()) {
            setErrorMessage("Заполните платформу, базу-посредник и адрес хранилища.");
            return;
        }
        refreshVersionsButton.setEnabled(false);
        setErrorMessage(null);
        setMessage("Запрашивается последняя версия хранилища (только чтение)...");
        RepositoryRevisionRefreshCoordinator.refresh(
            getShell(), project, connection,
            revision -> {
                if (observedRevisionLabel.isDisposed()) {
                    return;
                }
                // Never show a result read from obsolete connection fields.
                if (!connection.address().equals(address.getText().trim())
                        || !connection.infobaseAddress().equals(
                            infobaseAddress.getText().trim())) {
                    setErrorMessage("Параметры подключения изменены во время проверки. "
                        + "Повторите запрос версии.");
                } else {
                    observedRevisionLabel.setText(formatVersion(revision));
                    long applied = ReceiveRevisionStore.UNKNOWN;
                    if (activeBranch != null) {
                        String intermediary = connection.infobaseType().name()
                            + ":" + connection.infobaseAddress().trim();
                        applied = ReceiveRevisionStore.reviewed(
                            project, connection.address(), intermediary, activeBranch);
                    }
                    appliedRevisionLabel.setText(
                        formatAppliedVersion(applied, revision));
                    setMessage("Последняя версия хранилища прочитана: "
                        + revision + ". Обработка входящих изменений подтверждается после завершения сравнения.");
                }
                refreshVersionsButton.setEnabled(true);
            },
            reason -> {
                if (!refreshVersionsButton.isDisposed()) {
                    refreshVersionsButton.setEnabled(true);
                    setErrorMessage(reason);
                }
            });
    }

    /**
     * Local metadata-only operation: the retained-local decisions are NOT
     * source files, Git changes, or unreviewed incoming changes. The user
     * must explicitly confirm that the next fast receive will no longer
     * insist on a full review due to these historical markers.
     */
    private void clearLocalMarks() {
        if (saved == null || activeBranch == null) {
            setErrorMessage("Нет сохранённого подключения или ветки Git.");
            return;
        }
        // Never silently target a different intermediary or repository when
        // connection fields have been edited but not saved/reloaded.
        if (!saved.address().equals(address.getText().trim())
                || !saved.infobaseAddress().equals(infobaseAddress.getText().trim())
                || saved.infobaseType() != (infobaseType.getSelectionIndex() == 1
                    ? InfobaseType.SERVER : InfobaseType.FILE)) {
            setErrorMessage("Подключение изменено. Сохраните настройки и "
                + "откройте окно заново перед очисткой отметок.");
            return;
        }
        try {
            // The dialog may have stayed open while another settings window
            // changed the saved connection. Reset only the exact connection
            // whose marker count was displayed when this dialog opened.
            StorageProjectSettings.Snapshot current =
                StorageProjectSettings.load(project);
            if (!saved.address().equals(current.address())
                    || saved.infobaseType() != current.infobaseType()
                    || !saved.infobaseAddress().equals(current.infobaseAddress())) {
                setErrorMessage("Сохранённое подключение изменилось. "
                    + "Откройте настройки заново перед очисткой отметок.");
                return;
            }
            String actualBranch = GitReceiveGuard.currentBranch(project);
            if (!activeBranch.equals(actualBranch)) {
                setErrorMessage("Ветка Git изменилась. Откройте настройки "
                    + "проекта заново перед очисткой отметок.");
                return;
            }
            // Exclusion also covers a live native EDT editor and outgoing
            // operations, not just concurrent local-preferences writes.
            try (AutoCloseable lease =
                    ReceiveChangesCoordinator.acquireOutgoingReview(project, saved)) {
                String intermediary = saved.infobaseType().name() + ":"
                    + saved.infobaseAddress().trim();
                Set<String> marked = ReceivePendingStore.keptLocal(
                    project, saved.address(), activeBranch, intermediary);
                if (marked.isEmpty()) {
                    refreshLocalMarksCount();
                    setMessage("Отметок о сохранённых локальных изменениях нет.");
                    return;
                }
                boolean confirmed = org.eclipse.jface.dialogs.MessageDialog.openConfirm(
                    getShell(), "Сброс отметок о локальных изменениях",
                    "Сохранённых отметок: " + marked.size() + ".\n"
                    + "Проект: «" + project.getName() + "», ветка Git: «"
                    + activeBranch + "».\n\n"
                    + "Удалить ТОЛЬКО отметки о ранее оставленных локально "
                    + "изменениях?\n\n"
                    + "Код проекта EDT, Git, хранилище 1С, база-посредник, "
                    + "ожидающие изменения и обработанные версии "
                    + "не изменятся.\n\n"
                    + "После сброса быстрое получение больше не потребует "
                    + "полную сверку ИЗ-ЗА ЭТИХ отметок, хотя прежние "
                    + "различия с хранилищем могут остаться.");
                if (!confirmed) {
                    return;
                }
                int removed = ReceivePendingStore.clearKeptLocalMarks(
                    project, saved.address(), activeBranch, intermediary, marked);
                refreshLocalMarksCount();
                setErrorMessage(null);
                setMessage("Удалены отметки о сохранённых локальных изменениях: "
                    + removed + ". Содержимое проекта EDT не менялось.");
                org.eclipse.jface.dialogs.MessageDialog.openInformation(
                    getShell(), "Отметки сброшены",
                    "Удалены только отметки: " + removed
                    + ".\nФайлы проекта и хранилище не изменялись.");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            setErrorMessage("Проверка Git прервана, отметки не сброшены.");
        } catch (Exception ex) {
            setErrorMessage("Не удалось очистить отметки. Проверьте журнал "
                + "EDT и убедитесь, что не выполняется получение или Merge.");
            BridgeActivator.getDefault().getLog().error(
                "Kept-local markers reset failed: "
                + ex.getClass().getSimpleName());
            refreshLocalMarksCount();
        }
    }

    private void refreshLocalMarksCount() {
        if (clearLocalMarksButton == null || clearLocalMarksButton.isDisposed()
                || localMarksCountLabel == null || localMarksCountLabel.isDisposed()) {
            return;
        }
        if (saved == null || activeBranch == null
                || saved.address().isBlank() || saved.infobaseAddress().isBlank()) {
            localMarksCountLabel.setText("Недоступно");
            clearLocalMarksButton.setEnabled(false);
            return;
        }
        try {
            String intermediary = saved.infobaseType().name() + ":"
                + saved.infobaseAddress().trim();
            int count = ReceivePendingStore.keptLocal(
                project, saved.address(), activeBranch, intermediary).size();
            localMarksCountLabel.setText(Integer.toString(count));
            clearLocalMarksButton.setEnabled(count > 0);
        } catch (BackingStoreException | RuntimeException ex) {
            localMarksCountLabel.setText("Не удалось прочитать");
            clearLocalMarksButton.setEnabled(false);
            BridgeActivator.getDefault().getLog().warn(
                "Kept-local markers count unavailable: "
                + ex.getClass().getSimpleName());
        }
    }

    private void resetReceiveHistory() {
        if (saved == null || activeBranch == null) {
            setErrorMessage("Нет сохранённого подключения или ветки Git.");
            return;
        }
        // Do not silently retarget the reset to edited but unsaved fields.
        boolean proceed = org.eclipse.jface.dialogs.MessageDialog.openConfirm(
            getShell(), "Очистка истории получения",
            "Удалить из активного учёта старые снимки, версии и ожидающие "
            + "объекты только этого проекта и ветки «" + activeBranch + "»?\n\n"
            + "Перед удалением плагин создаст резервную копию в рабочей "
            + "области EDT. Настройки подключения и пароли сохранятся.\n\n"
            + "После очистки потребуется НОВАЯ полная сверка с актуальным "
            + "хранилищем. Старое сравнение не подтвердится автоматически.");
        if (!proceed) return;
        try {
            Path backup = ReceiveStateMaintenance.archiveAndReset(
                project, saved, activeBranch);
            observedRevisionLabel.setText("Не определена");
            appliedRevisionLabel.setText("Не определена");
            setErrorMessage(null);
            setMessage("История получения очищена. Резервная копия: "
                + backup + ". Для новой исходной точки выполните полную сверку.");
            org.eclipse.jface.dialogs.MessageDialog.openInformation(
                getShell(), "История получения очищена",
                "Резервная копия сохранена локально:\n"
                    + backup + "\n\nТеперь запустите полную сверку "
                    + "с актуальным хранилищем.");
        } catch (Exception e) {
            setErrorMessage("История не очищена полностью либо обнаружен "
                + "незавершённый журнал. Не запускайте повторное получение "
                + "до проверки журнала EDT и резервной копии.");
            BridgeActivator.getDefault().getLog().error(
                "Receive history reset failed: "
                + e.getClass().getSimpleName());
        }
    }

    private static String formatVersion(long version) {
        return version >= 1 ? Long.toString(version) : "Не определена";
    }

    private static String formatAppliedVersion(long applied, long observed) {
        if (applied >= 1) {
            return Long.toString(applied);
        }
        // An observed HEAD says nothing about what the user actually merged.
        return observed >= 1 ? "Не подтверждена" : "Не определена";
    }

    private static final int AUTOMATIC_RECEIVE_BUTTON_ID = IDialogConstants.CLIENT_ID + 1;
    private static final int MANUAL_RECEIVE_BUTTON_ID = IDialogConstants.CLIENT_ID + 2;
    private static final int FULL_REVIEW_BUTTON_ID = IDialogConstants.CLIENT_ID + 3;

    @Override
    protected void okPressed() {
        // MCP configuration is separate: receiving/publishing never depends
        // on MCP token validation. Persist it only on explicit Save.
        if (saveSettings() && (mcpPanel == null || mcpPanel.save())) {
            super.okPressed();
        }
    }

    @Override
    protected void buttonPressed(int buttonId) {
        if (buttonId == AUTOMATIC_RECEIVE_BUTTON_ID
                || buttonId == MANUAL_RECEIVE_BUTTON_ID
                || buttonId == FULL_REVIEW_BUTTON_ID) {
            if (saveSettings()) {
                try {
                    StorageProjectSettings.Snapshot current =
                        StorageProjectSettings.load(project);
                    // A JFace TitleAreaDialog is modal. Opening EDT's merge
                    // editor while this dialog remains open would block the
                    // user's ability to interact with the merge editor.
                    Composite dialogParent = getShell().getParent();
                    Shell workbenchShell = dialogParent == null
                        ? null : dialogParent.getShell();
                    if (workbenchShell == null || workbenchShell.isDisposed()) {
                        setErrorMessage("Окно EDT недоступно для получения изменений.");
                        return;
                    }
                    close();
                    workbenchShell.getDisplay().asyncExec(() -> {
                        if (!workbenchShell.isDisposed() && project.isAccessible()) {
                            ReceiveChangesCoordinator.receive(
                                workbenchShell, project, current,
                                buttonId == FULL_REVIEW_BUTTON_ID
                                    ? ReceiveChangesCoordinator.ReceiveMode.FULL_REVIEW
                                    : buttonId == AUTOMATIC_RECEIVE_BUTTON_ID
                                        ? ReceiveChangesCoordinator.ReceiveMode.AUTOMATIC
                                        : ReceiveChangesCoordinator.ReceiveMode.INCREMENTAL);
                        }
                    });
                } catch (StorageException ex) {
                    setErrorMessage("Не удалось получить настройки Secure Storage.");
                }
            }
            return;
        }
        super.buttonPressed(buttonId);
    }

    /**
     * Save the current project options and close the modal dialog before
     * starting the already implemented outgoing coordinator. The task must
     * outlive this dialog and use the real EDT workbench shell.
     */
    private void publishFromDialog() {
        if (!saveSettings()) return;
        try {
            StorageProjectSettings.Snapshot current =
                StorageProjectSettings.load(project);
            if (current.address().isBlank()
                    || current.infobaseAddress().isBlank()
                    || current.platformExecutable().isBlank()) {
                setErrorMessage("Сначала заполните подключение к хранилищу, "
                    + "адрес базы-посредника и путь к платформе 1С.");
                return;
            }
            Composite parent = getShell().getParent();
            Shell workbenchShell = parent == null ? null : parent.getShell();
            if (workbenchShell == null || workbenchShell.isDisposed()) {
                setErrorMessage("Главное окно EDT недоступно для помещения.");
                return;
            }
            close();
            workbenchShell.getDisplay().asyncExec(() -> {
                if (!workbenchShell.isDisposed() && project.isAccessible()) {
                    OutgoingReadinessCoordinator.check(
                        workbenchShell, project, current);
                }
            });
        } catch (StorageException ex) {
            setErrorMessage("Не удалось прочитать настройки Secure Storage EDT.");
        }
    }

    private boolean saveSettings() {
        if (saved == null) {
            setErrorMessage("Настройки не были загружены. Сохранение запрещено.");
            return false;
        }
        try {
            StorageProjectSettings.save(project, address.getText(),
                username.getText(), password.getText(),
                infobaseType.getSelectionIndex() == 1
                    ? InfobaseType.SERVER : InfobaseType.FILE,
                infobaseAddress.getText(), platformExecutable.getText(),
                infobaseUsername.getText(), infobasePassword.getText(),
                manualOutgoing.getSelection(), outgoingCommentSuffix.getText());
            StorageProjectSettings.saveMirrorSync(project, mirrorSync.getSelection());
            StorageProjectSettings.savePublishChangedParts(project,
                publishChangedParts.getSelection());
            setErrorMessage(null);
            return true;
        } catch (IllegalArgumentException ex) {
            setErrorMessage(ex.getMessage());
        } catch (StorageException | IOException | BackingStoreException | RuntimeException ex) {
            // Avoid leaking text from third-party secrets or providers.
            setErrorMessage("Не удалось сохранить настройки. Проверьте доступ к "
                + "Secure Storage и настройкам рабочей области.");
        }
        return false;
    }

    private String mirrorStateText() {
        try {
            Path dir = Path.of(project.getLocation().toOSString());
            String mirror = org.xander.edt.storagebridge.core.StorageMirror.head(dir);
            if (mirror == null) return "Зеркало не создано.";
            long revision = org.xander.edt.storagebridge.core.StorageMirror.revision(dir, mirror);
            String base = activeBranch == null ? null
                : org.xander.edt.storagebridge.core.StorageMirror.base(dir, activeBranch);
            long baseRevision = base == null ? -1
                : org.xander.edt.storagebridge.core.StorageMirror.revision(dir, base);
            return "Зеркало: версия " + revision + ". База ветки"
                + (activeBranch == null ? "" : " " + activeBranch) + ": "
                + (base == null ? "не задана" : "версия " + baseRevision) + ". Режим: "
                + (saved != null && saved.mirrorSync() ? "включён" : "выключен") + ".";
        } catch (Exception ex) {
            return "Состояние зеркала не прочитано.";
        }
    }

    private static String pluginVersion() {
        try {
            return BridgeActivator.getDefault().getBundle().getVersion().toString();
        } catch (RuntimeException ex) {
            return "(версия неизвестна)";
        }
    }

    /** The standard Eclipse/EDT p2 "Check for Updates" command. */
    private void checkForUpdates() {
        String command = "org.eclipse.equinox.p2.ui.sdk.update";
        try {
            var handlers = org.eclipse.ui.PlatformUI.getWorkbench()
                .getService(org.eclipse.ui.handlers.IHandlerService.class);
            handlers.executeCommand(command, null);
        } catch (Exception ex) {
            org.eclipse.jface.dialogs.MessageDialog.openInformation(getShell(),
                "Проверка обновлений",
                "Штатная проверка обновлений EDT недоступна в этой сборке ("
                + ex.getClass().getSimpleName() + "). Установленная версия "
                + "плагина: " + pluginVersion() + ".");
        }
    }

    @Override
    protected void createButtonsForButtonBar(Composite parent) {
        Button automatic = createButton(parent, AUTOMATIC_RECEIVE_BUTTON_ID,
            "Получить (автоматически)", false);
        automatic.setEnabled(saved != null);
        automatic.setToolTipText("Получить изменения из классического хранилища "
            + "и применить все отличия штатным EDT Merge без открытия "
            + "редактора сравнения. Варианты из хранилища имеют приоритет. "
            + "Перед запуском требуется чистый Git.");
        Button receive = createButton(parent, MANUAL_RECEIVE_BUTTON_ID,
            "Получить (сравнение)", false);
        receive.setEnabled(saved != null);
        receive.setToolTipText("Прежний выборочный механизм получения "
            + "с открытием штатного редактора сравнения и объединения EDT.");
        Button full = createButton(parent, FULL_REVIEW_BUTTON_ID,
            "Полное получение", false);
        full.setEnabled(saved != null);
        full.setToolTipText("Повторно обновить базу-посредник, выгрузить ВСЮ "
            + "конфигурацию в XML и открыть полное сравнение EDT. "
            + "Git и журнал непринятых изменений не сбрасываются.");
        createButton(parent, IDialogConstants.OK_ID, "Сохранить", true);
        createButton(parent, IDialogConstants.CANCEL_ID, "Отмена", false);
    }
}
