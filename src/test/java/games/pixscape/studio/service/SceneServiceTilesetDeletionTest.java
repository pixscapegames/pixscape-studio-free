package games.pixscape.studio.service;

import com.badlogic.gdx.utils.Array;
import games.pixscape.studio.asset.*;
import org.junit.Test;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.io.AtomicDirectoryPublication;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class SceneServiceTilesetDeletionTest {

    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void reimportReportsTheBackupWhenAFilePreventsRestoringOriginals() throws Exception {
        org.junit.Assume.assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        var root = new FileHandle(temporary.newFolder());
        var live = root.child("Sol");
        live.child("tile").writeString("old", false);
        var candidate = AtomicDirectoryPublication.createCandidate(live);
        candidate.child("tile").writeString("new", false);
        var rejected = new IllegalStateException("Resource acceptance failed");
        java.nio.channels.FileChannel lock = null;
        try (var publication = AtomicDirectoryPublication.publish(candidate, live)) {
            lock = java.nio.channels.FileChannel.open(live.child("tile").file().toPath(),
                    java.nio.file.StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE);
            throw rejected;
        } catch (IllegalStateException failure) {
            var reported = SceneService.tilesetImportFailure(failure);
            assertSame(rejected, reported.getCause());
            assertEquals(1, rejected.getSuppressed().length);
            assertNotNull(rejected.getSuppressed()[0].getCause());
            var backup = root.list(f -> f.getName().startsWith(".backup-Sol-"))[0];
            assertEquals("old", backup.child("tile").readString());
            assertTrue(reported.getMessage().contains(rejected.getMessage()));
            assertTrue(reported.getMessage().contains("uncertain"));
            assertTrue(reported.getMessage().contains(backup.file().getAbsolutePath()));
        } finally {
            if (lock != null) {
                lock.close();
            }
        }
    }

    @Test
    public void findTileAnimationsUsingTileset_reportsAnimationsReferencingItsTiles() {
        AssetMetaDatabase assets = new AssetMetaDatabase();
        TilesetAssetMeta terrain = (TilesetAssetMeta) assets.registerIfAbsent(
                AssetType.TILESET, "tiles/terrain", "orig/tiles/terrain", AssetMeta.AssetScope.USER);
        TilesetAssetMeta props = (TilesetAssetMeta) assets.registerIfAbsent(
                AssetType.TILESET, "tiles/props", "orig/tiles/props", AssetMeta.AssetScope.USER);
        TileAssetMeta terrainTile = (TileAssetMeta) assets.registerIfAbsent(
                AssetType.TILE, "tiles/terrain/grass", "orig/tiles/terrain/grass.png", AssetMeta.AssetScope.USER);
        terrainTile.tilesetId = terrain.id();
        TileAssetMeta propsTile = (TileAssetMeta) assets.registerIfAbsent(
                AssetType.TILE, "tiles/props/crate", "orig/tiles/props/crate.png", AssetMeta.AssetScope.USER);
        propsTile.tilesetId = props.id();

        TileAnimationsMetaDatabase animations = new TileAnimationsMetaDatabase();
        animations.animations.add(animation("terrain_wave", terrainTile.id()));
        animations.animations.add(animation("props_idle", propsTile.id()));

        Array<String> names = SceneService.findTileAnimationsUsingTileset(assets, animations, terrain.id());

        assertEquals(1, names.size);
        assertEquals("terrain_wave", names.first());
    }

    private static TileAnimationProjectDefData animation(String name, int frameAssetId) {
        TileAnimationProjectDefData animation = new TileAnimationProjectDefData();
        animation.id = frameAssetId + 1000;
        animation.name = name;
        animation.frameAssetIds = new int[]{frameAssetId};
        animation.frameDurationsMs = new int[]{100};
        return animation;
    }
}
