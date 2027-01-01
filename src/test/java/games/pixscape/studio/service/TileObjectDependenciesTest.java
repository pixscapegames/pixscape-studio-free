package games.pixscape.studio.service;

import com.artemis.Aspect;
import com.artemis.World;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonWriter;
import games.pixscape.runtime.component.TiledAnimationComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.engine.PixscapeEngine;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.gameobject.GameObjectAssetLoader;
import games.pixscape.runtime.helper.RuntimeFs;
import games.pixscape.runtime.loading.RuntimeProjectIO;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.studio.asset.TileAnimationProjectDefData;
import games.pixscape.studio.asset.TileAnimationsMetaDatabase;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.DeleteEntitiesCommandFactory;
import games.pixscape.studio.importer.tmx.TmxSceneImportServiceTest;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.io.TileAnimationsIO;
import games.pixscape.studio.service.atlas.SceneAtlasInputService;
import games.pixscape.studio.service.atlas.AtlasStudioService;
import games.pixscape.studio.service.atlas.SceneAtlasLoaderService;
import games.pixscape.studio.configuration.RuntimeExport;
import games.pixscape.runtime.service.NormalMapAtlas;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriter;
import javax.imageio.event.IIOWriteProgressListener;
import javax.imageio.spi.IIORegistry;
import javax.imageio.spi.ImageWriterSpi;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

public class TileObjectDependenciesTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();
    private final ProjectConfig previous = ProjectConfig.getInstance();
    private TileObjectProject p;

    @BeforeClass
    public static void start() {
        TmxSceneImportServiceTest.startGdx();
    }

    @AfterClass
    public static void stop() {
        TmxSceneImportServiceTest.stopGdx();
    }

    @Before
    public void create() throws Exception {
        p = new TileObjectProject(folder.getRoot());
    }

    @After
    public void restore() {
        ProjectConfig.setInstance(previous);
    }

    @Test
    public void availableModelAloneRequiresAndReusesItsTileNormal() throws Exception {
        p.importMap("Models", "0,0,0", "");
        p.clearDeclarations();
        var tile = p.tile(1);
        p.image("normal.png", 0x123456);
        tile.normalSourceRelPath = "normal.png";
        p.assets.save(p.dir.child(StudioFs.FILE_ASSETS_JSON));
        var model = new GameObjectAsset();
        model.rootSourceEntityId = 1;
        var root = new GameObjectAsset.GameObjectEntityData();
        root.sourceEntityId = 1;
        root.transform = new GameObjectAsset.TransformData();
        root.transform.scaleX = root.transform.scaleY = 1f;
        root.gameObject = new GameObjectAsset.GameObjectData();
        model.entities.add(root);
        var visual = new GameObjectAsset.GameObjectEntityData();
        visual.sourceEntityId = 2;
        visual.parentSourceEntityId = 1;
        visual.transform = new GameObjectAsset.TransformData();
        visual.transform.scaleX = visual.transform.scaleY = 1f;
        visual.assetRef = new GameObjectAsset.AssetRefData();
        visual.assetRef.assetId = tile.id();
        model.entities.add(visual);
        new GameObjectAssetLoader().save(StudioFs.requireGameObjectFile(p.cfg, "available"), model);
        p.scene().runtimeAvailability.gameObjectIds.add("gameobjects/available.gameobject");

        var inputs = new SceneAtlasInputService();
        String tag = p.cfg.canonicalSceneTagCurrent();
        String normal = NormalMapAtlas.PREFIX + tile.id();
        var world = p.openWorld();
        try {
            inputs.syncSceneAtlasInputForSave(p.cfg, world, p.assets, TileAnimationsIO.load(p.definitions));
        } finally {
            world.dispose();
        }
        SceneAtlasLoaderService.packSceneAtlas(p.cfg, tag, p.dir, inputs);
        Runnable export = () -> RuntimeExport.exportRuntime(p.cfg, p.dir, p.output, inputs);
        int first = encodes(export);
        assertEquals(0xff123456, exportedPixel(tag, normal));
        int second = encodes(export);
        assertEquals(0xff123456, exportedPixel(tag, normal));
        assertEquals(List.of(0, 0), List.of(first, second));

        p.image("normal.png", 0x654321);
        assertEquals(1, encodes(export));
        assertEquals(0xff654321, exportedPixel(tag, normal));
        inputs.syncNormals(p.dir, tag, p.assets, null);
        SceneAtlasLoaderService.packSceneAtlas(p.cfg, tag, p.dir, inputs);
        assertEquals(0, encodes(export));
        assertEquals(0xff654321, exportedPixel(tag, normal));
        assertTrue(p.dir.child("normal.png").delete());
        var failure = assertThrows(RuntimeException.class, export::run);
        assertTrue(failure.getMessage(), failure.getMessage().contains("Models") && failure.getMessage().contains("normal.png"));
        assertEquals(0xff654321, exportedPixel(tag, normal));

        // A newly available sprite is in the mirror but the installed descriptor still names the tile.
        var sprite = p.assets.registerIfAbsent(games.pixscape.studio.asset.AssetType.IMAGE, "images/hero",
                "orig/images/hero.png", games.pixscape.studio.asset.AssetMeta.AssetScope.USER);
        String image = "orig/images/hero__a" + sprite.id() + ".png";
        p.assets.updateSourceRelPath(sprite.id(), image);
        p.image(image, 0x334455);
        p.assets.save(p.dir.child(StudioFs.FILE_ASSETS_JSON));
        visual.assetRef.assetId = sprite.id();
        new GameObjectAssetLoader().save(StudioFs.requireGameObjectFile(p.cfg, "available"), model);
        assertTrue(inputs.ensureImageInInput(p.cfg, tag, image));
        var interrupted = assertThrows(RuntimeException.class, p::export);
        assertTrue(interrupted.getMessage(), interrupted.getMessage().contains("Models")
                && interrupted.getMessage().contains("sprite ID " + sprite.id()));
        assertEquals(0xff654321, exportedPixel(tag, normal));
        assertTrue(AtlasStudioService.isRepackRequired(p.dir, tag));
    }

    @Test
    public void publishedNormalsAreCopiedOnceAndIndependentChangesAreRebuilt() throws Exception {
        p.importMap("Test", "0,0,0", "", 2);
        var tile = p.tile(1);
        String tag = p.cfg.canonicalSceneTagCurrent();
        String normal = NormalMapAtlas.PREFIX + tile.id();
        var service = new AtlasStudioService(null);
        var inputs = service.inputService();
        try {
            p.image("normal.png", 0x123456);
            tile.normalSourceRelPath = "normal.png";
            p.assets.save(p.dir.child(StudioFs.FILE_ASSETS_JSON));
            inputs.syncNormals(p.dir, tag, p.assets, null);
            assertEquals(1, encodes(() -> SceneAtlasLoaderService.packSceneAtlas(p.cfg, tag, p.dir, inputs)));
            Runnable export = () -> RuntimeExport.exportRuntime(p.cfg, p.dir, p.output, inputs);
            assertEquals("The accepted page already contains the current normal", 0, encodes(export));
            assertEquals(0xff20f020, exportedPixel(tag, "1__a" + tile.id()));
            assertEquals(0xff123456, exportedPixel(tag, normal));

            p.image("normal.png", 0x654321);
            var blocked = p.dir.child("atlases/.tmp");
            blocked.writeString("Block candidate creation after normal sync", false);
            assertThrows(IllegalStateException.class, () -> service.prepareSceneNormals(p.dir, tag, null, p.assets));
            assertTrue(blocked.delete());
            SceneAtlasLoaderService.packSceneAtlas(p.cfg, tag, p.dir, inputs);
            assertEquals(1, encodes(export));
            assertEquals(0xff654321, exportedPixel(tag, normal));

            assertTrue(service.prepareSceneNormals(p.dir, tag, null, p.assets));
            assertEquals(1, encodes(export));
            assertEquals(0xff654321, exportedPixel(tag, normal));

            tile.normalSourceRelPath = null;
            p.assets.save(p.dir.child(StudioFs.FILE_ASSETS_JSON));
            service.prepareSceneNormals(p.dir, tag, null, p.assets);
            assertEquals(1, encodes(export));
            assertFalse(p.runtime.child("atlases/" + tag + ".atlas").readString().contains(normal));
            SceneAtlasLoaderService.packSceneAtlas(p.cfg, tag, p.dir, inputs);
            assertEquals(0, encodes(export));

            tile.normalSourceRelPath = "normal.png";
            p.assets.save(p.dir.child(StudioFs.FILE_ASSETS_JSON));
            service.prepareSceneNormals(p.dir, tag, null, p.assets);
            assertEquals(1, encodes(export));
            assertEquals(0xff654321, exportedPixel(tag, normal));
            assertTrue(p.dir.child("atlases/" + tag + ".atlas").delete());
            assertEquals("Deferred atlas", 1, encodes(export));
            assertEquals(0xff654321, exportedPixel(tag, normal));
            assertTrue(p.dir.child("normal.png").delete());
            assertThrows(RuntimeException.class, export::run);
            assertEquals(0xff654321, exportedPixel(tag, normal));
        } finally {
            service.disposeAsyncPack();
        }
    }

    @Test
    public void markedCellsWithoutDescriptorAreRebuiltPrivately() throws Exception {
        p.importMap("Cells", "2,0,0", "");
        String tag = p.cfg.canonicalSceneTagCurrent();
        var tile = p.tile(1);
        var service = new AtlasStudioService(null);
        try {
            SceneAtlasLoaderService.packSceneAtlas(p.cfg, tag, p.dir, service.inputService());
            service.markRepackRequired(p.dir, tag);
            assertTrue(p.dir.child("atlases/" + tag + ".atlas").delete());
            p.image(tile.sourceRelPath(), 0x552299);
            assertEquals(1, encodes(p::export));
            assertEquals(0xff552299, exportedPixel(tag, "1__a" + tile.id()));
            assertTrue(AtlasStudioService.isRepackRequired(p.dir, tag));
        } finally {
            service.disposeAsyncPack();
        }
    }

    @Test
    public void interruptedSharedReimportCannotDeliverTheOldColorOrAcknowledgeAnotherScene() throws Exception {
        p.importMap("Closed", "0,0,0", "", 2);
        String closed = p.cfg.canonicalSceneTagCurrent();
        p.importMap("Open", "0,0,0", "", 2);
        String open = p.cfg.canonicalSceneTagCurrent();
        var tile = p.tile(1);
        String color = "1__a" + tile.id();
        var before = new AtlasStudioService(null);
        try {
            for (String tag : List.of(open, closed)) {
                SceneAtlasLoaderService.packSceneAtlas(p.cfg, tag, p.dir, before.inputService());
                if (tag.equals(closed)) {
                    assertTrue(p.dir.child("atlases/input/" + tag).deleteDirectory());
                    var white = games.pixscape.studio.helper.InternalAssets.WHITE_PIXEL_REGION + ".png";
                    games.pixscape.studio.helper.InternalAssets.copyWhitePixelTo(p.dir.child("atlases/input/" + tag + "/" + white));
                    var cold = new SceneAtlasInputService();
                    assertFalse(cold.prepareImportedColorRefresh(p.cfg, p.dir, Set.of(tile.sourceRelPath())).contains(tag));
                } else {
                    before.markRepackRequired(p.dir, tag);
                }
                assertTrue(AtlasStudioService.isRepackRequired(p.dir, tag));
            }
            // Retry after a first interruption, while a previously accepted plan is still in memory.
            var inputs = before.inputService();
            assertTrue(inputs.prepareImportedColorRefresh(p.cfg, p.dir, Set.of(tile.sourceRelPath())).isEmpty());
            p.image(tile.sourceRelPath(), 0x552299);
            inputs.resumeInstalled(p.dir, open, null);
            p.image("extra.png", 0x123456);
            assertTrue(inputs.ensureImageInInput(p.cfg, open, "extra.png"));
            assertThrows(IllegalStateException.class, () -> SceneAtlasLoaderService.packSceneAtlas(p.cfg, open, p.dir, inputs));
            assertTrue(AtlasStudioService.isRepackRequired(p.dir, open));
        } finally {
            before.disposeAsyncPack();
        }
        var fresh = new SceneAtlasInputService();
        Runnable export = () -> RuntimeExport.exportRuntime(p.cfg, p.dir, p.output, fresh);
        assertEquals(2, encodes(export));
        for (String tag : List.of(open, closed)) {
            assertEquals(0xff552299, exportedPixel(tag, color));
            assertTrue(AtlasStudioService.isRepackRequired(p.dir, tag));
            assertFalse(AtlasStudioService.isRepackRequired(p.runtime, tag));
        }
        for (String tag : List.of(open, closed)) {
            p.cfg.setCurrentSceneByName(tag.equals(open) ? "Open" : "Closed");
            var world = p.openWorld();
            try {
                fresh.syncSceneAtlasInputForSave(p.cfg, world, p.assets, TileAnimationsIO.load(p.definitions));
            } finally {
                world.dispose();
            }
            SceneAtlasLoaderService.packSceneAtlas(p.cfg, tag, p.dir, fresh);
            assertFalse(AtlasStudioService.isRepackRequired(p.dir, tag));
            if (tag.equals(open)) {
                assertTrue(AtlasStudioService.isRepackRequired(p.dir, closed));
                assertEquals(1, encodes(export));
            }
        }
        assertEquals(0, encodes(export));
        assertEquals(0xff552299, exportedPixel(closed, color));
    }

    @Test
    public void normalReplacementAlsoAffectsClosedScenesSharingThatTile() throws Exception {
        p.importMap("Closed", "0,0,0", "", 2);
        String closed = p.cfg.canonicalSceneTagCurrent();
        p.importMap("Open", "0,0,0", "", 2);
        String open = p.cfg.canonicalSceneTagCurrent();
        var tile = p.tile(1);
        String normal = NormalMapAtlas.PREFIX + tile.id();
        p.image("normal.png", 0x123456);
        tile.normalSourceRelPath = "normal.png";
        p.assets.save(p.dir.child(StudioFs.FILE_ASSETS_JSON));
        var service = new AtlasStudioService(null);
        var inputs = service.inputService();
        try {
            Runnable export = () -> RuntimeExport.exportRuntime(p.cfg, p.dir, p.output, inputs);
            for (String tag : List.of(closed, open)) {
                inputs.syncNormals(p.dir, tag, p.assets, null);
                SceneAtlasLoaderService.packSceneAtlas(p.cfg, tag, p.dir, inputs);
            }
            assertEquals(0, encodes(export));
            assertEquals(0xff123456, exportedPixel(closed, normal));

            p.image("normal.png", 0x654321);
            assertTrue(service.prepareSceneNormals(p.dir, open, null, p.assets));
            SceneAtlasLoaderService.packSceneAtlas(p.cfg, open, p.dir, inputs);
            export.run();
            assertEquals(0xff654321, exportedPixel(open, normal));
            assertEquals(0xff654321, exportedPixel(closed, normal));

            // A color-only change can still pack from this scene's older prepared normals.
            p.image("extra.png", 0x008800);
            assertTrue(inputs.ensureImageInInput(p.cfg, closed, "extra.png"));
            SceneAtlasLoaderService.packSceneAtlas(p.cfg, closed, p.dir, inputs);
            assertEquals(1, encodes(export));
            assertEquals(0xff654321, exportedPixel(closed, normal));

            // Reverting to the closed scene's prepared file does not trigger a replacement.
            p.image("normal.png", 0x123456);
            assertFalse(inputs.syncNormals(p.dir, closed, p.assets, null).changed());
            assertEquals(1, encodes(export));
            assertEquals(0xff123456, exportedPixel(open, normal));

            p.image("normal.png", 0x654321);
            inputs.syncNormals(p.dir, closed, p.assets, null);
            SceneAtlasLoaderService.packSceneAtlas(p.cfg, closed, p.dir, inputs);
            assertEquals(0, encodes(export));

            // Normal-only preparation may already have populated a color-only plan's inputs.
            tile.normalSourceRelPath = null;
            inputs.syncNormals(p.dir, closed, p.assets, null);
            SceneAtlasLoaderService.packSceneAtlas(p.cfg, closed, p.dir, inputs);
            tile.normalSourceRelPath = "normal.png";
            assertTrue(service.prepareSceneNormals(p.dir, closed, null, p.assets));
            p.image("normal.png", 0xabcdef);
            assertTrue(service.prepareSceneNormals(p.dir, open, null, p.assets));
            SceneAtlasLoaderService.packSceneAtlas(p.cfg, closed, p.dir, inputs);
            export.run();
            assertEquals(0xffabcdef, exportedPixel(closed, normal));
        } finally {
            service.disposeAsyncPack();
        }
    }

    private int exportedPixel(String tag, String name) throws Exception {
        var root = p.runtime.child("atlases");
        var data = new TextureAtlasData(root.child(tag + ".atlas"), root, false);
        for (var region : data.getRegions()) {
            if (region.name.equals(name)) {
                return ImageIO.read(region.page.textureFile.file()).getRGB(region.left + 1, region.top + 1);
            }
        }
        throw new AssertionError(name);
    }

    // Observe completed PNG encodes, even when the new file is byte-identical.
    private static int encodes(Runnable operation) {
        var registry = IIORegistry.getDefaultInstance();
        var original = registry.getServiceProviders(ImageWriterSpi.class,
                provider -> List.of(((ImageWriterSpi) provider).getFormatNames()).contains("png"), true).next();
        var probe = new ImageWriterSpi() {
            int completed;
            {
                names = new String[]{"png"};
            }

            @Override
            public boolean canEncodeImage(ImageTypeSpecifier type) {
                return original.canEncodeImage(type);
            }

            @Override
            public String getDescription(java.util.Locale locale) {
                return original.getDescription(locale);
            }

            @Override
            public ImageWriter createWriterInstance(Object extension) throws java.io.IOException {
                var writer = original.createWriterInstance(extension);
                writer.addIIOWriteProgressListener(new IIOWriteProgressListener() {
                    public void imageStarted(ImageWriter source, int index) {}
                    public void imageProgress(ImageWriter source, float percent) {}
                    public void imageComplete(ImageWriter source) {
                        completed++;
                    }
                    public void thumbnailStarted(ImageWriter source, int image, int thumbnail) {}
                    public void thumbnailProgress(ImageWriter source, float percent) {}
                    public void thumbnailComplete(ImageWriter source) {}
                    public void writeAborted(ImageWriter source) {}
                });
                return writer;
            }
        };
        registry.registerServiceProvider(probe, ImageWriterSpi.class);
        try {
            registry.setOrdering(ImageWriterSpi.class, probe, original);
            operation.run();
            return probe.completed;
        } finally {
            registry.deregisterServiceProvider(probe, ImageWriterSpi.class);
        }
    }

    @Test
    public void objectOnlyProfileSurvivesRemovalFromTiles() {
        p.importMap("Test", "1,1,0", "", 1, 2, 2);
        int id = p.tile(1).id();
        assertEquals(9, p.scene().runtimeAvailability.tiledTileAssetIds.size());
        assertTrue(p.availability.removeTiledTile(p.scene(), id));
        assertEquals(8, p.scene().runtimeAvailability.tiledTileAssetIds.size());
        assertTrue(p.scene().runtimeAvailability.spriteAssetIds.isEmpty());
        p.saveAndRepack();
        assertTrue(regions("Test").contains("1__a" + id));
        var engine = new PixscapeEngine();
        for (var profile : RuntimeProjectIO.loadTilesetProfiles(p.runtime).profiles()) {
            engine.getTilesetProfiles().add(profile);
        }
        try {
            var tile = engine.api().tiled().tile(p.tile(1).tilesetId, 1);
            assertNotNull("Object-only tile 1", tile);
            assertEquals(id, tile.assetId());
        } finally {
            engine.dispose();
        }
    }

    @Test
    public void objectOnlyAnimationSurvivesRemovalFromAnimations() {
        p.importMap("Test", "1,1,0", "", 4);
        assertEquals(2, p.scene().runtimeAvailability.tiledAnimationIds.size());
        assertTrue(p.availability.removeTiledAnimation(p.scene(), p.animation(3).id));
        assertEquals(List.of(p.animation(6).id), p.scene().runtimeAvailability.tiledAnimationIds);
        assertEquals(9, p.scene().runtimeAvailability.tiledTileAssetIds.size());
        p.saveAndRepack();
        assertEquals(2, exportedAnimations().animations.size);
        assertDefinition(3);
        assertDefinition(6);
    }

    @Test
    public void animatedObjectNeedsOnlyBaseAndFrames() {
        p.importMap("Test", "0,0,0", "", 4);
        p.clearDeclarations();
        p.saveAndRepack();
        assertOnlyTiles(3, 4, 5);
        assertAnimation(3);
    }

    @Test
    public void staticObjectDoesNotNeedPaintedCells() {
        p.importMap("Test", "0,0,0", "", 2);
        p.clearDeclarations();
        p.saveAndRepack();
        assertOnlyTiles(1);
        assertTrue(exportedAnimations().animations.isEmpty());
    }

    @Test
    public void mixedObjectsExcludeUnplacedDefinitions() {
        p.importMap("Test", "0,0,0", "", 1, 2, 4);
        p.clearDeclarations();
        p.saveAndRepack();
        assertOnlyTiles(0, 1, 3, 4, 5);
        assertAnimation(3);
    }

    @Test
    public void baseAloneDoesNotImplyAnimationAndTransientStateCannotSelectFrames() {
        p.importMap("Test", "0,0,0", "", 4);
        p.clearDeclarations();
        var world = p.openWorld();
        try {
            int object = world.getAspectSubscriptionManager().get(Aspect.all(TiledAnimationComponent.class))
                    .getEntities().get(0);
            var mapper = world.getMapper(TiledAnimationComponent.class);
            var animation = mapper.get(object);
            animation.appliedFrameAssetId = p.tile(8).id();
            animation.frameIndex = 1;
            var used = new SceneAtlasInputService()
                    .collectUsedTiledRenderableAssetIds(world, TileAnimationsIO.load(p.definitions));
            assertEquals(3, used.size);
            for (int local : new int[]{3, 4, 5}) assertTrue(used.contains(p.tile(local).id()));
            mapper.remove(object);
            saveWorld(world);
            assertOnlyTiles(3);
            assertTrue(exportedAnimations().animations.isEmpty());
        } finally {
            world.dispose();
        }
    }

    @Test
    public void unknownObjectAssetRejectsExportWithSceneAndEntity() {
        p.importMap("Test", "0,0,0", "", 2);
        p.clearDeclarations();
        p.saveAndRepack();
        int tile = p.tile(1).id();
        assertTrue(p.assets.removeById(tile));
        p.assets.save(p.dir.child(StudioFs.FILE_ASSETS_JSON));
        assertRejected(tile);
        assertEquals(tile, RuntimeProjectIO.loadTilesetProfiles(p.runtime).tile(p.tile(0).tilesetId, 1).assetId());
    }

    @Test
    public void previewRejectsMissingDefinitionFrameRegionAndIndividualProfileUntilRepaired() {
        p.importMap("Test", "0,0,0", "", 4);
        p.clearDeclarations();
        p.saveAndRepack();
        assertFalse(stale());
        var file = p.runtime.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON);
        TileAnimationsIO.save(TileAnimationsIO.createEmpty(), file);
        assertTrue(stale());
        p.export();
        var db = exportedAnimations();
        var animation = db.animations.first();
        animation.frameAssetIds = new int[]{p.tile(4).id()};
        animation.frameDurationsMs = new int[]{250};
        TileAnimationsIO.save(db, file);
        assertTrue(stale());
        p.export();
        var profiles = p.runtime.child(RuntimeFs.FILE_TILESET_PROFILES_JSON);
        var root = new JsonReader().parse(profiles);
        root.get("tilesets").child.get("tiles").remove(0);
        profiles.writeString(root.toJson(JsonWriter.OutputType.json), false);
        assertTrue(stale());
        p.export();
        var atlas = p.runtime.child("atlases").child(p.cfg.canonicalSceneTagCurrent() + ".atlas");
        atlas.writeString(atlas.readString().replace("5__a" + p.tile(5).id(), "broken"), false);
        assertTrue(stale());
        p.saveAndRepack();
        assertFalse(stale());
        assertFalse(stale());
    }

    private boolean stale() {
        return SceneService.isRuntimeExportMissingOrUnusableForPreview(p.cfg);
    }

    @Test
    public void brokenReferencesRejectCandidateAndRetainLastPublishedExport() {
        p.importMap("Test", "0,0,0", "", 4);
        p.clearDeclarations();
        p.saveAndRepack();
        int id = p.animation(3).id;
        int frame = p.tile(5).id();
        var published = p.runtime.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON);
        var before = published.readString();
        var definitions = TileAnimationsIO.load(p.definitions);
        TileAnimationsIO.save(TileAnimationsIO.createEmpty(), p.definitions);
        assertRejected(id);
        TileAnimationsIO.save(definitions, p.definitions);
        var image = p.dir.child(p.tile(5).sourceRelPath());
        byte[] bytes = image.readBytes();
        assertTrue(image.delete());
        assertRejected(id, frame);
        image.writeBytes(bytes, false);
        assertTrue(p.assets.removeById(frame));
        p.assets.save(p.dir.child(StudioFs.FILE_ASSETS_JSON));
        assertRejected(id, frame);
        assertEquals(before, published.readString());
        assertTrue(p.runtime.child("project.json").exists());
    }

    private void assertRejected(int... ids) {
        RuntimeException failure = assertThrows(RuntimeException.class, p::export);
        String message = failure.getMessage();
        assertTrue(message, message.contains("Test") && message.contains("entity"));
        for (int id : ids) assertTrue(message, message.contains(Integer.toString(id)));
    }

    @Test
    public void sameLocalIdInSheetAndCollectionKeepsBothProfilesAndImageLayerStaysAnImage() throws Exception {
        p.image("sheet.png", 0x987654, 0xabcdef);
        p.image("sky.png", 0x213456);
        p.importMap("Test", "0,0,0", """
                <tileset firstgid="10" name="Sheet" tilewidth="32" tileheight="32" tilecount="2" columns="2">
                  <image source="sheet.png" width="64" height="32"/>
                </tileset>
                <imagelayer id="3" name="Sky"><image source="sky.png" width="32" height="32"/></imagelayer>
                """, 2, 11);
        var sheet = (TileAssetMeta) p.assets.findByLogicalPath("tiles/sheet/1");
        assertNotNull(sheet);
        assertTrue(p.scene().runtimeAvailability.tiledTileAssetIds.contains(sheet.id()));
        assertTrue(p.scene().runtimeAvailability.tiledTileAssetIds.contains(p.tile(1).id()));
        int sky = p.assets.findByLogicalPath("images/sky").id();
        assertEquals(List.of(sky), p.scene().runtimeAvailability.spriteAssetIds);
        p.clearDeclarations();
        p.saveAndRepack();
        var profiles = RuntimeProjectIO.loadTilesetProfiles(p.runtime);
        assertEquals(2, profiles.size());
        for (var tile : List.of(sheet, p.tile(1))) {
            assertEquals(tile.id(), profiles.tile(tile.tilesetId, 1).assetId());
            assertEquals(1, profiles.profileForTileset(tile.tilesetId).tileAssetIds.length);
        }
        assertEquals(3, regions("Test").size());
        assertTrue(exportedAnimations().animations.isEmpty());
    }

    @Test
    public void reusingTilesPreservesExplicitImagesOnlyInTheirOwnScene() {
        p.importMap("Existing", "1,1,0", "", 1, 2, 2);
        int shared = p.tile(1).id();
        int unused = p.tile(2).id();
        assertTrue(p.availability.addSprite(p.scene(), shared));
        assertTrue(p.availability.addSprite(p.scene(), unused));
        p.saveAndRepack();

        p.importMap("New", "1,1,0", "", 1, 2, 2);
        p.saveAndRepack();
        var existing = p.cfg.getSceneMeta("Existing").runtimeAvailability;
        var imported = p.cfg.getSceneMeta("New").runtimeAvailability;
        assertEquals(List.of(shared, unused), existing.spriteAssetIds);
        assertTrue(imported.spriteAssetIds.isEmpty());
        assertTrue(imported.tiledTileAssetIds.contains(shared));
        assertTrue(imported.tiledTileAssetIds.contains(unused));
        assertEquals(9, imported.tiledTileAssetIds.size());
        assertEquals(2, imported.tiledAnimationIds.size());

        var scenes = new JsonReader().parse(p.runtime.child("project.json")).get("scenes");
        assertArrayEquals(new int[]{shared, unused}, scenes.get("Existing").get("runtimeAvailability")
                .get("sprites").asIntArray());
        var exported = scenes.get("New").get("runtimeAvailability");
        assertEquals(0, exported.get("sprites").size);
        assertEquals(9, exported.get("tiledTiles").size);
        assertEquals(2, exported.get("tiledAnimations").size);
    }

    @Test
    public void otherSceneDeclarationCannotMaskObjectDependencies() {
        p.importMap("Test", "0,0,0", "", 4);
        p.clearDeclarations();
        p.saveAndRepack();
        p.importMap("Other", "0,0,0", "");
        p.clearDeclarations();
        assertTrue(p.availability.addTiledAnimation(p.scene(), p.animation(3).id));
        assertTrue(p.availability.addTiledTile(p.scene(), p.tile(2).id()));
        p.saveAndRepack();
        assertEquals(4, regions("Other").size());
        assertEquals(3, regions("Test").size());
        var profiles = RuntimeProjectIO.loadTilesetProfiles(p.runtime);
        assertEquals(4, profiles.profileForTileset(p.tile(2).tilesetId).tileAssetIds.length);
        assertAnimation(3);
        p.cfg.setCurrentSceneByName("Test");
        assertTrue(p.cfg.removeSceneMeta("Other"));
        p.saveAndRepack();
        assertOnlyTiles(3, 4, 5);
        assertAnimation(3);
        assertFalse(stale());
    }

    @Test
    public void sharedAnimationFollowsLastReferenceUndoRedoAndVoluntaryDeclaration() {
        p.importMap("Test", "4,0,0", "", 4, 4);
        p.clearDeclarations();
        p.saveAndRepack();
        assertOnlyTiles(3, 4, 5);
        assertAnimation(3);
        World world = p.openWorld();
        var identities = new IdentityRegistry();
        try {
            identities.bind(world, p.scene());
            identities.rebuild();
            var history = new HistoryManager(16);
            var subscriptions = world.getAspectSubscriptionManager();
            int layer = subscriptions.get(Aspect.all(TiledLayerComponent.class)).getEntities().get(0);
            var grid = world.getMapper(TiledLayerComponent.class).get(layer);
            grid.data.setTile(grid.tileXs.get(0), grid.tileYs.get(0), 0);
            var objects = subscriptions.get(Aspect.all(TiledAnimationComponent.class));
            assertEquals(2, objects.getEntities().size());
            for (int remaining = 1; remaining >= 0; remaining--) {
                history.execute(DeleteEntitiesCommandFactory.create(world, history.historyIds(),
                        IntArray.with(objects.getEntities().get(0)), null));
                saveWorld(world);
                assertEquals(remaining, objects.getEntities().size());
                if (remaining == 1) {
                    assertOnlyTiles(3, 4, 5);
                    assertAnimation(3);
                }
            }
            assertOnlyTiles();
            assertTrue(exportedAnimations().animations.isEmpty());
            history.undo();
            saveWorld(world);
            assertEquals(1, objects.getEntities().size());
            var restored = world.getMapper(TiledAnimationComponent.class).get(objects.getEntities().get(0));
            assertEquals(p.animation(3).id, restored.animationId);
            assertEquals(0, restored.frameIndex);
            assertEquals(-1, restored.appliedFrameAssetId);
            assertOnlyTiles(3, 4, 5);
            assertAnimation(3);
            history.redo();
            saveWorld(world);
            assertOnlyTiles();
            assertTrue(exportedAnimations().animations.isEmpty());
            assertTrue(p.availability.addTiledAnimation(p.scene(), p.animation(3).id));
            p.saveAndRepack();
            assertOnlyTiles(3, 4, 5);
            assertAnimation(3);
        } finally {
            identities.bind(null, null);
            world.dispose();
        }
    }

    private void saveWorld(World world) {
        world.process();
        SceneService.rebuildSparseFromDense(world);
        SceneService.saveScene(world, p.sceneFile(), false);
        p.saveAndRepack();
    }

    private TileAnimationsMetaDatabase exportedAnimations() {
        return TileAnimationsIO.load(p.runtime.child(RuntimeFs.FILE_TILE_ANIMATIONS_JSON));
    }

    private void assertAnimation(int local) {
        assertEquals(1, exportedAnimations().animations.size);
        assertDefinition(local);
    }

    private void assertDefinition(int local) {
        var expected = p.animation(local);
        TileAnimationProjectDefData actual = null;
        for (var def : exportedAnimations().animations) {
            if (def.id == expected.id) actual = def;
        }
        assertNotNull(actual);
        assertEquals(expected.id, actual.id);
        assertEquals(p.tile(local).id(), actual.baseTileAssetId);
        assertArrayEquals(new int[]{p.tile(local + 1).id(), p.tile(local + 2).id()}, actual.frameAssetIds);
        assertArrayEquals(new int[]{250, 250}, actual.frameDurationsMs);
    }

    private Set<String> regions(String scene) {
        var file = p.runtime.child("atlases").child(p.cfg.canonicalSceneTag(scene) + ".atlas");
        var names = new HashSet<String>();
        for (var region : new TextureAtlasData(file, file.parent(), false).getRegions()) {
            if (!region.name.startsWith("__pixscape_internal__/")) {
                assertTrue(names.add(region.name));
            }
        }
        return names;
    }

    private void assertOnlyTiles(int... locals) {
        var expected = new HashSet<String>();
        var profiles = RuntimeProjectIO.loadTilesetProfiles(p.runtime);
        for (int local : locals) {
            var tile = p.tile(local);
            expected.add(local + "__a" + tile.id());
        }
        assertEquals(expected, regions("Test"));
        int count = 0;
        for (var profile : profiles.profiles()) {
            count += profile.tileAssetIds.length;
        }
        assertEquals(locals.length, count);
        for (int local : locals) {
            var tile = p.tile(local);
            assertEquals(tile.id(), profiles.tile(tile.tilesetId, local).assetId());
        }
    }
}
