package games.pixscape.studio.ui.property;

import com.badlogic.gdx.files.FileHandle;
import com.kotcrab.vis.ui.widget.VisLabel;
import games.pixscape.runtime.property.PropertySet;
import games.pixscape.studio.asset.*;
import games.pixscape.studio.io.TileCatalogWriteException;
import games.pixscape.studio.service.tiled.TileCatalogEditRejectedException;
import games.pixscape.studio.ui.widget.VisUiTestBootstrap;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class TileAssetPropertiesTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @BeforeClass
    public static void load() {
        VisUiTestBootstrap.loadSkin();
    }

    @AfterClass
    public static void unload() {
        VisUiTestBootstrap.unloadSkin();
    }

    @Test
    public void inspectionIsReadOnlyAndAssetHistorySurvivesSelectionButNotProjectReplacement() throws Exception {
        AssetMetaDatabase db = new AssetMetaDatabase();
        TileAssetMeta first = tile(db, "first", 7);
        TileAssetMeta second = tile(db, "second", 7);
        AtomicReference<AssetMetaDatabase> project = new AtomicReference<>(db);
        FileHandle file = new FileHandle(temp.newFolder("assets")).child("assets.json");
        AtomicInteger published = new AtomicInteger();
        TileAssetProperties inspector = new TileAssetProperties(project::get, () -> file, ignored -> published.incrementAndGet(), ignored -> null);
        String snapshot = db.toSnapshotJson();
        inspector.select(first.id());
        assertFalse(inspector.isEditing());
        assertEquals("7", text(inspector, "tileAssetName"));
        assertEquals(Integer.toString(first.id()), text(inspector, "tileAssetId"));
        assertEquals("first", text(inspector, "tileTileset"));
        assertEquals(Integer.toString(first.tilesetId), text(inspector, "tileTilesetId"));
        assertEquals("7", text(inspector, "tileLocalId"));
        assertEquals(snapshot, db.toSnapshotJson());
        assertFalse(file.exists());
        inspector.apply(first.id(), new PropertySet().putInt("cost", 4));
        assertTrue(inspector.isEditing());
        inspector.select(second.id());
        assertFalse(inspector.isEditing());
        assertEquals("second", text(inspector, "tileTileset"));
        assertTrue(inspector.canUndo());
        assertTrue(inspector.undo());
        assertFalse(first.properties.contains("cost"));
        inspector.apply(second.id(), second.properties.copy());
        assertFalse(inspector.isEditing());
        assertTrue(inspector.canRedo());
        assertTrue(inspector.redo());
        assertEquals(4, first.properties.getInt("cost", 0));
        assertTrue(second.properties.isEmpty());
        assertEquals(3, published.get());
        inspector.apply(first.id(), first.properties.copy());
        assertEquals(3, published.get()); // No-op does not write or publish.
        project.set(new AssetMetaDatabase());
        assertFalse(inspector.canUndo());
        inspector.select(first.id());
        assertFalse(inspector.canRedo());
        assertEquals("Unavailable", text(inspector, "tileAssetId"));
    }

    @Test
    public void localZeroIsValidAndMissingMetadataDoesNotRetainIds() {
        var db = new AssetMetaDatabase();
        TileAssetMeta tile = tile(db, "water", 0);
        var inspector = new TileAssetProperties(() -> db, () -> null, ignored -> fail(), ignored -> null);
        inspector.select(tile.id());
        assertEquals("0", text(inspector, "tileLocalId"));
        tile.tilesetId = -1;
        tile.sheetIndex = -1;
        inspector.select(tile.id());
        assertEquals("Unavailable", text(inspector, "tileTileset"));
        assertEquals("Unavailable", text(inspector, "tileTilesetId"));
        assertEquals("Not assigned", text(inspector, "tileLocalId"));
    }

    private static String text(TileAssetProperties inspector, String name) {
        return inspector.<VisLabel>findActor(name).getText().toString();
    }

    @Test
    public void failedAssetSaveLeavesContentHistoryAndPublishedMetadataUnchanged() throws Exception {
        AssetMetaDatabase db = new AssetMetaDatabase();
        TileAssetMeta tile = tile(db, "first", 1);
        FileHandle regularFile = new FileHandle(temp.newFile("not-a-directory"));
        AtomicInteger published = new AtomicInteger();
        TileAssetProperties inspector = new TileAssetProperties(() -> db,
                () -> regularFile.child("assets.json"), ignored -> published.incrementAndGet(), ignored -> null);
        inspector.select(tile.id());
        assertThrows(RuntimeException.class, () -> inspector.apply(tile.id(), new PropertySet().putInt("cost", 4)));
        assertTrue(tile.properties.isEmpty());
        assertFalse(inspector.isEditing());
        assertFalse(inspector.canUndo());
        assertEquals(0, published.get());
    }

    @Test
    public void failedHistoryWriteKeepsTheCommandAvailableForRetry() throws Exception {
        var db = new AssetMetaDatabase();
        var tile = tile(db, "grass", 0);
        FileHandle file = new FileHandle(temp.newFolder("catalog")).child("assets.json");
        FileHandle blocked = new FileHandle(temp.newFile("blocked")).child("assets.json");
        var target = new AtomicReference<>(file);
        var inspector = new TileAssetProperties(() -> db, target::get, ignored -> {}, ignored -> null);
        inspector.select(tile.id());
        inspector.apply(tile.id(), new PropertySet().putInt("cost", 5));
        byte[] committed = file.readBytes();
        target.set(blocked);
        assertThrows(TileCatalogWriteException.class, inspector::undo);
        assertTrue(inspector.canUndo());
        assertFalse(inspector.canRedo());
        assertEquals(5, tile.properties.getInt("cost", 0));
        assertArrayEquals(committed, file.readBytes());
        target.set(file);
        assertTrue(inspector.undo());
        byte[] undone = file.readBytes();
        target.set(blocked);
        assertThrows(TileCatalogWriteException.class, inspector::redo);
        assertTrue(inspector.canRedo());
        assertFalse(inspector.canUndo());
        assertTrue(tile.properties.isEmpty());
        assertArrayEquals(undone, file.readBytes());
        target.set(file);
        assertTrue(inspector.redo());
        assertArrayEquals(committed, file.readBytes());
    }

    @Test
    public void deletedTileRejectsItsOldCommandWithoutLosingRedo() throws Exception {
        var db = new AssetMetaDatabase();
        var old = tile(db, "old", 0);
        var current = tile(db, "current", 0);
        FileHandle file = new FileHandle(temp.newFolder("removed")).child("assets.json");
        var inspector = new TileAssetProperties(() -> db, () -> file, ignored -> {}, ignored -> null);
        inspector.select(old.id());
        inspector.apply(old.id(), new PropertySet().putInt("cost", 5));
        db.removeByLogicalPath(old.logicalPath());
        db.removeByLogicalPath("tiles/old");
        inspector.select(current.id());
        inspector.apply(current.id(), new PropertySet().putInt("cost", 6));
        assertTrue(inspector.undo());
        byte[] before = file.readBytes();
        assertThrows(TileCatalogEditRejectedException.class, inspector::undo);
        assertArrayEquals(before, file.readBytes());
        assertTrue(inspector.redo());
        assertEquals(6, current.properties.getInt("cost", 0));
    }

    private static TileAssetMeta tile(AssetMetaDatabase db, String name, int localId) {
        var set = db.registerIfAbsent(AssetType.TILESET, "tiles/" + name, null, AssetMeta.AssetScope.USER);
        TileAssetMeta tile = (TileAssetMeta) db.registerIfAbsent(AssetType.TILE, "tiles/" + name + "/" + localId, null, AssetMeta.AssetScope.USER);
        tile.tilesetId = set.id();
        tile.sheetIndex = localId;
        return tile;
    }
}
