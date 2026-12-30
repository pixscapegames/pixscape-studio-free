package games.pixscape.studio.ui.property;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureRegion;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.Stage;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.scenes.scene2d.utils.ClickListener;
import com.badlogic.gdx.scenes.scene2d.utils.TextureRegionDrawable;
import com.badlogic.gdx.utils.Scaling;
import com.kotcrab.vis.ui.widget.*;
import games.pixscape.runtime.property.PropertySet;
import games.pixscape.studio.asset.AssetDisplayInfo;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.asset.TilesetAssetMeta;
import games.pixscape.studio.document.HistoryActions;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.EditTilePropertiesCommand;
import games.pixscape.studio.service.asset.StudioAssetVisual;
import games.pixscape.studio.ui.property.entityproperties.EditPropertiesDialog;

import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/**
 * Inspector for one shared tile definition; history belongs to the asset catalog, not a scene.
 */
public final class TileAssetProperties extends VisTable implements HistoryActions {
    private final Supplier<AssetMetaDatabase> databaseSource;
    private final Supplier<FileHandle> assetsFile;
    private final Consumer<AssetMetaDatabase> publisher;
    private final IntFunction<StudioAssetVisual> previewSource;
    private final VisImage preview = new VisImage();
    private AssetMetaDatabase database;
    private final HistoryManager history = new HistoryManager(128);
    private int assetId = -1;
    private boolean editing;
    private final VisLabel name = new VisLabel();
    private final VisLabel asset = new VisLabel();
    private final VisLabel tileset = new VisLabel();
    private final VisLabel tilesetId = new VisLabel();
    private final VisLabel localId = new VisLabel();
    private PopupMenu copyMenu;
    private final VisLabel summary = new VisLabel();
    // Opens a copy-based property dialog; no ECS-bound button is appropriate for an asset.
    private final VisTextButton edit = new VisTextButton("Edit properties…");

    public TileAssetProperties(Supplier<AssetMetaDatabase> databaseSource, Supplier<FileHandle> assetsFile,
                               Consumer<AssetMetaDatabase> publisher, IntFunction<StudioAssetVisual> previewSource) {
        super(true);
        this.databaseSource = databaseSource;
        this.assetsFile = assetsFile;
        this.publisher = publisher;
        this.previewSource = previewSource;
        top().left();
        name.setName("tileAssetName");
        asset.setName("tileAssetId");
        tilesetId.setName("tileTilesetId");
        localId.setName("tileLocalId");
        tileset.setName("tileTileset");
        summary.setName("tileCustomPropertiesSummary");
        edit.setName("editTileCustomProperties");
        add(new VisLabel("TILE")).colspan(2).center().row();
        preview.setName("tileAssetPreview");
        preview.setScaling(Scaling.fit);
        add(preview).colspan(2).size(160).center().row();
        addMetadata("Name", name);
        addIdentifier("Asset ID", asset, TileAssetMeta::id);
        addMetadata("Tileset", tileset);
        addIdentifier("Tileset ID", tilesetId, tile -> owner(tile) == null ? -1 : tile.tilesetId);
        addIdentifier("Local Tile ID", localId, tile -> tile.sheetIndex);
        addSeparator().colspan(2).growX().padTop(8).row();
        add(new VisLabel("Custom properties")).colspan(2).left().row();
        add(summary).colspan(2).left().row();
        add(edit).colspan(2).left().row();
        edit.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                TileAssetMeta selected = tile();
                if (selected == null) return;
                int target = assetId;
                AssetMetaDatabase targetDatabase = database;
                new EditPropertiesDialog("Tile custom properties", selected.properties, after -> {
                    if (databaseSource.get() != targetDatabase)
                        throw new IllegalStateException("The asset project has changed.");
                    apply(target, after);
                }, true).show(getStage());
            }
        });
        history.setListener((undoSize, redoSize, undoLabel, redoLabel, dirty) -> refresh());
    }

    private void addMetadata(String title, VisLabel value) {
        add(new VisLabel(title)).left().top();
        value.setWrap(true);
        add(value).minWidth(0).growX().left().row();
    }

    private void addIdentifier(String title, VisLabel label, ToIntFunction<TileAssetMeta> identifier) {
        addMetadata(title, label);
        label.addListener(new ClickListener(Input.Buttons.RIGHT) {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                if (event.isTouchFocusCancel() || getStage() == null) {
                    return;
                }
                closeCopyMenu();
                var selected = tile();
                int value = selected == null ? -1 : identifier.applyAsInt(selected);
                var menu = new PopupMenu();
                copyMenu = menu;
                String text = Integer.toString(value);
                var copy = new MenuItem("Copy " + title);
                copy.setDisabled(value < 0 || !text.contentEquals(label.getText()));
                copy.addListener(new ChangeListener() {
                    @Override
                    public void changed(ChangeEvent event, Actor actor) {
                        if (copyMenu == menu && !copy.isDisabled() && tile() == selected
                                && identifier.applyAsInt(selected) == value) {
                            Gdx.app.getClipboard().setContents(text);
                        }
                    }
                });
                menu.addItem(copy);
                menu.showMenu(getStage(), event.getStageX(), event.getStageY());
            }
        });
    }

    private void closeCopyMenu() {
        if (copyMenu != null) {
            copyMenu.remove();
            copyMenu = null;
        }
    }

    @Override
    protected void setStage(Stage stage) {
        if (stage == null) {
            closeCopyMenu();
        }
        super.setStage(stage);
    }

    public void select(int assetId) {
        AssetMetaDatabase next = databaseSource.get();
        if (database != next) {
            editing = false;
            database = next;
            history.clear();
        }
        if (this.assetId != assetId) {
            finishEditing();
        }
        this.assetId = assetId;
        refresh();
    }

    void clearProject() {
        editing = false;
        database = null;
        assetId = -1;
        history.clear();
        refresh();
    }

    void apply(int target, PropertySet after) {
        var command = new EditTilePropertiesCommand(database, target, after, assetsFile, publisher);
        history.execute(command);
        if (history.undoHead() == command) {
            editing = true;
        }
    }

    boolean isEditing() {
        return editing;
    }

    void finishEditing() {
        editing = false;
    }

    public boolean canUndo() {
        return database == databaseSource.get() && history.canUndo();
    }

    public boolean canRedo() {
        return database == databaseSource.get() && history.canRedo();
    }

    public boolean undo() {
        if (!canUndo()) return false;
        history.undo();
        return true;
    }

    public boolean redo() {
        if (!canRedo()) return false;
        history.redo();
        return true;
    }

    private TileAssetMeta tile() {
        return database != null && database == databaseSource.get()
                && database.findById(assetId) instanceof TileAssetMeta tile ? tile : null;
    }

    private TilesetAssetMeta owner(TileAssetMeta tile) {
        return tile != null && database.findById(tile.tilesetId) instanceof TilesetAssetMeta set ? set : null;
    }

    private void refresh() {
        closeCopyMenu();
        TileAssetMeta tile = tile();
        TilesetAssetMeta owner = owner(tile);
        StudioAssetVisual visual = tile != null ? previewSource.apply(assetId) : null;
        // Borrow the exact tile region; the resolver retains ownership of the shared texture.
        preview.setDrawable(visual != null ? new TextureRegionDrawable(new TextureRegion(
                visual.texture(), visual.u1(), visual.v1(), visual.u2(), visual.v2())) : null);
        name.setText(tile != null ? AssetDisplayInfo.from(tile).displayName() : "Unavailable");
        asset.setText(tile != null ? Integer.toString(tile.id()) : "Unavailable");
        tileset.setText(owner != null ? AssetDisplayInfo.from(owner).displayName() : "Unavailable");
        tilesetId.setText(owner != null ? Integer.toString(owner.id()) : "Unavailable");
        localId.setText(tile != null && tile.sheetIndex >= 0 ? Integer.toString(tile.sheetIndex) : "Not assigned");
        int count = tile != null ? tile.properties.size() : 0;
        summary.setText(count + (count == 1 ? " property" : " properties"));
        edit.setDisabled(tile == null || owner == null);
    }
}
