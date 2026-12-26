package games.pixscape.studio.automation;

import com.artemis.Aspect;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsCompiledFixturesComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.EditTiledLayerSpatialDefaultsCommand;
import games.pixscape.studio.history.commands.ToggleTiledMapSpatialDepthCommand;
import games.pixscape.studio.scene.SceneEditorContext;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.IntFunction;

/** Session proof. No borrowed component, command, history allocation or derived cache in a preview. */
record TiledDepthPlan(String ref, String action, Float altitude, Float height, State before, Settings after) {
    record Proof(TiledDepthPlan plan, long history) {}

    record Settings(boolean spatialEnabled, float defaultTileAltitude, float defaultTileHeight) {
        Map<String, Object> output() {
            return Map.of("spatialEnabled", spatialEnabled, "defaultTileAltitude", defaultTileAltitude,
                    "defaultTileHeight", defaultTileHeight);
        }

        static Settings of(TiledLayerComponent t) {
            return new Settings(t.spatialEnabled, t.defaultTileAltitude, t.defaultTileHeight);
        }
    }

    private static final class Identity extends WeakReference<Object> {
        private final int hash;

        Identity(Object value) {
            super(value);
            hash = System.identityHashCode(value);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            return this == other || other instanceof Identity key && get() != null && key.refersTo(get());
        }
    }

    private record Layer(int entity, String ref, String parent, String layer, long history, long mapHistory,
                         Identity data, Object projection, float x, float y, float localX, float localY,
                         int width, int height, int tileWidth, int tileHeight, int chunkSize,
                         int content, int version, boolean locked, boolean visible, Settings competing) {}

    private static final class Shape {
        private final PhysicsShapeData value;

        Shape(PhysicsShapeData source) {
            value = source.copy();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Shape shape && value.contentEquals(shape.value);
        }

        @Override
        public int hashCode() {
            return value.physicsShapeId;
        }
    }

    record Dependencies(int id, String mapRef, String layerRef, List<String> refs, List<Layer> layers,
                        List<Object> geometry, boolean linked, boolean staticBody, float scale) {}

    record State(Settings values, long history, Dependencies dependencies) {}

    static final class Limit extends RuntimeException {}

    private static final class Budget {
        private long remaining = 65536;

        void charge(long count) {
            remaining -= count;
            if (remaining < 0) {
                throw new Limit();
            }
        }
    }

    static TiledDepthPlan create(TiledTarget target, String ref, String action, Float altitude, Float height,
                                 State state) {
        var old = state.values;
        boolean defaults = "set_defaults".equals(action);
        boolean enabled = defaults || "enable".equals(action);
        float nextHeight = defaults ? (height == null ? old.defaultTileHeight : height)
                : enabled == old.spatialEnabled ? old.defaultTileHeight
                : ToggleTiledMapSpatialDepthCommand.heightOnToggle(target.tiles());
        var next = new Settings(enabled, altitude == null ? old.defaultTileAltitude : altitude, nextHeight);
        return new TiledDepthPlan(ref, action, altitude, height, state, next);
    }

    boolean changed() {
        return !before.values.equals(after);
    }

    Command command(SceneEditorContext context) {
        var ids = context.historyManager().historyIds();
        int id = before.dependencies.id;
        if ("set_defaults".equals(action)) {
            return new EditTiledLayerSpatialDefaultsCommand(context.world(), ids, id,
                    new EditTiledLayerSpatialDefaultsCommand.Snapshot(before.values.defaultTileAltitude,
                            before.values.defaultTileHeight),
                    new EditTiledLayerSpatialDefaultsCommand.Snapshot(after.defaultTileAltitude, after.defaultTileHeight),
                    context.sceneMeta());
        }
        return new ToggleTiledMapSpatialDepthCommand(context.world(), ids, id, after.spatialEnabled,
                after.defaultTileAltitude, after.defaultTileHeight);
    }

    static State capture(SceneEditorContext context, TiledTarget target, IntFunction<String> entityRef,
                         IntFunction<String> layerRef, int limit, boolean volumeEdit, int creationArea) {
        var world = context.world();
        var ids = context.historyManager().historyIds();
        var live = world.getAspectSubscriptionManager().get(Aspect.all(TiledLayerComponent.class)).getEntities();
        if (live.size() > limit) {
            throw new Limit();
        }
        var indexed = new IntArray();
        context.identityRegistry().collectIndexedEntityIds(indexed);
        var tiles = world.getMapper(TiledLayerComponent.class);
        var members = new TreeSet<Integer>();
        for (int i = 0; i < indexed.size; i++) {
            if (tiles.has(indexed.get(i))) {
                members.add(indexed.get(i));
            }
        }
        if (members.size() != live.size()) {
            throw new IllegalStateException("Tiled membership is changing.");
        }
        var refs = new TreeSet<String>();
        var layers = new ArrayList<Layer>();
        for (int id : members) {
            boolean primary = id == target.entity();
            var other = primary ? target : TiledTarget.resolve(context, id);
            var t = other.tiles();
            var data = t.data;
            String parent = entityRef.apply(other.map());
            String ref = entityRef.apply(id);
            refs.add(parent);
            refs.add(ref);
            if (refs.size() > limit) {
                throw new Limit();
            }
            layers.add(new Layer(id, ref, parent, layerRef.apply(other.layer()), primary ? 0 : ids.historyIdOfEntity(id),
                    ids.historyIdOfEntity(other.map()), new Identity(data), data.projection, data.originX, data.originY,
                    t.originX, t.originY, data.mapWidth, data.mapHeight, data.tileWidth, data.tileHeight, data.chunkSize,
                    data.contentRevision(), data.contentStateRevision(), other.locked(), other.visible(),
                    primary ? null : Settings.of(t)));
        }
        refs.remove(entityRef.apply(target.entity()));
        var geometry = new ArrayList<Object>();
        var budget = new Budget();
        if (volumeEdit) {
            var blocks = target.blocks();
            int size = blocks == null ? 0 : blocks.blocks.size;
            if (creationArea > 0) {
                size++;
                budget.charge(18L + 5L * creationArea);
            }
            if (size + refs.size() + 1 > limit) {
                throw new Limit();
            }
            budget.charge((long) size * size);
            captureVolumeInputs(target, context, geometry, budget);
        }
        captureGeometry(target, geometry, budget);
        int id = target.entity();
        var shapes = world.getMapper(PhysicsShapesComponent.class).getSafe(id, null);
        boolean linked = false;
        if (shapes != null) {
            for (int i = 0; i < shapes.shapes.size; i++) {
                var shape = shapes.shapes.get(i);
                budget.charge(16L + (shape.geometry == null || shape.geometry.polygonVertices == null
                        ? 0 : shape.geometry.polygonVertices.length));
                geometry.add(new Shape(shape));
                linked |= shape.spatialBlockId > 0;
            }
        }
        boolean staticBody = false;
        if (linked) {
            var body = world.getMapper(PhysicsBodyComponent.class).getSafe(id, null);
            var cache = world.getMapper(PhysicsCompiledFixturesComponent.class).getSafe(id, null);
            geometry.add(cache != null && cache.valid);
            if (body != null) {
                staticBody = body.type == PhysicsBodyComponent.STATIC;
                geometry.add(List.of(new Identity(body), body.type, body.fixedRotation, body.bullet, body.allowSleep,
                        body.gravityScale, body.linearDamping, body.angularDamping));
            }
        }
        var dependencies = new Dependencies(id, entityRef.apply(target.map()), layerRef.apply(target.layer()),
                List.copyOf(refs), List.copyOf(layers), List.copyOf(geometry), linked, staticBody,
                linked && context.sceneMeta() != null ? context.sceneMeta().pixelsPerMeter : 0f);
        return new State(Settings.of(target.tiles()), ids.historyIdOfEntity(id), dependencies);
    }

    private static void captureVolumeInputs(TiledTarget target, SceneEditorContext context,
                                             List<Object> out, Budget budget) {
        var tiles = target.tiles();
        var meta = context.sceneMeta();
        var scene = context.world().getRegistered(games.pixscape.runtime.loading.SceneMetaRuntime.class);
        out.add(List.of(tiles.atlasTag, tiles.data.collisionEnabled, meta.lightingEnabled, meta.forwardLighting,
                meta.physicsEnabled, meta.pixelsPerMeter, scene != null && scene.lightingEnabled));
        var blocks = target.blocks();
        if (blocks != null) {
            out.add(blocks.nextSpatialBlockId);
            for (var wall : blocks.blocks) {
                if (wall.linkedTileRefs != null) {
                    budget.charge(2L * wall.linkedTileRefs.size);
                    for (var cell : wall.linkedTileRefs) {
                        out.add(List.of(tiles.data.getTile(cell.gx, cell.gy),
                                tiles.data.getTileTransformFlags(cell.gx, cell.gy)));
                    }
                }
            }
        }
        for (var surface : tiles.lightingDescriptions) {
            budget.charge(8);
            out.add(surface.assetId);
            var g = surface.geometry;
            if (g != null) {
                budget.charge((long) g.xyz.length + g.uv.length + g.normals.length + g.triangles.length);
                out.add(List.of(g.receiveLight, g.shadowCaster, g.twoSided));
                for (var array : List.of(g.xyz, g.uv, g.normals)) {
                    out.add(array.length);
                    for (float value : array) {
                        out.add(value);
                    }
                }
                out.add(g.triangles.length);
                for (int value : g.triangles) {
                    out.add(value);
                }
            }
            var rounded = surface.rounded;
            if (rounded != null) {
                out.add(List.of(rounded.centerGX, rounded.centerGY, rounded.radiusCells));
                if (rounded.profileXY != null) {
                    budget.charge(rounded.profileXY.length);
                    for (float value : rounded.profileXY) {
                        out.add(value);
                    }
                }
            }
        }
    }

    private static void captureGeometry(TiledTarget target, List<Object> out, Budget budget) {
        // Runtime content revisions cover tile changes. Overrides have no revision of their own.
        var chunks = target.tiles().data.getChunks();
        while (chunks.hasNext()) {
            var chunk = chunks.next();
            if (chunk.spatialOverrides == null) {
                continue;
            }
            budget.charge(chunk.spatialOverrides.length);
            for (int i = 0; i < chunk.spatialOverrides.length; i++) {
                if (chunk.spatialOverrides[i]) {
                    budget.charge(6);
                    out.add(List.of(chunk.chunkX, chunk.chunkY, i, chunk.altitudes[i], chunk.heights[i], chunk.spatialFlags[i]));
                }
            }
        }
        var volumes = target.blocks();
        if (volumes == null) {
            return;
        }
        out.add(new Identity(volumes));
        out.add(volumes.revision);
        for (int i = 0; i < volumes.blocks.size; i++) {
            var b = volumes.blocks.get(i);
            budget.charge(18L + (b.name == null ? 0 : b.name.length()) + (b.linkedTileRefs == null ? 0 : 3L * b.linkedTileRefs.size));
            out.add(List.of(new Identity(b), b.id, b.structureId, java.util.Optional.ofNullable(b.name), b.x, b.y,
                    b.width, b.depth, b.altitude, b.height, b.actorOccluder, b.lightOccluder, b.shadowCaster,
                    b.shadeUnlitFaces, b.silhouetteShadowCaster, b.particleOccluder, b.linkedTileRefsAuthored));
            for (int j = 0; b.linkedTileRefs != null && j < b.linkedTileRefs.size; j++) {
                var tile = b.linkedTileRefs.get(j);
                out.add(List.of(tile.gx, tile.gy, tile.tileAssetId));
            }
        }
        for (int i = 0; i < volumes.links.size; i++) {
            budget.charge(4);
            var link = volumes.links.get(i);
            out.add(List.of(link.firstBlockId, link.firstFace, link.secondBlockId, link.secondFace));
        }
    }

    Map<String, Object> response(String scene, long revision, boolean preview, String proposal) {
        var old = before.values;
        var deps = before.dependencies;
        boolean plane = old.defaultTileAltitude != after.defaultTileAltitude;
        boolean toggle = old.spatialEnabled != after.spatialEnabled;
        var result = new LinkedHashMap<String, Object>();
        result.put("sceneRef", scene);
        result.put("revision", revision);
        result.put("entityRef", ref);
        result.put("mapRef", deps.mapRef);
        result.put("layerRef", deps.layerRef);
        result.put("action", action);
        result.put("previewOnly", preview);
        result.put("changed", !preview && changed());
        result.put("wouldChange", changed());
        result.put("before", old.output());
        result.put("after", after.output());
        result.put("heightFallback", toggle && old.defaultTileHeight <= 0f ? "tile_height" : "none");
        result.put("drawnPlaneChanges", plane);
        result.put("inheritedValuesChange", plane || old.defaultTileHeight != after.defaultTileHeight);
        result.put("linkedPhysicsRecompiled", deps.linked && !toggle && changed());
        result.put("linkedPhysicsReprojected", deps.linked && plane);
        result.put("nativeValidationPending", preview && changed());
        result.put("preserved", List.of("volumes", "absoluteGeometry", "links", "anchors", "overrides", "actorLayer"));
        result.put("affectedRefs", changed() ? List.of(ref) : List.of());
        result.put("dependencyRefs", deps.refs);
        if (preview && changed()) {
            result.put("previewRef", proposal);
        }
        return result;
    }
}
