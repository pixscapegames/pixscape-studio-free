package games.pixscape.studio.ui.main;

import games.pixscape.studio.ui.modal.StudioSettingsWindow;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.TextureRegion;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.Stage;
import com.badlogic.gdx.scenes.scene2d.ui.Image;
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane;
import com.badlogic.gdx.scenes.scene2d.ui.Table;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.scenes.scene2d.utils.ClickListener;
import com.badlogic.gdx.scenes.scene2d.utils.TextureRegionDrawable;
import com.badlogic.gdx.utils.ObjectMap;
import com.kotcrab.vis.ui.VisUI;
import com.kotcrab.vis.ui.widget.*;
import com.kotcrab.vis.ui.widget.file.FileChooser;
import com.kotcrab.vis.ui.widget.file.FileTypeFilter;
import com.kotcrab.vis.ui.widget.file.StreamingFileChooserListener;
import games.pixscape.runtime.configuration.PlatformTarget;
import games.pixscape.studio.BuildInfo;
import games.pixscape.studio.PixscapeStudioApplication;
import games.pixscape.studio.configuration.EditorSettings;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.document.OpenEditorDocument;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.service.TmxDestination;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.ProjectOpenFailure;
import games.pixscape.studio.service.RecentProjectsService;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.ui.asset.ImportDialog;
import games.pixscape.studio.ui.config.ProjectSettingsWindow;
import games.pixscape.studio.ui.docking.DockManager;
import games.pixscape.studio.ui.docking.DockablePanel;
import games.pixscape.studio.ui.hud.HudWidgetsPanel;
import games.pixscape.studio.ui.importer.TmxImportDialog;
import games.pixscape.studio.ui.importer.TmxImportMessageDialog;
import games.pixscape.studio.ui.importer.TmxImportUiSupport;
import games.pixscape.studio.ui.layer.LayersPanel;
import games.pixscape.studio.ui.log.LogWindow;
import games.pixscape.studio.ui.modal.Dialogs;
import games.pixscape.studio.ui.modal.StudioDialog;
import games.pixscape.studio.ui.modal.StudioFileChooser;
import games.pixscape.studio.ui.shaders.ShaderManagerDialog;
import games.pixscape.studio.ui.widget.CheckBoxMenuItem;

import java.util.List;
import java.util.Optional;

public class TopMenuBar extends MenuBar {

    private final StudioApplicationAdapter app;
    private final SceneService sceneService;
    private final RecentProjectsService recentProjectsService;

    private final ObjectMap<DockablePanel, CheckBoxMenuItem> panelToCheck = new ObjectMap<>();
    private CheckBoxMenuItem widgetsMenuItem;
    private CheckBoxMenuItem layersMenuItem;

    private final MenuItem projectSettings;

    private final MenuItem importMenuItem;
    private final MenuItem save;
    private final MenuItem saveAll;
    private final MenuItem saveAndExport;
    private final MenuItem saveAs;
    private final PopupMenu recentProjectsMenu;

    private final Menu editMenu;
    private final DistributeMenu distribute;
    private final MenuItem transformSelection;
    private final MenuItem duplicateSelection;
    private final Menu shaderMenu;
    private final Menu viewMenu;
    private final MenuItem cut;
    private final MenuItem copy;
    private final MenuItem paste;
    private final MenuItem undo;
    private final MenuItem redo;
    private boolean projectActive;

    private static final String FILE_PREF_NAME = "project.json";

    public TopMenuBar(StudioApplicationAdapter app, DockManager dockManager, SceneService sceneService) {
        this.app = app;
        this.sceneService = sceneService;
        this.recentProjectsService = new RecentProjectsService();

        final Menu file = new Menu("File");

        // --- New Project / New Scene ---
        final MenuItem newScene = new MenuItem("New");
        onClick(newScene, () -> runWithSaveIfDirty(this::newProject));

        // --- Open Project ---
        final MenuItem open = new MenuItem("Open...");
        onClick(open, () -> runWithSaveIfDirty(() -> {
            FileChooser chooser;
            try (var timing = games.pixscape.studio.service.StartupDiagnostics.measure("open-file-chooser-construction")) {
                chooser = getChooser();
            }
            chooser.setListener(new StreamingFileChooserListener() {
                @Override
                public void selected(FileHandle file) {
                    openProjectWithProgress(file, "open project");
                }
            });
            chooser.setMode(FileChooser.Mode.OPEN);
            chooser.setSelectionMode(FileChooser.SelectionMode.FILES);
            chooser.setPrefsName(FILE_PREF_NAME);
            chooser.setDirectory(StudioFs.defaultUserProjectsRoot());

            getTable().getStage().addActor(chooser.fadeIn());
        }));

        recentProjectsMenu = new PopupMenu();
        final MenuItem recentProjects = new MenuItem("Recent Projects");
        recentProjects.setSubMenu(recentProjectsMenu);
        recentProjects.addListener(new ClickListener() {
            @Override
            public void enter(InputEvent event, float x, float y, int pointer, Actor fromActor) {
                refreshRecentProjectsMenu();
            }
        });
        refreshRecentProjectsMenu();

        PopupMenu importMenu = new PopupMenu();
        importMenuItem = new MenuItem("Import");
        importMenuItem.setSubMenu(importMenu);

        MenuItem importAssetsItem = new MenuItem("Assets...");
        onClick(importAssetsItem, () -> new ImportDialog(
                app,
                items -> sceneService.importAssets(items),
                (directory, profileSettings) -> sceneService.importTilesetDirectory(directory, profileSettings)
        ).show(app.getUiStage()));
        importMenu.addItem(importAssetsItem);

        MenuItem importTmxItem = new MenuItem("Tiled map (.tmx)...");
        onClick(importTmxItem, this::openTmxImportChooser);
        importMenu.addItem(importTmxItem);

        save = new MenuItem("Save Current Tab");
        save.setShortcut("Ctrl+S");
        onClick(save, () -> runSaveWithProgress(null));

        saveAll = new MenuItem("Save All");
        saveAll.setShortcut("Ctrl+Shift+S");
        onClick(saveAll, () -> saveAll(null));

        saveAndExport = new MenuItem("Save All and Export");
        onClick(saveAndExport, () -> saveAndExport(this::refreshRecentProjectsMenu));

        saveAs = new MenuItem("Save As...");
        onClick(saveAs, this::saveProjectAs);

        projectSettings = new MenuItem("Project settings...");
        onClick(projectSettings, () -> {
            if (ProjectConfig.getInstance() == null) return;
            ProjectSettingsWindow win = new ProjectSettingsWindow(app);
            getTable().getStage().addActor(win.fadeIn());
        });

        MenuItem exit = new MenuItem("Exit");
        onClick(exit, app::closeRequested);

        // --------------------------------------------------------------------
        // EDIT
        // --------------------------------------------------------------------
        editMenu = new Menu("Edit");
        distribute = new DistributeMenu(app);
        transformSelection = new MenuItem("Transform Selection…");
        onClick(transformSelection, () -> {
            if (!transformSelection.isDisabled() && app.getEditorDocumentManager().activeDocument()
                    instanceof games.pixscape.studio.document.SceneEditorDocument doc) {
                new TransformSelectionDialog(app, doc).open();
            }
        });

        duplicateSelection = new MenuItem("Duplicate Selection…");
        onClick(duplicateSelection, () -> {
            if (!duplicateSelection.isDisabled() && app.getEditorDocumentManager().activeDocument()
                    instanceof games.pixscape.studio.document.SceneEditorDocument doc) {
                new DuplicateSelectionDialog(app, doc).open();
            }
        });

        cut = new MenuItem("Cut");
        cut.setShortcut("Ctrl+X");
        onClick(cut, () -> app.getCanvas().getClipboardService().cutSelection());
        copy = new MenuItem("Copy");
        copy.setShortcut("Ctrl+C");
        onClick(copy, () -> app.getCanvas().getClipboardService().copySelection());
        paste = new MenuItem("Paste");
        paste.setShortcut("Ctrl+V");
        onClick(paste, () -> app.getCanvas().getClipboardService().paste());

        undo = new MenuItem("Undo");
        undo.setShortcut("Ctrl+Z");
        onClick(undo, app::undoActiveDocument);

        redo = new MenuItem("Redo");
        redo.setShortcut("Ctrl+Y");
        onClick(redo, () -> {
            app.redoActiveDocument();
        });

        app.getEditorDocumentManager().addListener(new EditorDocumentManager.Listener() {
            @Override
            public void documentOpened(OpenEditorDocument document) {
                refreshWorldEditingAvailability();
            }

            @Override
            public void documentActivated(OpenEditorDocument previous, OpenEditorDocument current) {
                refreshWorldEditingAvailability();
            }

            @Override
            public void documentClosed(OpenEditorDocument document) {
                refreshWorldEditingAvailability();
            }

            @Override
            public void documentTitleChanged(OpenEditorDocument document) {
                refreshWorldEditingAvailability();
            }
        });

        // --------------------------------------------------------------------
        // SHADER
        // --------------------------------------------------------------------
        shaderMenu = new Menu("Shader");

        MenuItem handleShadersItem = new MenuItem("Shader manager");
        onClick(handleShadersItem, this::onHandleShadersClicked);


        // --------------------------------------------------------------------
        // VIEW
        // --------------------------------------------------------------------
        viewMenu = new Menu("View");

        dockManager.register(new LogWindow(), null, false);

        for (DockablePanel panel : dockManager.getPanels()) {
            CheckBoxMenuItem cb = new CheckBoxMenuItem(panel.getTitleText(), panel.isVisible());
            panelToCheck.put(panel, cb);
            if (panel instanceof HudWidgetsPanel) widgetsMenuItem = cb;
            if (panel instanceof LayersPanel) layersMenuItem = cb;

            cb.addListener(new ChangeListener() {
                @Override
                public void changed(ChangeEvent event, Actor actor) {
                    boolean checked = cb.check.isChecked();

                    if (panel.getDockMode() == DockablePanel.DockMode.WINDOW_ONLY) {
                        if (checked) {
                            dockManager.undock(panel);   // opens the window
                        } else {
                            dockManager.hide(panel);     // closes the window
                        }
                    } else {
                        // dockable classique
                        if (checked) {
                            dockManager.show(panel);
                        } else {
                            dockManager.hide(panel);
                        }
                    }
                }
            });

            viewMenu.addItem(cb);
        }

        viewMenu.addSeparator();
        CheckBoxMenuItem rulers = new CheckBoxMenuItem("Rulers", dockManager.isRulersVisible());
        onClick(rulers.check, () -> app.setActiveCanvasRulersVisible(rulers.check.isChecked()));
        viewMenu.addItem(rulers);

        CheckBoxMenuItem gridOnTop = new CheckBoxMenuItem("Grid on top", EditorSettings.get().gridOnTop);
        gridOnTop.check.setName("editor-grid-on-top");
        onClick(gridOnTop.check, () -> {
            EditorSettings.get().gridOnTop = gridOnTop.check.isChecked();
            EditorSettings.save();
        });
        new Tooltip.Builder("Draw the editing grid above world content, below editing tools.")
                .target(gridOnTop.check).build();
        viewMenu.addItem(gridOnTop);

        setMenuListener(new MenuBarListener() {
            @Override
            public void menuOpened(Menu menu) {
                if (menu == editMenu) {
                    refreshWorldEditingAvailability();
                }
                if (menu == viewMenu) {
                    boolean enabled = app.getCanvas().getStudioEditingModeService().allowsWorldEditingActions()
                            || app.hudCanvasActive();
                    rulers.setDisabled(!enabled);
                    rulers.check.setDisabled(!enabled);
                    rulers.check.setProgrammaticChangeEvents(false);
                    rulers.check.setChecked(dockManager.isRulersVisible());
                    rulers.check.setProgrammaticChangeEvents(true);
                }
            }

            @Override
            public void menuClosed(Menu menu) {
            }
        });

        // Sync checkbox if dockManager changes visibility elsewhere
        dockManager.addListener((panel, visible) -> {
            CheckBoxMenuItem cb = panelToCheck.get(panel);
            if (cb == null) return;
            cb.check.setProgrammaticChangeEvents(false);
            cb.check.setChecked(visible);
            cb.check.setProgrammaticChangeEvents(true);
        });

        // --------------------------------------------------------------------
        // ABOUT
        // --------------------------------------------------------------------
        Menu helpMenu = new Menu("Help");

        MenuItem documentationItem = new MenuItem("Documentation");
        documentationItem.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                Gdx.net.openURI("https://pixscape.games/docs/");
            }
        });
        MenuItem gitHubItem = new MenuItem("Runtime (GitHub)");
        gitHubItem.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                Gdx.net.openURI("https://github.com/pixscapegames/pixscape-runtime");
            }
        });

        MenuItem aboutItem = new MenuItem("About Pixscape");
        aboutItem.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                showAboutDialog(actor.getStage());
            }
        });

        helpMenu.addItem(documentationItem);
        helpMenu.addItem(gitHubItem);
        helpMenu.addSeparator();
        helpMenu.addItem(aboutItem);

        // --------------------------------------------------------------------
        // Assemble menus
        // --------------------------------------------------------------------
        file.addItem(newScene);
        file.addItem(open);
        file.addItem(recentProjects);
        file.addItem(importMenuItem);
        file.addItem(save);
        file.addItem(saveAll);
        file.addItem(saveAndExport);
        file.addItem(saveAs);
        file.addSeparator();
        MenuItem studioSettings = new MenuItem("Studio Settings...");
        studioSettings.setName("studio-settings-item");
        onClick(studioSettings, () -> getTable().getStage().addActor(
                new StudioSettingsWindow(app.mcpController(), app.projectDirectory()).fadeIn()));
        file.addItem(studioSettings);
        file.addItem(projectSettings);
        file.addSeparator();
        file.addItem(exit);
        addMenu(file);

        editMenu.addItem(cut);
        editMenu.addItem(copy);
        editMenu.addItem(paste);
        editMenu.addItem(undo);
        editMenu.addItem(redo);
        editMenu.addSeparator();
        editMenu.addItem(distribute);
        editMenu.addItem(transformSelection);
        editMenu.addItem(duplicateSelection);
        editMenu.openButton.addListener(new com.badlogic.gdx.scenes.scene2d.InputListener() {
            @Override
            public boolean touchDown(com.badlogic.gdx.scenes.scene2d.InputEvent event,
                                     float x, float y, int pointer, int button) {
                refreshWorldEditingAvailability();
                return false;
            }
        });
        addMenu(editMenu);
        addMenu(viewMenu);

        shaderMenu.addItem(handleShadersItem);
        addMenu(shaderMenu);

        addMenu(helpMenu);

        EventFlow.i().subscribe(EventFlow.StudioEditingModeChanged.class,
                event -> refreshWorldEditingAvailability());
        onStart();
    }

    private void showAboutDialog(Stage stage) {
        final Texture logoTexture = new Texture(Gdx.files.classpath(PixscapeStudioApplication.ICON_48));
        final Image logo = new Image(new TextureRegionDrawable(new TextureRegion(logoTexture)));

        VisDialog dialog = new StudioDialog("About Pixscape Studio") {
            private boolean disposed;

            private void disposeLogoOnce() {
                if (!disposed) {
                    disposed = true;
                    logoTexture.dispose();
                }
            }

            @Override
            protected void result(Object object) {
                if ("copy".equals(object)) {
                    Gdx.app.getClipboard().setContents(buildAboutText());
                }
                hide();
            }

            @Override
            public void hide() {
                disposeLogoOnce();
                super.hide();
            }
        };

        dialog.setResizable(false);
        dialog.setMovable(true);
        dialog.setModal(true);
        dialog.closeOnEscape();

        Table content = dialog.getContentTable();
        content.pad(16);

        Table info = new VisTable();
        info.left();
        info.defaults().left().padBottom(4);

        info.add(new VisLabel("Pixscape Studio " + BuildInfo.APP_VERSION)).left().padBottom(15).row();

        info.add(new VisLabel("Build #" + BUILD_IDENTIFIER + ", built on " + BuildInfo.BUILD_DATE))
                .left().padBottom(10).row();

        info.add(new VisLabel("Runtime version: " + System.getProperty("java.runtime.version"))).left().row();
        info.add(new VisLabel("VM: " + System.getProperty("java.vm.name"))).left().row();
        info.add(new VisLabel("OS: " + System.getProperty("os.name") + " " + System.getProperty("os.arch"))).left().row();

        LinkLabel siteLink = new LinkLabel("Pixscape", "https://pixscape.games");

        LinkLabel ossLink = new LinkLabel("open-source software", "internal://oss");
        ossLink.setListener(url -> showOpenSourceDialog(stage));

        LinkLabel contributorsLink = new LinkLabel("Contributors", "internal://contributors");
        contributorsLink.setListener(url -> showContributorsDialog(stage));

        Table poweredRow = new VisTable();
        poweredRow.left();
        poweredRow.add(new VisLabel("Powered by ")).left();
        poweredRow.add(ossLink).left();

        info.add(poweredRow).left().padTop(6).padBottom(6).row();
        info.add(contributorsLink).left().padBottom(6).row();

        Table copyrightRow = new VisTable();
        copyrightRow.left();
        copyrightRow.add(new VisLabel("Copyright © 2026  ")).left();
        copyrightRow.add(siteLink).left();

        info.add(copyrightRow).left().row();

        content.add(logo).size(48).top().left().padRight(16);
        content.add(info).growX().left();

        dialog.button("Copy and Close", "copy");
        dialog.button("Close", "close");

        dialog.pack();
        dialog.centerWindow();
        dialog.show(stage);
    }

    private void showOpenSourceDialog(Stage stage) {
        VisDialog dialog = new StudioDialog("Open-source software");
        dialog.setResizable(false);
        dialog.setMovable(true);
        dialog.setModal(true);
        dialog.closeOnEscape();

        Table content = dialog.getContentTable();
        content.pad(16);

        VisTable root = new VisTable();
        root.left().top();

        root.add(new VisLabel("Pixscape uses the following open-source software:"))
                .left()
                .colspan(3)
                .padBottom(12)
                .row();

        root.add(new VisLabel("Name")).left().padRight(24).padBottom(8);
        root.add(new VisLabel("Version")).left().width(100).padRight(24).padBottom(8);
        root.add(new VisLabel("License")).left().width(110).padBottom(8).row();

        for (OssEntry entry : OSS_ENTRIES) {
            root.add(new VisLabel(entry.name())).left().padRight(24).padBottom(4);
            root.add(new VisLabel(entry.version())).left().width(100).padRight(24).padBottom(4);
            root.add(new VisLabel(entry.license())).left().width(110).padBottom(4).row();
        }

        ScrollPane scrollPane = new ScrollPane(root);
        scrollPane.setFadeScrollBars(false);
        scrollPane.setScrollingDisabled(true, false);

        content.add(scrollPane).width(560).height(300).grow();

        dialog.button("Close");
        dialog.pack();
        dialog.centerWindow();
        dialog.show(stage);
    }

    private void showContributorsDialog(Stage stage) {
        VisDialog dialog = new StudioDialog("Contributors");
        dialog.setResizable(false);
        dialog.setMovable(true);
        dialog.setModal(true);
        dialog.closeOnEscape();

        Table content = dialog.getContentTable();
        content.pad(16);

        VisTable root = new VisTable();
        root.left().top();

        VisLabel introduction = new VisLabel(
                "Pixscape grows thanks to people who contribute code, testing, feedback, "
                        + "documentation, art, tutorials, and community support."
        );
        introduction.setWrap(true);
        root.add(introduction).width(480).left().padBottom(14).row();

        for (ContributorEntry entry : CONTRIBUTORS) {
            LinkLabel identityLink = new LinkLabel(entry.displayName(), entry.url());
            root.add(identityLink).left().padBottom(3).row();
            root.add(new VisLabel(entry.contribution())).left().padBottom(12).row();
        }

        content.add(root).left().top();

        dialog.button("Close");
        dialog.pack();
        dialog.centerWindow();
        dialog.show(stage);
    }

    private String buildAboutText() {
        StringBuilder text = new StringBuilder()
                .append("Pixscape Studio ").append(BuildInfo.APP_VERSION).append('\n')
                .append("Build #").append(BUILD_IDENTIFIER).append('\n')
                .append("Built on ").append(BuildInfo.BUILD_DATE).append("\n\n")
                .append("Runtime version: ").append(System.getProperty("java.runtime.version")).append('\n')
                .append("VM: ").append(System.getProperty("java.vm.name")).append('\n')
                .append("OS: ").append(System.getProperty("os.name")).append(' ')
                .append(System.getProperty("os.arch"))
                .append("\n\nContributors:\n");

        for (ContributorEntry entry : CONTRIBUTORS) {
            text.append("- ").append(entry.displayName()).append(" — ")
                    .append(entry.contribution()).append('\n');
        }

        return text.toString().stripTrailing();
    }

    private record OssEntry(String name, String version, String license) {
    }

    private record ContributorEntry(String name, String handle, String url, String contribution) {
        private String displayName() {
            return handle == null || handle.isBlank() ? name : name + " (" + handle + ")";
        }
    }

    private static final String BUILD_IDENTIFIER = "PS-001";

    private static final ContributorEntry[] CONTRIBUTORS = new ContributorEntry[]{
            new ContributorEntry(
                    "Tommy Ettinger",
                    "@tommyettinger",
                    "https://github.com/tommyettinger",
                    "LibGDX ecosystem and community support."
            ),
            new ContributorEntry(
                    "Quillraven",
                    "@Quillraven",
                    "https://github.com/Quillraven",
                    "Tiled map import testing and feedback."
            )
    };

    private static final OssEntry[] OSS_ENTRIES = new OssEntry[]{
            new OssEntry("LibGDX", BuildInfo.GDX_VERSION, "Apache-2.0"),
            new OssEntry("gdx-freetype", BuildInfo.GDX_VERSION, "Apache-2.0"),
            new OssEntry("LWJGL3 backend", BuildInfo.GDX_VERSION, "Apache-2.0"),
            new OssEntry("gdx-controllers", BuildInfo.GDX_CONTROLLERS_VERSION, "Apache-2.0"),
            new OssEntry("Box2D", BuildInfo.GDX_VERSION, "Apache-2.0"),
            new OssEntry("libgdx-utils", BuildInfo.LIBGDX_UTILS_VERSION, "Apache-2.0"),
            new OssEntry("libgdx-utils-box2d", BuildInfo.LIBGDX_UTILS_BOX2D_VERSION, "Apache-2.0"),
            new OssEntry("box2dlights", BuildInfo.BOX2DLIGHTS_VERSION, "Apache-2.0"),
            new OssEntry("ShapeDrawer", BuildInfo.SHAPEDRAWER_VERSION, "MIT"),
            new OssEntry("VisUI", BuildInfo.VISUI_VERSION, "Apache-2.0"),
            new OssEntry("libgdx-texturepacker", BuildInfo.TEXTUREPACKER_VERSION, "Apache-2.0"),
            new OssEntry("libgdx-textureunpacker", BuildInfo.TEXTUREUNPACKER_VERSION, "Apache-2.0")
    };

    private void runWithSaveIfDirty(Runnable next) {
        if (next == null) {
            return;
        }

        if (!app.hasDirtyEditorDocuments()) {
            next.run();
            return;
        }

        // NO
        YesNoDialog.show(
                app.getUiStage(),
                VisUI.getSkin(),
                "Unsaved changes",
                "The current project has unsaved changes.\nDo you want to save before continuing?",
                () -> {
                    // YES
                    saveAll(next);
                },
                next
        );
    }

    private void saveAndExport(Runnable onSuccess) {
        app.getSceneService().saveAndExportWithProgress(app.getUiStage(), onSuccess,
                error -> Dialogs.showOKDialog(app.getUiStage(), "Save All and Export", PreviewLaunchSupport.userMessageFor(error)));
    }

    private void saveAll(Runnable next) {
        app.saveAllWithProgress(next, failure -> Dialogs.showOKDialog(app.getUiStage(), "Save All failed",
            PreviewLaunchSupport.userMessageFor(failure)));
    }

    private void runSaveWithProgress(Runnable onSuccess) {
        app.saveActiveDocumentWithProgress(
                () -> {
                    refreshRecentProjectsMenu();
                    if (onSuccess != null) onSuccess.run();
                },
                throwable -> Dialogs.showOKDialog(
                        app.getUiStage(),
                        "Save failed",
                        PreviewLaunchSupport.userMessageFor(throwable)
                )
        );
    }


    // ------------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------------
    private void newProject() {
        NewProjectWindow w = new NewProjectWindow("New project");

        w.getOKButton().addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                String projectTitle = w.getProjectTitle();
                String fileName = w.getProjectFileName();
                String projectDirectory = w.getProjectDirectoryPath();
                String root = w.getExportRootPathDir();

                if (projectTitle.isBlank() || fileName.isBlank() || root.isBlank()) {
                    return;
                }

                // 1) Create the project (writes .json, initializes cfg, directories, default scene, etc.)
                try {
                    sceneService.newProject(
                            projectTitle,
                            fileName,
                            projectDirectory,
                            root,
                            PlatformTarget.DESKTOP_GL30,
                            w.getGlSamples()
                    );
                } catch (RuntimeException ex) {
                    Dialogs.showOKDialog(
                            app.getUiStage(),
                            "Project creation failed",
                            ex.getMessage()
                    );
                    onStart();
                    return;
                }

                FileHandle projectFile = sceneService.getStudioProjectFile();

                assert projectFile != null;
                if (!projectFile.exists()) {
                    Gdx.app.error("TopMenuBar", "New project file not found (studio workspace): " + projectFile.path());
                    return;
                }
                Optional<ProjectOpenFailure> failure = sceneService.tryOpenProject(projectFile, "open newly created project");
                if (failure.isPresent()) {
                    Gdx.app.error("TopMenuBar", "Project open failed after creation: " + projectFile.path(), failure.get().cause());
                    onStart();
                    Dialogs.showOKDialog(
                            app.getUiStage(),
                            "Project not loaded",
                            failure.get().message()
                    );
                    return;
                }

                // 3) UI + close window
                refreshRecentProjectsMenu();
                beginProject();
                w.fadeOut();
            }
        });

        app.getUiStage().addActor(w.fadeIn());
    }

    public void beginProject() {
        projectActive = true;
        projectSettings.setDisabled(false);
        importMenuItem.setDisabled(false);
        save.setDisabled(false);
        saveAs.setDisabled(false);
        refreshWorldEditingAvailability();
        shaderMenu.openButton.setDisabled(false);
    }

    public void onStart() {
        projectActive = false;
        projectSettings.setDisabled(true);
        importMenuItem.setDisabled(true);
        save.setDisabled(true);
        saveAs.setDisabled(true);
        refreshWorldEditingAvailability();
        shaderMenu.openButton.setDisabled(true);
    }

    private void refreshWorldEditingAvailability() {
        boolean worldAllowed = projectActive
                && app.getCanvas().getStudioEditingModeService().allowsWorldEditingActions();
        OpenEditorDocument active = app.getEditorDocumentManager().activeDocument();
        save.setDisabled(!projectActive || active == null);
        saveAll.setDisabled(!projectActive);
        saveAndExport.setDisabled(!projectActive);
        var history = projectActive ? app.activeHistory() : null;
        refreshWidgetsAvailability(widgetsMenuItem, app.getEditorDocumentManager(), projectActive);
        refreshLayersAvailability(layersMenuItem, app.getEditorDocumentManager());
        var tileProperties = app.inspectedTileProperties();
        var tileAnimation = app.inspectedTileAnimationProperties();
        editMenu.openButton.setDisabled(!projectActive || (active == null && tileProperties == null && tileAnimation == null));
        int independent = distribute.refresh(worldAllowed && tileProperties == null && tileAnimation == null);
        transformSelection.setDisabled(independent < 2);
        duplicateSelection.setDisabled(!worldAllowed || tileProperties != null || tileAnimation != null
                || !(active instanceof games.pixscape.studio.document.SceneEditorDocument doc)
                || !app.getCanvas().isAttached(doc.context()) || !app.getCanvas().getAlignService().canEditSelection()
                || doc.context().selectionService().getValidFirstSelectedEntityId() < 0);
        cut.setDisabled(!worldAllowed);
        copy.setDisabled(!worldAllowed);
        paste.setDisabled(!worldAllowed);
        undo.setDisabled(history == null || !history.canUndo());
        redo.setDisabled(history == null || !history.canRedo());
    }

    static void refreshWidgetsAvailability(CheckBoxMenuItem item,
                                           EditorDocumentManager documents,
                                           boolean projectActive) {
        if (item == null) return;
        boolean available = projectActive && documents.isActive(EditorDocumentType.HUD_SCREEN);
        item.setDisabled(!available);
        item.check.setDisabled(!available);
    }

    static void refreshLayersAvailability(CheckBoxMenuItem item,
                                          EditorDocumentManager documents) {
        if (item == null) return;
        boolean hudActive = documents.isActive(EditorDocumentType.HUD_SCREEN);
        item.setDisabled(hudActive);
        item.check.setDisabled(hudActive);
    }

    private static void onClick(MenuItem item, Runnable action) {
        item.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                action.run();
            }
        });
    }

    private static void onClick(VisCheckBox item, Runnable action) {
        item.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                action.run();
            }
        });
    }

    private void saveProjectAs() {
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null || cfg.projectFileName == null || cfg.projectFileName.isBlank()) return;

        FileHandle currentFile = sceneService.getStudioProjectFile();
        FileHandle startDir = currentFile != null && currentFile.parent() != null
                ? currentFile.parent()
                : StudioFs.defaultUserProjectsRoot();

        FileChooser chooser = new StudioFileChooser(startDir, FileChooser.Mode.SAVE);
        chooser.setSelectionMode(FileChooser.SelectionMode.FILES);
        chooser.setMultiSelectionEnabled(false);
        chooser.setFavoriteFolderButtonVisible(true);
        chooser.setShowSelectionCheckboxes(true);

        final FileTypeFilter typeFilter = new FileTypeFilter(true);
        typeFilter.addRule("Pixscape Studio project (*.json)", "json");
        chooser.setFileTypeFilter(typeFilter);

        chooser.setListener(new StreamingFileChooserListener() {
            @Override
            public void selected(FileHandle file) {
                try {
                    FileHandle target = file;
                    if (!StudioFs.EXT_JSON.substring(1).equalsIgnoreCase(target.extension())) {
                        target = target.sibling(StudioFs.withExt(target.name(), StudioFs.EXT_JSON));
                    }
                    sceneService.saveProjectAs(target);
                    refreshRecentProjectsMenu();
                } catch (RuntimeException ex) {
                    Dialogs.showOKDialog(
                            app.getUiStage(),
                            "Save As failed",
                            PreviewLaunchSupport.userMessageFor(ex)
                    );
                }
            }
        });

        getTable().getStage().addActor(chooser.fadeIn());
    }

    private void openTmxImportChooser() {
        final TmxDestination target;
        try {
            target = sceneService.captureTmxDestination();
        } catch (IllegalStateException unavailable) {
            Dialogs.showOKDialog(app.getUiStage(), "Cannot import Tiled map", unavailable.getMessage());
            return;
        }

        FileChooser chooser = new StudioFileChooser(studioProjectDirectoryOrDefault(), FileChooser.Mode.OPEN);
        chooser.setSelectionMode(FileChooser.SelectionMode.FILES);
        chooser.setMultiSelectionEnabled(false);
        chooser.setFavoriteFolderButtonVisible(true);
        chooser.setShowSelectionCheckboxes(true);
        chooser.setPrefsName("tmx-import.json");

        final FileTypeFilter typeFilter = new FileTypeFilter(true);
        typeFilter.addRule("Tiled map (*.tmx)", "tmx");
        chooser.setFileTypeFilter(typeFilter);

        chooser.setListener(new StreamingFileChooserListener() {
            @Override
            public void selected(FileHandle file) {
                prepareTmxImport(file, null, target);
            }
        });

        app.getUiStage().addActor(chooser.fadeIn());
    }

    private FileHandle studioProjectDirectoryOrDefault() {
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg != null && cfg.projectDirectoryPath != null && !cfg.projectDirectoryPath.isBlank()) {
            return Gdx.files.absolute(cfg.projectDirectoryPath);
        }
        return StudioFs.defaultUserProjectsRoot();
    }

    private void prepareTmxImport(FileHandle file, FileHandle tiledProject, TmxDestination target) {
        if (file == null || file.isDirectory() || !"tmx".equalsIgnoreCase(file.extension())) {
            Dialogs.showOKDialog(
                    app.getUiStage(),
                    "Tiled map not selected",
                    "Choose a .tmx file to import."
            );
            return;
        }

        try {
            TmxImportUiSupport.TmxImportPreparation preparation = TmxImportUiSupport.prepare(file, tiledProject);
            if (tiledProject == null && preparation.diagnostics().stream().anyMatch(d -> d.code().equals("TMX_PROJECT_REQUIRED"))) {
                games.pixscape.studio.ui.importer.TiledProjectChooser.show(app.getUiStage(), file.parent(),
                        project -> prepareTmxImport(file, project, target));
                return;
            }
            if (!preparation.planResult().hasPlan() || preparation.hasBlockingDiagnostics()) {
                TmxImportMessageDialog.show(
                        app.getUiStage(),
                        "Tiled map cannot be imported",
                        TmxImportUiSupport.formatDiagnostics(preparation.diagnostics())
                );
                return;
            }

            new TmxImportDialog(
                    preparation, target.scene().getName(), target.layerName(),
                    mapName -> startTmxImport(preparation, mapName, target)
            ).show(app.getUiStage());
        } catch (RuntimeException ex) {
            Gdx.app.error("TopMenuBar", "TMX import preflight failed: " + file.path(), ex);
            Dialogs.showOKDialog(
                    app.getUiStage(),
                    "Tiled map import failed",
                    PreviewLaunchSupport.userMessageFor(ex)
            );
        }
    }

    private void startTmxImport(TmxImportUiSupport.TmxImportPreparation preparation,
                                String mapName, TmxDestination target) {
        try {
            sceneService.importTmxIntoLayerWithProgress(app.getUiStage(), target, preparation.plan(), mapName,
                    () -> Dialogs.showOKDialog(app.getUiStage(), "Tiled map imported",
                            TmxImportUiSupport.formatSuccessMessage(mapName, target.scene().getName(),
                                    target.layerName(), preparation.warningCount())),
                    failure -> showTmxImportFailure(preparation.tmxFile(), failure));
        } catch (RuntimeException ex) {
            showTmxImportFailure(preparation.tmxFile(), ex);
        }
    }

    private void showTmxImportFailure(FileHandle file, Throwable failure) {
        Gdx.app.error("TopMenuBar", "TMX import failed: " + file.path(), failure);
        Dialogs.showOKDialog(
                app.getUiStage(),
                "Tiled map import failed",
                PreviewLaunchSupport.userMessageFor(failure)
        );
    }

    private void openProjectWithProgress(FileHandle file, String flow) {
        sceneService.openProjectWithProgress(file, flow, () -> {
            refreshRecentProjectsMenu();
            beginProject();
        }, failure -> {
            refreshRecentProjectsMenu();
            onStart();
            Gdx.app.error("TopMenuBar", "Project open failed: " + file, failure.cause());
            Dialogs.showOKDialog(app.getUiStage(), "Project not loaded", failure.message());
        });
    }

    private void openRecentProject(String path) {
        FileHandle projectFile = Gdx.files.absolute(path);
        if (!projectFile.exists() || projectFile.isDirectory()) {
            recentProjectsService.removeRecentProject(path);
            refreshRecentProjectsMenu();
            Dialogs.showOKDialog(
                    app.getUiStage(),
                    "Project not found",
                    "This recent project no longer exists:\n" + path
            );
            return;
        }

        runWithSaveIfDirty(() -> openProjectWithProgress(projectFile, "open recent project"));
    }

    private void refreshRecentProjectsMenu() {
        recentProjectsMenu.clearChildren();

        List<String> projects = recentProjectsService.getRecentProjects();
        if (projects.isEmpty()) {
            MenuItem none = new MenuItem("No recent projects");
            none.setDisabled(true);
            recentProjectsMenu.addItem(none);
        } else {
            for (int i = 0; i < projects.size(); i++) {
                String path = projects.get(i);
                MenuItem item = new MenuItem((i + 1) + ". " + fileNameForRecentProject(path));
                onClick(item, () -> openRecentProject(path));
                recentProjectsMenu.addItem(item);
            }
        }

        recentProjectsMenu.addSeparator();
        MenuItem clear = new MenuItem("Clear Recent Projects");
        clear.setDisabled(projects.isEmpty());
        onClick(clear, () -> {
            recentProjectsService.clearRecentProjects();
            refreshRecentProjectsMenu();
        });
        recentProjectsMenu.addItem(clear);
    }

    private static String fileNameForRecentProject(String path) {
        if (path == null || path.isBlank()) return "Untitled project";
        return Gdx.files.absolute(path).name();
    }

    public FileChooser getChooser() {
        FileHandle startDir = StudioFs.defaultUserProjectsRoot();
        if (!startDir.exists()) {
            startDir.mkdirs();
        }
        final FileChooser chooser = new StudioFileChooser(startDir, FileChooser.Mode.OPEN);
        chooser.setSelectionMode(FileChooser.SelectionMode.FILES_AND_DIRECTORIES);
        chooser.setMultiSelectionEnabled(false);
        chooser.setFavoriteFolderButtonVisible(true);
        chooser.setShowSelectionCheckboxes(true);
        final FileTypeFilter typeFilter = new FileTypeFilter(true);
        typeFilter.addRule("Text files (*.json)", "json");
        chooser.setFileTypeFilter(typeFilter);
        return chooser;
    }

    private void onHandleShadersClicked() {
        ShaderManagerDialog dialog = new ShaderManagerDialog(app);
        app.getUiStage().addActor(dialog.fadeIn());
    }


}
