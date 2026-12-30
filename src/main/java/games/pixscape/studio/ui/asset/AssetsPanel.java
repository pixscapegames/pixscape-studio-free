package games.pixscape.studio.ui.asset;

import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.kotcrab.vis.ui.widget.*;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.hud.HudScreenAssetAuthoringService;
import games.pixscape.studio.ui.config.CommonLayout;
import games.pixscape.studio.ui.docking.DockablePanel;
import games.pixscape.studio.ui.main.StudioApplicationAdapter;
import games.pixscape.studio.ui.modal.StudioDialog;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

public final class AssetsPanel extends DockablePanel {

    private boolean reloadingAssetSelection;
    private final FolderTreeView treeView;
    private final AssetsThumbsView thumbsView;
    private final RuntimeAvailabilityPanel runtimeAvailabilityPanel;
    private final VisTextButton importButton;
    private final StudioApplicationAdapter app;
    private final HudScreenAssetAuthoringService hudScreenAuthoringService =
            new HudScreenAssetAuthoringService();
    private final List<Consumer<AssetNode>> assetSelectionListeners = new ArrayList<>();

    public AssetsPanel(StudioApplicationAdapter app) {
        super("Assets");
        this.app = app;
        treeView = new FolderTreeView(app);
        treeView.setNewHudScreenListener(this::showCreateHudScreenDialog);

        thumbsView = new AssetsThumbsView(app);
        importButton = createImportButton();
        importButton.setVisible(false);
        thumbsView.addHeaderLeftAction(importButton);

        runtimeAvailabilityPanel = new RuntimeAvailabilityPanel(app);
        thumbsView.setCreateTiledAnimationListener(this::showCreateTiledAnimationDialog);
        thumbsView.setOpenListener(node -> {
            if (node.kind == AssetNode.Kind.TILED_ANIMATION) {
                app.editTileAnimation(node.tileAnimationId);
            } else if (node.kind == AssetNode.Kind.ANIMATION) {
                AnimationAssetClipsEditor.show(app, node.assetId, getStage());
            } else if (node.kind == AssetNode.Kind.HUD_SCREEN) {
                notifyAssetSelection(null);
                app.openHudScreen(node.path);
            } else if (node.kind == AssetNode.Kind.GAME_OBJECT) {
                app.openGameObject(node.path);
            }
        });

        thumbsView.setTileSelectionListener(node -> {
            notifyAssetSelection(node);
            if (node == null || app.getCanvas().getAttachedSceneContext() == null) {
                return;
            }
            var tiledPaintService = app.getCanvas().getTiledPaintService();
            if (node.kind == AssetNode.Kind.TILED_ANIMATION) {
                tiledPaintService.setActiveTileAssetId(node.tileAnimationId);
                return;
            }

            int tileAssetId = tileAssetIdForSelection(node);
            if (tileAssetId > 0) {
                tiledPaintService.setActiveTileAssetId(tileAssetId);
            }
        });

        thumbsView.setTiledAnimationDeleteListener(this::showDeleteTiledAnimationDialog);
        // selection binding
        treeView.setSelectionListener(node -> {
            if (reloadingAssetSelection) return;
            thumbsView.showForNode(node);
            notifyAssetSelection(null);
        });

        buildLayout();
    }

    static int tileAssetIdForSelection(AssetNode node) {
        return isTileImage(node) ? node.assetId : -1;
    }

    static boolean isTileImage(AssetNode node) {
        return node != null && node.root == AssetNode.Root.TILES && node.kind == AssetNode.Kind.IMAGE;
    }

    public AssetNode getSelectedAssetNode() {
        return selectedAssetNode(thumbsView);
    }

    static AssetNode selectedAssetNode(AssetsThumbsView thumbsView) {
        return thumbsView != null ? thumbsView.getSelectedNode() : null;
    }

    private void buildLayout() {
        AssetBrowserPanel projectAssetsBrowser = new AssetBrowserPanel("Project", treeView, thumbsView);
        VisSplitPane browserSplit = new VisSplitPane(
                projectAssetsBrowser,
                runtimeAvailabilityPanel,
                false
        );
        browserSplit.setSplitAmount(0.65f);

        add(browserSplit).grow();
    }

    public void dispose() {
        thumbsView.clear();
        runtimeAvailabilityPanel.dispose();
    }

    public void reloadFromProject(ProjectConfig cfg) {
        games.pixscape.studio.service.StartupDiagnostics.count(cfg != null && cfg.projectFileName != null
                ? "asset-browser-rebuild" : "asset-browser-clear");
        long diagnosticStarted = games.pixscape.studio.service.StartupDiagnostics.start();
        if (cfg == null || cfg.projectFileName == null || cfg.projectFileName.isBlank()) {
            thumbsView.clear();
            treeView.reloadFromProject(null);
            runtimeAvailabilityPanel.refreshForCurrentScene();
            importButton.setVisible(false);
            notifyAssetSelection(null);
            AssetPreviewCache.clear();
            return;
        }
        boolean sameProject = treeView.isShowingProject(cfg);
        AssetNode selected = sameProject ? thumbsView.getSelectedNode() : null;
        AssetNode folder = sameProject ? treeView.getSelectedFolder() : null;
        // Rebuilding browser state is not an explicit Inspector selection.
        reloadingAssetSelection = true;
        try {
            reloadBrowser(cfg, folder);
            if (selected != null) thumbsView.restoreAssetSelection(selected);
        } finally {
            reloadingAssetSelection = false;
        }
        if (app != null) app.reloadAssetInspection();
        games.pixscape.studio.service.StartupDiagnostics.record("asset-browser", diagnosticStarted);

    }

    private void reloadBrowser(ProjectConfig cfg, AssetNode selected) {
        importButton.setVisible(cfg != null && cfg.getCurrentSceneName() != null);

        AssetPreviewCache.clear();
        thumbsView.clear();
        treeView.reloadFromProject(cfg);
        runtimeAvailabilityPanel.refreshForCurrentScene();

        if (selected != null) {
            treeView.selectFolder(selected);
        }

        AssetNode current = treeView.getSelectedFolder();
        if (current != null) {
            thumbsView.showForNode(current);
        }
    }

    private VisTextButton createImportButton() {
        VisTextButton button = new VisTextButton("Import…");
        button.setColor(CommonLayout.BUTTON_COLOR);
        button.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                new ImportDialog(
                        app,
                        items -> app.getSceneService().importAssets(items),
                        (directory, profileSettings) -> app.getSceneService().importTilesetDirectory(directory, profileSettings)
                ).show(getStage());
            }
        });
        return button;
    }

    private void showCreateTiledAnimationDialog() {
        VisTextField nameField = new VisTextField();
        nameField.setMessageText("Animation name");

        VisDialog dialog = new StudioDialog("New tiled animation") {
            @Override
            protected void result(Object object) {
                if (!Boolean.TRUE.equals(object)) {
                    return;
                }

                String name = nameField.getText() != null ? nameField.getText().trim() : "";
                if (name.isEmpty()) {
                    showSimpleErrorDialog("Animation name cannot be empty.");
                    return;
                }

                try {
                    int tileAnimationId = app.getSceneService().createEmptyTileAnimation(name);

                    ProjectConfig cfg = ProjectConfig.getInstance();

                    treeView.reloadFromProject(cfg);
                    selectTiledAnimationById(tileAnimationId);

                    app.inspectTileAnimation(tileAnimationId);
                } catch (IllegalArgumentException | IllegalStateException ex) {
                    showSimpleErrorDialog(ex.getMessage());
                }
            }
        };

        dialog.getContentTable().add(new VisLabel("Animation name")).left().row();
        dialog.getContentTable().add(nameField).width(280f).growX().row();

        dialog.button("Create", true);
        dialog.button("Cancel", false);
        dialog.setModal(true);
        dialog.setResizable(false);
        dialog.pack();
        dialog.show(getStage());

        if (getStage() != null) {
            getStage().setKeyboardFocus(nameField);
        }
    }

    public void addAssetSelectionListener(Consumer<AssetNode> listener) {
        assetSelectionListeners.add(java.util.Objects.requireNonNull(listener, "listener"));
    }

    private void notifyAssetSelection(AssetNode node) {
        for (Consumer<AssetNode> listener : List.copyOf(assetSelectionListeners)) {
            listener.accept(node);
        }
    }

    public void hudScreenCreated(String name) {
        thumbsView.hudScreenCreated(name);
    }

    private void showCreateHudScreenDialog() {
        VisTextField nameField = new VisTextField();
        nameField.setMessageText("Screen name");

        VisDialog dialog = new StudioDialog("New HUD Screen") {
            @Override
            protected void result(Object object) {
                if (!Boolean.TRUE.equals(object)) return;
                try {
                    ProjectConfig cfg = ProjectConfig.getInstance();
                    String screenId = hudScreenAuthoringService.create(
                            StudioFs.requireStudioProjectDir(cfg), nameField.getText(),
                            app.getEditorDocumentManager().documents());

                    treeView.reloadFromProject(cfg);
                    AssetNode hudRoot = new AssetNode(
                            AssetNode.Kind.FOLDER, AssetNode.Root.HUD, "", "HUD Screens", null);
                    treeView.selectFolder(hudRoot);
                    thumbsView.selectHudScreen(screenId);
                } catch (IllegalArgumentException | IllegalStateException failure) {
                    showSimpleErrorDialog(failure.getMessage());
                }
            }
        };

        dialog.getContentTable().add(new VisLabel("Name")).left();
        dialog.getContentTable().add(nameField).width(280f).growX().row();
        dialog.button("Create", true);
        dialog.button("Cancel", false);
        dialog.setModal(true);
        dialog.setResizable(false);
        dialog.pack();
        dialog.show(getStage());
        if (getStage() != null) getStage().setKeyboardFocus(nameField);
    }

    private void showSimpleErrorDialog(String message) {
        VisDialog dialog = new StudioDialog("Assets");
        dialog.text(message != null && !message.isBlank()
                ? message
                : "The requested asset operation could not be completed.");
        dialog.button("OK");
        dialog.setModal(true);
        dialog.setResizable(false);
        dialog.pack();

        if (getStage() != null) {
            dialog.show(getStage());
        }
    }

    private void showDeleteTiledAnimationDialog(int tileAnimationId, String name) {
        VisDialog dialog = new StudioDialog("Delete tiled animation") {
            @Override
            protected void result(Object object) {
                if (!Boolean.TRUE.equals(object)) {
                    return;
                }

                try {
                    app.getSceneService().deleteTileAnimation(tileAnimationId);
                } catch (IllegalArgumentException | IllegalStateException ex) {
                    showSimpleErrorDialog(ex.getMessage());
                }
            }
        };

        String displayName = name != null && !name.isBlank()
                ? name
                : ("Animation " + tileAnimationId);
        dialog.text(
                "Delete tiled animation \"" + displayName + "\"?\n\n"
                        + "This action cannot be undone."
        );
        dialog.button("Delete", true);
        dialog.button("Cancel", false);
        dialog.setModal(true);
        dialog.setResizable(false);
        dialog.pack();

        if (getStage() != null) {
            dialog.show(getStage());
        }
    }

    public void selectTiledAnimationById(int tileAnimationId) {
        if (tileAnimationId <= 0) {
            return;
        }

        AssetNode target = new AssetNode(
                AssetNode.Kind.TILED_ANIMATIONS_FOLDER,
                AssetNode.Root.TILES,
                AssetNode.TILED_ANIMATIONS_NODE_PATH,
                "",
                null
        );
        treeView.selectFolder(target);
        thumbsView.selectTiledAnimation(tileAnimationId);
    }
}
