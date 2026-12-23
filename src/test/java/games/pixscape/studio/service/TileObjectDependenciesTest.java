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
