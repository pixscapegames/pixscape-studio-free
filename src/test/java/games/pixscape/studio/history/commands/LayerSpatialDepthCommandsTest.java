package games.pixscape.studio.history.commands;

import com.artemis.Aspect;
import com.artemis.World;
import com.artemis.WorldConfiguration;
import com.artemis.managers.WorldSerializationManager;
import com.artemis.utils.IntBag;
import com.badlogic.gdx.files.FileHandle;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.VisibilityComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.loading.SceneLoader;
import games.pixscape.runtime.loading.SceneMetaRuntime;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.spatial.SpatialBlockData;
import games.pixscape.runtime.spatial.SpatialCompiledLayerCache;
import games.pixscape.runtime.spatial.SpatialProjectedFaceCache;
import games.pixscape.runtime.spatial.SpatialTileOrderCache;
import games.pixscape.runtime.tiled.TileChunk;
import games.pixscape.runtime.tiled.TiledLayerData;
import games.pixscape.runtime.tiled.TiledProjection;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.service.spatial.SpatialStructureGeometryCache;
import org.junit.Assert;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

public class LayerSpatialDepthCommandsTest {
    @Test
    public void severalDepthLayersOfOneMapUndoTogetherAndSecondMapIsRejectedAtomically() {
        World world = new World();
        try {
            HistoryManager history = new HistoryManager(16);
            int lower = createMap(world, 0, 4, false);
            int upper = createMap(world, 0, 4, false);
            int other = createMap(world, 2, 4, false);
            var ids = games.pixscape.runtime.service.IdentityRegistry.boundTo(world);
            int parentStableId = world.getMapper(games.pixscape.runtime.component.GameObjectMemberComponent.class)
                    .get(lower).parentStableId;
            games.pixscape.runtime.tiled.TiledMapHierarchy.attachLayer(world, ids,
                    ids.findByStableId(parentStableId), upper,
                    games.pixscape.runtime.component.TiledMapLayerComponent.Kind.TILE, 1);
            world.process();
            var staleOther = new ToggleTiledMapSpatialDepthCommand(world, history.historyIds(), other, true, 3, 9);
            history.execute(new ToggleTiledMapSpatialDepthCommand(world, history.historyIds(), lower, true, 1, 8));
            history.execute(new ToggleTiledMapSpatialDepthCommand(world, history.historyIds(), upper, true, 2, 16));
            int cursor = history.getCursor();
            history.execute(staleOther);
            Assert.assertEquals(cursor, history.getCursor());
            TiledLayerComponent untouched = world.getMapper(TiledLayerComponent.class).get(other);
            Assert.assertFalse(untouched.spatialEnabled);
            Assert.assertFalse(untouched.data.spatialEnabled);
            Assert.assertEquals(0, untouched.defaultTileAltitude, 0);
            for (int i = 0; i < 3; i++) {
                history.undo();
                Assert.assertTrue(world.getMapper(TiledLayerComponent.class).get(lower).spatialEnabled);
                Assert.assertFalse(world.getMapper(TiledLayerComponent.class).get(upper).spatialEnabled);
                Assert.assertNotNull(games.pixscape.runtime.service.SpatialScenePolicy.tiledActivationRejection(world, other));
                history.undo();
                Assert.assertNull(games.pixscape.runtime.service.SpatialScenePolicy.tiledActivationRejection(world, other));
                history.redo();
                history.redo();
                Assert.assertTrue(world.getMapper(TiledLayerComponent.class).get(upper).spatialEnabled);
            }
        } finally {
            var ids = games.pixscape.runtime.service.IdentityRegistry.boundTo(world);
            if (ids != null) {
                ids.bind(null, null);
            }
            world.dispose();
        }
    }

    @Test
    public void activationRedoRechecksTheOtherMapWithoutDiscardingTheEntry() {
        World world = new World();
        try {
            var history = new HistoryManager(8);
            int id = createMap(world, 0, 4, false);
            int rival = createMap(world, 1, 4, false);
            world.process();
            var tile = world.getMapper(TiledLayerComponent.class).get(id);
            var other = world.getMapper(TiledLayerComponent.class).get(rival);
            Assert.assertEquals(32f, ToggleTiledMapSpatialDepthCommand.heightOnToggle(tile), 0);
            history.execute(new ToggleTiledMapSpatialDepthCommand(world, history.historyIds(), id, true, 0, 32));
            history.undo();
            long revision = history.getMutationRevision();
            other.spatialEnabled = other.data.spatialEnabled = true;
            history.redo();
            Assert.assertEquals(revision, history.getMutationRevision());
            Assert.assertTrue(history.canRedo());
            Assert.assertFalse(tile.spatialEnabled);
            Assert.assertEquals(0f, tile.defaultTileHeight, 0);
            other.spatialEnabled = other.data.spatialEnabled = false;
            history.redo();
            Assert.assertTrue(tile.spatialEnabled);
        } finally {
            games.pixscape.runtime.service.IdentityRegistry.boundTo(world).bind(null, null);
            world.dispose();
        }
    }

    @Test
    public void mapSpatialDepthNeverChangesOwningLayer() {
        World world = new World(new WorldConfiguration());
        HistoryManager history = new HistoryManager(8);
        int layerId = createLayer(world, 0);
        LayerComponent layer = world.getMapper(LayerComponent.class).get(layerId);
        int mapId = world.create();
        world.getMapper(EntityIndexComponent.class).create(mapId).layerIndex = 0;
        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).create(mapId);
        tiled.projection = TiledProjection.ORTHO;
        tiled.tileWidth = 16;
        tiled.tileHeight = 32;
        tiled.mapWidthCells = 4;
        tiled.mapHeightCells = 4;
        tiled.chunkSize = 4;
        tiled.data = tiled.createLayerData();

        attachToMap(world, mapId);
        history.execute(new ToggleTiledMapSpatialDepthCommand(
                world, history.historyIds(), mapId, true, 2f, 32f));

        Assert.assertTrue(tiled.spatialEnabled);
        Assert.assertTrue(tiled.data.spatialEnabled);

        history.undo();
        Assert.assertFalse(tiled.spatialEnabled);
        Assert.assertFalse(tiled.data.spatialEnabled);

        history.redo();
        Assert.assertTrue(tiled.spatialEnabled);
    }

    @Test
    public void editTiledLayerSpatialDefaults_updatesValuesWithUndoRedo() {
        World world = new World(new WorldConfiguration());
        HistoryManager history = new HistoryManager(8);
        int layerId = createTiledMap(world, 0);
        history.historyIds().ensureForEntity(layerId);

        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).get(layerId);
        tiled.spatialEnabled = true;
        tiled.defaultTileAltitude = 1f;
        if (tiled.data != null) tiled.data.defaultTileAltitude = 1f;
        tiled.defaultTileHeight = 8f;

        EditTiledLayerSpatialDefaultsCommand.Snapshot before =
                EditTiledLayerSpatialDefaultsCommand.Snapshot.capture(tiled);
        EditTiledLayerSpatialDefaultsCommand.Snapshot after =
                new EditTiledLayerSpatialDefaultsCommand.Snapshot(3f, 12f);

        history.execute(new EditTiledLayerSpatialDefaultsCommand(
                world,
                history.historyIds(),
                layerId,
                before,
                after
        ));

        Assert.assertEquals(3f, tiled.defaultTileAltitude, 0.0001f);
        Assert.assertEquals(12f, tiled.defaultTileHeight, 0.0001f);
        Assert.assertEquals(3f, tiled.data.defaultTileAltitude, 0.0001f);
        Assert.assertEquals(12f, tiled.data.defaultTileHeight, 0.0001f);

        history.undo();
        Assert.assertEquals(1f, tiled.defaultTileAltitude, 0.0001f);
        Assert.assertEquals(8f, tiled.defaultTileHeight, 0.0001f);

        history.redo();
        Assert.assertEquals(3f, tiled.defaultTileAltitude, 0.0001f);
        Assert.assertEquals(12f, tiled.defaultTileHeight, 0.0001f);
    }

    @Test
    public void editTiledLayerSpatialDefaults_keepsExplicitBlocksEvenWhenEqualToPreviousOrNextDefault() {
        World world = new World(new WorldConfiguration());
        HistoryManager history = new HistoryManager(8);
        int layerId = createTiledMap(world, 0);
        history.historyIds().ensureForEntity(layerId);

        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).get(layerId);
        tiled.spatialEnabled = true;
        tiled.data = spatialMap();
        tiled.defaultTileAltitude = 0f;
        tiled.defaultTileHeight = 8f;

        SpatialBlocksComponent blocks = world.getMapper(SpatialBlocksComponent.class).create(layerId);
        SpatialBlockData inherited = spatialWall(1, 1, 0f);
        blocks.blocks.add(inherited);
        SpatialBlockData explicit = spatialWall(2, 2, 155f);
        blocks.blocks.add(explicit);

        EditTiledLayerSpatialDefaultsCommand.Snapshot before =
                EditTiledLayerSpatialDefaultsCommand.Snapshot.capture(tiled);
        EditTiledLayerSpatialDefaultsCommand.Snapshot after =
                new EditTiledLayerSpatialDefaultsCommand.Snapshot(155f, 8f);

        history.execute(new EditTiledLayerSpatialDefaultsCommand(
                world,
                history.historyIds(),
                layerId,
                before,
                after
        ));

        Assert.assertEquals(0f, inherited.altitude, 0.0001f);
        Assert.assertEquals(155f, explicit.altitude, 0.0001f);

        Assert.assertSame(inherited, blocks.blocks.first());
        history.undo();
        Assert.assertEquals(0f, inherited.altitude, 0.0001f);
        Assert.assertEquals(155f, explicit.altitude, 0.0001f);
        history.redo();
        Assert.assertEquals(0f, inherited.altitude, 0f);
        Assert.assertEquals(155f, explicit.altitude, 0f);
    }

    @Test
    public void editTiledLayerSpatialDefaults_doesNotRewriteBlocksOrRecompileStructures() {
        World world = new World(new WorldConfiguration());
        HistoryManager history = new HistoryManager(8);
        int layerId = createTiledMap(world, 0);
        history.historyIds().ensureForEntity(layerId);

        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).get(layerId);
        tiled.spatialEnabled = true;
        tiled.data = spatialMap();
        tiled.defaultTileAltitude = 1f;
        if (tiled.data != null) tiled.data.defaultTileAltitude = 1f;
        tiled.defaultTileHeight = 8f;
        SpatialBlocksComponent blocks = world.getMapper(SpatialBlocksComponent.class).create(layerId);
        SpatialBlockData inherited = spatialWall(1, 1, 1f);
        SpatialBlockData explicit = spatialWall(2, 2, 42f);
        blocks.blocks.add(inherited);
        blocks.blocks.add(explicit);

        EditTiledLayerSpatialDefaultsCommand.Snapshot before =
                EditTiledLayerSpatialDefaultsCommand.Snapshot.capture(tiled);
        EditTiledLayerSpatialDefaultsCommand command = new EditTiledLayerSpatialDefaultsCommand(
                world,
                history.historyIds(),
                layerId,
                before,
                new EditTiledLayerSpatialDefaultsCommand.Snapshot(3f, 12f)
        );

        history.execute(command);
        Assert.assertEquals(0, blocks.revision);
        Assert.assertEquals(1, history.getCursor());
        Assert.assertEquals(1f, inherited.altitude, 0f);
        Assert.assertEquals(42f, explicit.altitude, 0f);

        history.undo();
        Assert.assertEquals(0, blocks.revision);
        Assert.assertEquals(1f, inherited.altitude, 0f);
        Assert.assertEquals(42f, explicit.altitude, 0f);

        history.redo();
        Assert.assertEquals(0, blocks.revision);
        Assert.assertEquals(1f, inherited.altitude, 0f);

        history.undo();
        history.redo();
        Assert.assertEquals(0, blocks.revision);
    }

    @Test
    public void editTiledLayerSpatialDefaults_rebuildsCompiledProjectedOrderAndOverlayCaches() {
        World world = new World(new WorldConfiguration());
        HistoryManager history = new HistoryManager(8);
        int layerId = createTiledMap(world, 0);
        history.historyIds().ensureForEntity(layerId);

        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).get(layerId);
        tiled.data = spatialMap();
        tiled.spatialEnabled = true;
        tiled.defaultTileAltitude = 1f;
        if (tiled.data != null) tiled.data.defaultTileAltitude = 1f;
        tiled.defaultTileHeight = 8f;
        SpatialBlocksComponent blocks = world.getMapper(SpatialBlocksComponent.class).create(layerId);
        blocks.blocks.add(spatialWall(1, 1, 1f));

        SpatialCompiledLayerCache compiled = new SpatialCompiledLayerCache();
        SpatialProjectedFaceCache projected = new SpatialProjectedFaceCache();
        SpatialTileOrderCache order = new SpatialTileOrderCache();
        SpatialStructureGeometryCache overlay = new SpatialStructureGeometryCache();
        Assert.assertTrue(compiled.ensure(blocks));
        Assert.assertTrue(projected.ensure(compiled, tiled.data));
        Assert.assertTrue(order.ensure(layerId, tiled.data, blocks, compiled));
        Assert.assertTrue(overlay.synchronize(layerId, blocks, tiled.data).published());
        float originalIntercept = projected.intercept[0];

        EditTiledLayerSpatialDefaultsCommand.Snapshot before =
                EditTiledLayerSpatialDefaultsCommand.Snapshot.capture(tiled);
        history.execute(new EditTiledLayerSpatialDefaultsCommand(
                world,
                history.historyIds(),
                layerId,
                before,
                before.withDefaultAltitude(5f)
        ));

        assertCachesRebuilt(layerId, tiled.data, blocks, compiled, projected, order, overlay, 1f);
        Assert.assertNotEquals(originalIntercept, projected.intercept[0], 0f);

        history.undo();
        assertCachesRebuilt(layerId, tiled.data, blocks, compiled, projected, order, overlay, 1f);
        Assert.assertEquals(originalIntercept, projected.intercept[0], 0f);

        history.redo();
        assertCachesRebuilt(layerId, tiled.data, blocks, compiled, projected, order, overlay, 1f);
    }

    @Test
    public void editTiledLayerSpatialDefaults_failedAndNoopApplicationsDoNotAdvanceRevision() {
        World world = new World(new WorldConfiguration());
        HistoryManager history = new HistoryManager(8);
        int layerId = createLayer(world, 0);
        history.historyIds().ensureForEntity(layerId);
        SpatialBlocksComponent blocks = world.getMapper(SpatialBlocksComponent.class).create(layerId);
        EditTiledLayerSpatialDefaultsCommand.Snapshot before =
                new EditTiledLayerSpatialDefaultsCommand.Snapshot(1f, 8f);

        EditTiledLayerSpatialDefaultsCommand failed = new EditTiledLayerSpatialDefaultsCommand(
                world, history.historyIds(), layerId, before, before.withDefaultAltitude(3f));
        failed.redo();
        Assert.assertEquals(0, blocks.revision);

        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).create(layerId);
        tiled.defaultTileAltitude = 1f;
        if (tiled.data != null) tiled.data.defaultTileAltitude = 1f;
        tiled.defaultTileHeight = 8f;
        EditTiledLayerSpatialDefaultsCommand noop = new EditTiledLayerSpatialDefaultsCommand(
                world, history.historyIds(), layerId, before, before);
        Assert.assertTrue(noop.isNoop());
        noop.redo();
        Assert.assertEquals(0, blocks.revision);
    }

    @Test
    public void toggleLayerSpatialDepth_rejectsLayerWithoutTouchingActorState() {
        World world = new World(new WorldConfiguration());
        HistoryManager history = new HistoryManager(8);
        int layerId = createLayer(world, 2);
        int actorId = createActor(world, 2, 4f, 10f);
        history.historyIds().ensureForEntity(layerId);
        history.historyIds().ensureForEntity(actorId);
        int cursorBefore = history.getCursor();

        ToggleTiledMapSpatialDepthCommand command = new ToggleTiledMapSpatialDepthCommand(
                world,
                history.historyIds(),
                layerId,
                false,
                0f,
                0f
        );

        Assert.assertTrue(command.isNoop());
        command.redo();
        Assert.assertEquals(cursorBefore, history.getCursor());
        SpatialRepresentationComponent untouched = world.getMapper(SpatialRepresentationComponent.class).get(actorId);
        Assert.assertEquals(4f, world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).create(actorId).altitude, 0.0001f);
        Assert.assertEquals(10f, untouched.rectangles.staticRectangle.height, 0.0001f);
    }

    @Test
    public void tiledMapSpatialState_persistsThroughSceneSaveReload() throws Exception {
        World world = serializableWorld();
        SceneMetaRuntime meta = new SceneMetaRuntime();
        new games.pixscape.runtime.service.IdentityRegistry().bind(world, meta);
        int mapId = createTiledMap(world, 0);
        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).get(mapId);
        tiled.spatialEnabled = true;
        tiled.defaultTileAltitude = 4f;
        tiled.defaultTileHeight = 20f;
        world.process();

        Path scenePath = Files.createTempFile("layer-spatial-depth", ".json");
        FileHandle sceneFile = new FileHandle(scenePath.toFile());

        SceneService.saveScene(world, sceneFile, false);

        World loaded = serializableWorld();
        SceneLoader.loadScene(loaded, sceneFile, false, meta);

        IntBag entities = loaded.getAspectSubscriptionManager()
                .get(Aspect.all(EntityIndexComponent.class, TiledLayerComponent.class)
                        .exclude(LayerComponent.class))
                .getEntities();

        Assert.assertEquals(1, entities.size());
        int loadedMapId = entities.get(0);
        TiledLayerComponent loadedTiled = loaded.getMapper(TiledLayerComponent.class).get(loadedMapId);

        Assert.assertTrue(loadedTiled.spatialEnabled);
        Assert.assertEquals(4f, loadedTiled.defaultTileAltitude, 0.0001f);
        Assert.assertEquals(20f, loadedTiled.defaultTileHeight, 0.0001f);
    }

    @Test
    public void mapsPersistIndependentSpatialAndCollisionState() throws Exception {
        World world = serializableWorld();
        SceneMetaRuntime meta = new SceneMetaRuntime();
        new games.pixscape.runtime.service.IdentityRegistry().bind(world, meta);
        createLayer(world, 0);
        int mapA = createMap(world, 0, 4, false);
        int mapB = createMap(world, 0, 8, true);
        PhysicsBodyComponent body = world.getMapper(PhysicsBodyComponent.class)
                .create(mapA);
        PhysicsService.initDefaultBody(body);
        body.type = PhysicsBodyComponent.STATIC;
        world.process();

        Path scenePath = Files.createTempFile("independent-map-properties", ".json");
        FileHandle sceneFile = new FileHandle(scenePath.toFile());
        SceneService.saveScene(world, sceneFile, false);

        World loaded = serializableWorld();
        SceneMetaRuntime sceneMeta = meta;
        sceneMeta.physicsEnabled = true;
        SceneLoader.loadScene(loaded, sceneFile, false, sceneMeta);

        IntBag maps = loaded.getAspectSubscriptionManager()
                .get(Aspect.all(EntityIndexComponent.class, TiledLayerComponent.class))
                .getEntities();
        Assert.assertEquals(2, maps.size());
        for (int i = 0; i < maps.size(); i++) {
            int mapEntity = maps.get(i);
            TiledLayerComponent tiled = loaded.getMapper(TiledLayerComponent.class)
                    .get(mapEntity);
            if (tiled.mapWidthCells == 4) {
                Assert.assertFalse(tiled.spatialEnabled);
                Assert.assertTrue(loaded.getMapper(PhysicsBodyComponent.class)
                        .has(mapEntity));
            } else if (tiled.mapWidthCells == 8) {
                Assert.assertTrue(tiled.spatialEnabled);
                Assert.assertFalse(loaded.getMapper(PhysicsBodyComponent.class)
                        .has(mapEntity));
            } else {
                Assert.fail("Unexpected map width " + tiled.mapWidthCells);
            }
        }
    }

    @Test
    public void saveScene_omitsRuntimeOnlyTiledAndVisibilityState() throws Exception {
        World world = serializableWorld();
        int layerId = createTiledMap(world, 0);

        VisibilityComponent visibility = world.getMapper(VisibilityComponent.class).create(layerId);
        visibility.visible = true;
        visibility.culledByFrustum = false;
        visibility.inView = true;
        world.process();

        Path scenePath = Files.createTempFile("layer-runtime-state", ".json");
        FileHandle sceneFile = new FileHandle(scenePath.toFile());

        SceneService.saveScene(world, sceneFile, false);

        String saved = Files.readString(scenePath);
        Assert.assertFalse(saved.contains("\"culledByFrustum\""));
        Assert.assertFalse(saved.contains("\"inView\""));

        Assert.assertFalse(visibility.culledByFrustum);
        Assert.assertTrue(visibility.inView);
    }

    private static void attachToMap(World world, int tiles) {
        var ids = games.pixscape.runtime.service.IdentityRegistry.boundTo(world);
        if (ids == null) {
            ids = new games.pixscape.runtime.service.IdentityRegistry();
            ids.bind(world, new SceneMetaRuntime());
        }
        var tiled = world.getMapper(TiledLayerComponent.class).get(tiles);
        world.getMapper(games.pixscape.runtime.component.TransformComponent.class).create(tiles);
        int map = games.pixscape.runtime.tiled.TiledMapHierarchy.createMap(world, ids, "Map",
                world.getMapper(EntityIndexComponent.class).get(tiles).layerIndex, 0,
                tiled.projection, tiled.tileWidth, tiled.tileHeight, tiled.mapWidthCells, tiled.mapHeightCells);
        games.pixscape.runtime.tiled.TiledMapHierarchy.attachLayer(world, ids, map, tiles,
                games.pixscape.runtime.component.TiledMapLayerComponent.Kind.TILE, 0);
        world.process();
    }

    private static int createTiledMap(World world, int layerIndex) {
        createLayer(world, layerIndex);
        int mapId = world.create();
        world.getMapper(EntityIndexComponent.class).create(mapId).layerIndex = layerIndex;
        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).create(mapId);
        tiled.projection = TiledProjection.ORTHO;
        tiled.tileWidth = 16;
        tiled.tileHeight = 32;
        tiled.mapWidthCells = 4;
        tiled.mapHeightCells = 4;
        tiled.chunkSize = 4;
        tiled.data = new TiledLayerData(4, 4, 16, 32, 4);
        attachToMap(world, mapId);
        return mapId;
    }

    private static int createLayer(World world, int layerIndex) {
        int layerId = world.create();
        LayerComponent layer = world.getMapper(LayerComponent.class).create(layerId);
        layer.layerIndex = layerIndex;
        return layerId;
    }

    private static int createMap(World world,
                                 int layerIndex,
                                 int mapWidth,
                                 boolean spatialEnabled) {
        int mapId = world.create();
        world.getMapper(EntityIndexComponent.class).create(mapId).layerIndex = layerIndex;
        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).create(mapId);
        tiled.projection = TiledProjection.ORTHO;
        tiled.tileWidth = 16;
        tiled.tileHeight = 32;
        tiled.mapWidthCells = mapWidth;
        tiled.mapHeightCells = 4;
        tiled.chunkSize = 4;
        tiled.spatialEnabled = spatialEnabled;
        tiled.defaultTileHeight = spatialEnabled ? 32f : 0f;
        tiled.data = tiled.createLayerData();
        attachToMap(world, mapId);
        return mapId;
    }

    private static int createActor(World world, int layerIndex, float altitude, float height) {
        int actorId = world.create();
        EntityIndexComponent index = world.getMapper(EntityIndexComponent.class).create(actorId);
        index.layerIndex = layerIndex;
        index.zIndex = 0;
        SpatialRepresentationComponent spatial = world.getMapper(SpatialRepresentationComponent.class).create(actorId);
        world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).create(actorId).altitude = altitude;
        games.pixscape.runtime.spatial.SpatialRectangleTestData.setHeight(spatial, height);
        return actorId;
    }

    private static SpatialBlockData spatialWall(int id, int structureId, float altitude) {
        SpatialBlockData wall = new SpatialBlockData();
        wall.id = id;
        wall.structureId = structureId;
        wall.x = structureId == 1 ? 2f : 5f;
        wall.y = 2f;
        wall.width = 2f;
        wall.depth = 1f;
        wall.altitude = altitude;
        wall.height = 6f;
        wall.beginAuthoredLinkedTileRefs();
        wall.addLinkedTileRef((int) wall.x, (int) wall.y, 1);
        wall.addLinkedTileRef((int) wall.x + 1, (int) wall.y, 1);
        return wall;
    }

    private static TiledLayerData spatialMap() {
        TiledLayerData map = new TiledLayerData(
                8, 8, 64, 32, 4, TiledProjection.ISO);
        for (int gy = 0; gy < 8; gy++) {
            for (int gx = 0; gx < 8; gx++) map.setTile(gx, gy, 1);
        }
        int nextRef = 0;
        for (int cy = 0; cy < 2; cy++) {
            for (int cx = 0; cx < 2; cx++) {
                TileChunk chunk = map.getChunk(cx, cy);
                chunk.renderRefStartIndex = nextRef;
                chunk.renderRefCount = chunk.cellCount();
                nextRef += chunk.cellCount();
            }
        }
        return map;
    }

    private static void assertCachesRebuilt(int layerId,
                                            TiledLayerData map,
                                            SpatialBlocksComponent blocks,
                                            SpatialCompiledLayerCache compiled,
                                            SpatialProjectedFaceCache projected,
                                            SpatialTileOrderCache order,
                                            SpatialStructureGeometryCache overlay,
                                            float expectedAltitude) {
        Assert.assertFalse(compiled.ensure(blocks));
        Assert.assertTrue(projected.ensure(compiled, map));
        Assert.assertTrue(order.ensure(layerId, map, blocks, compiled));
        Assert.assertFalse(overlay.synchronize(layerId, blocks, map).published());
        Assert.assertEquals(expectedAltitude, compiled.structure(0).altitude(), 0f);
        Assert.assertEquals(expectedAltitude, projected.faceAltitude[0], 0f);
        Assert.assertEquals(expectedAltitude, overlay.structure(0).altitude(), 0f);
    }

    private static World serializableWorld() {
        return new World(new WorldConfiguration().setSystem(new WorldSerializationManager()));
    }
}
