package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.headless.HeadlessApplication;
import com.badlogic.gdx.backends.headless.HeadlessApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.service.asset.TilesetAssetImportService.TilesetAtlasImportRequest;
import games.pixscape.studio.service.asset.TilesetAssetImportService.TilesetDirectoryImportRequest;
import games.pixscape.studio.service.asset.TilesetReimportService;
import org.junit.Test;

import java.nio.file.Files;
import java.util.*;

import static org.junit.Assert.*;

public class TilesetImportAtlasTransactionTest {
    private static FileHandle project() throws Exception {
        if (Gdx.app == null) new HeadlessApplication(new ApplicationAdapter() {
        }, new HeadlessApplicationConfiguration());
        return new FileHandle(Files.createTempDirectory("tileset-atlas-transaction").toFile());
    }

    @Test
    public void laterScenePackingFailureRestoresSourcesCatalogInputsAndWholePageSets() throws Exception {
        FileHandle project = project(), source = project.child("external/terrain"), tiles = project.child("orig/tiles");
        png(source.child("a.png"), 0xff0000ff);
        AssetMetaDatabase db = new AssetMetaDatabase();
        var importer = new TilesetReimportService(db);
        var req = new TilesetDirectoryImportRequest(source, tiles);
        int set = importer.apply(importer.prepareDirectory(req, -1, ids -> Map.of()),
                () -> db.save(project.child("assets.json"))).tilesetAssetId();
        String color = db.assetAt(1).sourceRelPath();
        byte[] original = project.child(color).readBytes();
        Set<String> tags = new LinkedHashSet<>(List.of("scene1", "scene2"));
        for (String tag : tags) {
            project.child("atlases/" + tag + ".atlas").writeString("old descriptor", false);
            project.child("atlases/" + tag + ".png").writeBytes(new byte[]{1, 2}, false);
            project.child("atlases/" + tag + "-2.png").writeBytes(new byte[]{3, 4}, false);
            project.child("atlases/input/" + tag + "/old.png").writeBytes(new byte[]{5, 6}, false);
            project.child("atlases/input/" + tag + "/.repack-required").writeString("", false);
        }
        png(source.child("a.png"), 0x00ff00ff);
        assertThrows(IllegalStateException.class, () -> importer.apply(importer.prepareDirectory(req, set, ids -> Map.of()),
                () -> AtlasStudioService.repackImportedScenes(
                        new ProjectConfig(), project, tags,
                        () -> fail("No resources may be accepted before every pack succeeds"),
                        (cfg, tag, root, output) -> {
                            output.child(tag + ".atlas").writeString("new descriptor", false);
                            output.child(tag + ".png").writeBytes(new byte[]{7}, false);
                            assertEquals("old descriptor", project.child("atlases/scene1.atlas").readString());
                            if (tag.equals("scene2")) throw new IllegalStateException("Injected second pack failure");
                            return null;
                        })));
        assertArrayEquals(original, project.child(color).readBytes());
        assertEquals(db.toSnapshotJson(), AssetMetaDatabase.load(project.child("assets.json")).toSnapshotJson());
        for (String tag : tags) {
            assertEquals("old descriptor", project.child("atlases/" + tag + ".atlas").readString());
            assertArrayEquals(new byte[]{3, 4}, project.child("atlases/" + tag + "-2.png").readBytes());
            assertArrayEquals(new byte[]{5, 6}, project.child("atlases/input/" + tag + "/old.png").readBytes());
            assertTrue(project.child("atlases/input/" + tag + "/.repack-required").exists());
        }
    }

    private static String descriptor(String page, String region) {
        return page + "\nsize:8,8\nformat:RGBA8888\nfilter:Nearest,Nearest\nrepeat:none\n"
                + region + "\nbounds:0,0,8,8\n";
    }

    @Test
    public void failedResourceAcceptanceRollsBackPublishedPageSetAndInputs() throws Exception {
        FileHandle project = project();
        var atlas = project.child("atlases");
        var tags = new LinkedHashSet<>(List.of("scene1", "scene2"));
        for (String tag : tags) {
            atlas.child(tag + ".atlas").writeString(descriptor(tag + "-2.png", "old"), false);
            atlas.child(tag + "-2.png").writeBytes(new byte[]{1}, false);
        }
        var normal = atlas.child("scene1.normals.atlas");
        normal.writeString(descriptor("scene1.normals.png", "old"), false);
        normal.sibling("scene1.normals.png").writeBytes(new byte[]{2}, false);
        var rejected = new IllegalStateException("Rejected resources");
        var failure = assertThrows(IllegalStateException.class, () -> AtlasStudioService.repackImportedScenes(
                new ProjectConfig(), project, tags, () -> {
                    for (String tag : tags) {
                        assertEquals(descriptor(tag + ".png", "new"), atlas.child(tag + ".atlas").readString());
                        assertArrayEquals(new byte[]{3}, atlas.child(tag + ".png").readBytes());
                        assertFalse(atlas.child(tag + "-2.png").exists());
                    }
                    assertFalse(normal.exists());
                    assertFalse(normal.sibling("scene1.normals.png").exists());
                    throw rejected;
                }, (cfg, tag, root, output) -> {
                    output.child(tag + ".atlas").writeString(descriptor(tag + ".png", "new"), false);
                    output.child(tag + ".png").writeBytes(new byte[]{3}, false);
                    return null;
                }));
        assertSame(rejected, failure);
        for (String tag : tags) {
            assertEquals(descriptor(tag + "-2.png", "old"), atlas.child(tag + ".atlas").readString());
            assertArrayEquals(new byte[]{1}, atlas.child(tag + "-2.png").readBytes());
            assertFalse(atlas.child(tag + ".png").exists());
            assertFalse(atlas.child("input/" + tag).exists());
            assertTrue(AtlasStudioService.isRepackRequired(project, tag));
        }
        assertEquals(descriptor("scene1.normals.png", "old"), normal.readString());
        assertArrayEquals(new byte[]{2}, normal.sibling("scene1.normals.png").readBytes());
    }

    @Test
    public void failedRestorationKeepsTheLockedBackupAndBothCauses() throws Exception {
        if (java.io.File.separatorChar != '\\') {
            return;
        }
        var project = project();
        var atlas = project.child("atlases");
        var cfg = new ProjectConfig();
        cfg.projectDirectoryPath = project.path();
        var inputs = new SceneAtlasInputService();
        var db = new AssetMetaDatabase();
        var source = project.child("orig/image.png");
        png(source, 0xff0000ff);
        inputs.select(project, "scene1", Set.of("orig/image.png"), db);
        SceneAtlasLoaderService.packSceneAtlas(cfg, "scene1", project, inputs);
        var original = atlas.child("scene1.png").readBytes();
        png(source, 0x00ff00ff);
        inputs.invalidate(project, "scene1", Set.of(java.nio.file.Path.of("orig/image.png")));
        inputs.select(project, "scene1", Set.of("orig/image.png"), db);
        var rejected = new IllegalStateException("Rejected resources");
        var locks = new ArrayList<java.nio.channels.FileChannel>();
        try {
            var failure = assertThrows(IllegalStateException.class, () -> AtlasStudioService.repackImportedScenes(
                    cfg, project, Set.of("scene1"), () -> {
                        var backup = atlas.list(file -> file.getName().startsWith(".backup-world-"))[0];
                        try {
                            locks.add(java.nio.channels.FileChannel.open(backup.child("scene1.png").file().toPath(),
                                    java.nio.file.StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE));
                        } catch (java.io.IOException error) {
                            throw new AssertionError(error);
                        }
                        throw rejected;
                    }, inputs, ignored -> {}, Runnable::run));
            assertSame(rejected, failure.getCause());
            assertEquals(1, rejected.getSuppressed().length);
            var backup = atlas.list(file -> file.getName().startsWith(".backup-world-"))[0];
            assertTrue(failure.getMessage(), failure.getMessage().contains(backup.file().getAbsolutePath()));
            assertTrue(failure.getMessage().contains("uncertain"));
            assertArrayEquals(original, backup.child("scene1.png").readBytes());
            assertTrue(AtlasStudioService.isRepackRequired(project, "scene1"));
            assertNull(inputs.installedPlan(project, "scene1"));
        } finally {
            for (var lock : locks) {
                lock.close();
            }
        }
    }

    @Test
    public void realColorPackingUpdatesPixelsAndExcludesNormalSources() throws Exception {
        FileHandle project = project();
        ProjectConfig cfg = new ProjectConfig();
        cfg.projectDirectoryPath = project.path();
        String color = "orig/tiles/terrain/0__a2.png";
        png(project.child(color), 0xff0000ff);
        png(project.child("orig/tiles/terrain/normals/2.png"), 0x123456ff);
        SceneAtlasInputService inputs = new SceneAtlasInputService();
        var db = new AssetMetaDatabase();
        inputs.select(project, "scene1", Set.of(color), db);
        SceneAtlasLoaderService.packSceneAtlas(cfg, "scene1", project, inputs);
        byte[] before = project.child("atlases/scene1.png").readBytes();
        inputs.invalidate(project, "scene1", Set.of(java.nio.file.Path.of(color)));
        png(project.child(color), 0x00ff00ff);
        project.child("atlases/input/scene1/.repack-required").writeString("", false);
        inputs.select(project, "scene1", Set.of(color), db);
        if (java.io.File.separatorChar == '\\') {
            var descriptor = project.child("atlases/scene1.atlas");
            var old = descriptor.readBytes();
            var plan = inputs.installedPlan(project, "scene1");
            // Refuse the page move after the descriptor has already been put aside.
            try (var lock = java.nio.channels.FileChannel.open(descriptor.sibling("scene1.png").file().toPath(),
                    java.nio.file.StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
                var failure = assertThrows(IllegalStateException.class, () ->
                        SceneAtlasLoaderService.packSceneAtlas(cfg, "scene1", project, inputs));
                assertTrue(failure.getCause() instanceof java.io.IOException);
                assertArrayEquals(old, descriptor.readBytes());
                assertArrayEquals(before, descriptor.sibling("scene1.png").readBytes());
                assertSame(plan, inputs.installedPlan(project, "scene1"));
                assertTrue(AtlasStudioService.isRepackRequired(project, "scene1"));
            }
        }
        SceneAtlasLoaderService.packSceneAtlas(cfg, "scene1", project, inputs);
        assertFalse(Arrays.equals(before, project.child("atlases/scene1.png").readBytes()));
        String descriptor = project.child("atlases/scene1.atlas").readString();
        assertTrue(descriptor.contains("0__a2"));
        assertFalse(descriptor.contains("normals/2"));
        assertFalse(project.child("atlases/input/scene1/.repack-required").exists());
    }

    @Test
    public void reimportUpdatesOnlyTheScenePageUsingTheChangedTile() throws Exception {
        var root = project();
        var source = root.child("external/terrain");
        var request = new TilesetDirectoryImportRequest(source, root.child("orig/tiles"));
        var db = new AssetMetaDatabase();
        var importer = new TilesetReimportService(db);
        var catalog = root.child("assets.json");
        AtlasRepackRecoveryIntegrationTest.largeTile(source.child("a.png"), 0xffff0000);
        AtlasRepackRecoveryIntegrationTest.largeTile(source.child("b.png"), 0xff00ff00);
        var imported = importer.apply(importer.prepareDirectory(request, -1, ids -> Map.of()),
                () -> db.save(catalog));
        var a = db.findById(imported.localTileAssetIds().get(0));
        var b = db.findById(imported.localTileAssetIds().get(1));
        var colors = Set.of(a.sourceRelPath(), b.sourceRelPath());
        var inputs = new SceneAtlasInputService();
        var cfg = new ProjectConfig();
        cfg.projectDirectoryPath = root.path();
        var atlas = root.child("atlases/scene1.atlas");
        assertFalse(atlas.exists());
        inputs.select(root, "scene1", colors, db);
        SceneAtlasLoaderService.packSceneAtlas(cfg, "scene1", root, inputs);
        assertEquals(2, inputs.installedPlan(root, "scene1").pages().size());
        String first = root.child(a.sourceRelPath()).nameWithoutExtension();
        String other = root.child(b.sourceRelPath()).nameWithoutExtension();
        assertEquals(0xffff0000, AtlasRepackRecoveryIntegrationTest.regionPixel(atlas, first));
        AtlasRepackRecoveryIntegrationTest.largeTile(source.child("a.png"), 0xff0000ff);
        assertTrue(source.child("b.png").delete());
        var plan = importer.prepareDirectory(request, imported.tilesetAssetId(), ids -> Map.of(b.id(), "in use"));
        assertTrue(plan.retained().containsKey(b.id()));
        inputs.invalidate(root, "scene1", Set.of(java.nio.file.Path.of(a.sourceRelPath())));
        importer.apply(plan, () -> {
            inputs.select(root, "scene1", colors, db);
            AtlasStudioService.repackImportedScenes(cfg, root, Set.of("scene1"), () -> db.save(catalog),
                    inputs, ignored -> {}, Runnable::run);
        });
        assertEquals(1, inputs.capture(root, "scene1").accepted().encoded());
        assertEquals(0xff0000ff, AtlasRepackRecoveryIntegrationTest.regionPixel(atlas, first));
        assertEquals(0xff00ff00, AtlasRepackRecoveryIntegrationTest.regionPixel(atlas, other));
        assertEquals(b.sourceRelPath(), AssetMetaDatabase.load(catalog).findById(b.id()).sourceRelPath());
    }

    @Test
    public void tilesMustFitWithBordersButTheirSourceSheetMayBeLargerThanAPage() throws Exception {
        var root = project();
        var db = new AssetMetaDatabase();
        var importer = new TilesetReimportService(db);
        var tiles = root.child("orig/tiles");
        var source = root.child("external/terrain");
        var request = new TilesetDirectoryImportRequest(source, tiles);
        int width = AtlasPackingService.WORLD.width() - 2;
        int height = AtlasPackingService.WORLD.height() - 2;
        var a = source.child("a.png");
        for (boolean horizontal : List.of(true, false)) {
            png(a, horizontal ? width + 1 : 8, horizontal ? 8 : height + 1, 0xff0000ff);
            var failure = assertThrows(IllegalArgumentException.class, () -> importer.importNew(request));
            assertTrue(failure.getMessage(), failure.getMessage().contains("including borders"));
            assertEquals(0, db.size());
            assertFalse(tiles.child("terrain").exists());
        }
        png(a, width, 8, 0xff0000ff);
        png(source.child("b.png"), 8, height, 0xff0000ff);
        assertEquals(2, importer.importNew(request).localTileAssetIds().size());
        var sheet = root.child("sheet.png");
        png(sheet, width * 2, 8, 0xff0000ff);
        var grid = importer.importNew(new TilesetAtlasImportRequest(sheet, tiles, width, 8, 0, 0));
        assertEquals(2, grid.localTileAssetIds().size());
        assertNotEquals(grid.localTileAssetIds().get(0), grid.localTileAssetIds().get(1));
        assertFalse(root.child("atlases").exists());
    }

    private static void png(FileHandle file, int color) {
        png(file, 8, 8, color);
    }

    private static void png(FileHandle file, int width, int height, int color) {
        file.parent().mkdirs();
        Pixmap p = new Pixmap(width, height, Pixmap.Format.RGBA8888);
        try {
            p.setBlending(Pixmap.Blending.None);
            p.setColor(color);
            p.fill();
            PixmapIO.writePNG(file, p);
        } finally {
            p.dispose();
        }
    }
}
