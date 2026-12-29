package games.pixscape.studio.automation;

import games.pixscape.studio.service.physics.PhysicsJointState;

import com.artemis.Aspect;
import com.artemis.World;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.tiled.TiledLayerData;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.studio.service.property.LightProperty;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.GameObjectCompositionSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.studio.automation.StudioAutomation.Filter;
import games.pixscape.studio.automation.StudioAutomation.Page;
import games.pixscape.studio.automation.StudioAutomation.Position;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.helper.AuthoredGeometryTransform;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.CanvasView.Bounds;
import games.pixscape.studio.service.EntityPlacementService;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.IntConsumer;

import static games.pixscape.studio.automation.DisplayLabel.label;
import static games.pixscape.studio.automation.SceneReferences.stable;
import static games.pixscape.studio.automation.StudioAutomation.require;

/** Cold snapshots only. No selection reconciliation, topology rebuild or identity allocation. */
record SceneInspection(SceneEditorContext context, String sceneRef, StudioAutomation.Layer active,
                       SceneReferences refs, SceneReferences layers, StudioImages images) {
    private record Row(int id, int layer, int z, int stable) {}
    private static final Comparator<Row> ORDER = Comparator.comparingInt(Row::layer).reversed()
            .thenComparingInt(Row::z).thenComparingInt(Row::stable);

    private Map<String, Object> result() {
        var out = new LinkedHashMap<String, Object>();
        out.put("sceneRef", sceneRef);
        out.put("revision", context.historyManager().getMutationRevision());
        return out;
    }

    private Map<String, Object> result(Page page, int count) {
        var out = result();
        out.put("offset", page.offset());
        out.put("limit", page.limit());
        out.put("total", count);
        if (count - page.offset() > page.limit()) {
            out.put("nextOffset", page.offset() + page.limit());
        }
        return out;
    }

    private World world() {
        return context.world();
    }

    boolean editable(int id) {
        return stable(context, id) > 0 && world().getMapper(PixscapeIdentityComponent.class).has(id)
                && !world().getMapper(LayerComponent.class).has(id)
                && (world().getMapper(EntityIndexComponent.class).has(id)
                || world().getMapper(PhysicsJointComponent.class).has(id));
    }

    private int visit(IntConsumer visitor) {
        var ids = world().getAspectSubscriptionManager().get(Aspect.all(PixscapeIdentityComponent.class)
                .exclude(LayerComponent.class)).getEntities();
        int count = 0;
        for (int i = 0; i < ids.size(); i++) {
            int id = ids.get(i);
            if (editable(id)) {
                count++;
                visitor.accept(id);
            }
        }
        return count;
    }

    int total() {
        return visit(id -> {});
    }

    private int layerIndex(int id) {
        return context.layerService().getPublishedEffectiveLayerIndex(id);
    }

    private boolean isMap(int id) {
        return world().getMapper(TiledMapComponent.class).has(id)
                || (world().getMapper(TiledLayerComponent.class).has(id)
                && !world().getMapper(TiledMapLayerComponent.class).has(id)
                && !world().getMapper(GameObjectMemberComponent.class).has(id));
    }

    Map<String, Object> layers(Page page, boolean includeProperties) {
        var list = context.layerService().getLayerUIs();
        int[] counts = new int[list.size];
        int[] maps = new int[list.size];
        visit(id -> {
            int index = layerIndex(id);
            if (index >= 0 && index < counts.length) {
                counts[index]++;
                if (isMap(id)) {
                    maps[index]++;
                }
            }
        });
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = list.size - 1 - page.offset(); i >= 0 && rows.size() < page.limit(); i--) {
            var ui = list.get(i);
            int id = ui.layerEntityId();
            var layer = world().getMapper(LayerComponent.class).get(id);
            String ref = layers.issueLayer(context, stable(context, id));
            var row = new LinkedHashMap<String, Object>(Map.of("layerRef", ref, "index", ui.index(), "name", label(ui.name()),
                    "visible", ui.visible(), "locked", ui.locked(), "spatialEnabled", layer.spatialEnabled,
                    "active", active != null && ref.equals(active.layerRef()),
                    "entityCount", counts[i], "tiledMapCount", maps[i]));
            if (includeProperties) {
                row.put("properties", SceneLayers.describe(context, id));
            }
            rows.add(row);
        }
        var out = result(page, list.size);
        out.put("layers", List.copyOf(rows));
        return Map.copyOf(out);
    }

    private String kind(int id) {
        if (isMap(id)) {
            return "TILED_MAP";
        }
        if (world().getMapper(TiledMapLayerComponent.class).has(id)) {
            return "TILED_LAYER";
        }
        if (world().getMapper(PhysicsJointComponent.class).has(id)) {
            return "PHYSICS_JOINT";
        }
        var meta = world().getMapper(EntityMetaComponent.class).getSafe(id, null);
        return meta == null || meta.kind == null ? "UNKNOWN" : meta.kind.name();
    }

    private String name(int id) {
        String name = world().getMapper(PixscapeIdentityComponent.class).get(id).name;
        return name == null ? "" : label(name);
    }

    private Row row(int id) {
        var index = world().getMapper(EntityIndexComponent.class).getSafe(id, null);
        return new Row(id, layerIndex(id), index != null ? index.zIndex : 0, stable(context, id));
    }

    Map<String, Object> entities(Filter filter, Page page) {
        int layer = filter.layerRef() == null ? -1 : layers.resolveLayer(context, filter.layerRef());
        require(layer < 0 || context.layerService().isLayerEntity(layer), "INVALID_REFERENCE");
        String text = filter.nameContains() == null ? null : filter.nameContains().toLowerCase(Locale.ROOT);
        var matches = new ArrayList<Row>();
        visit(id -> {
            if ((filter.kind() == null || kind(id).equalsIgnoreCase(filter.kind()))
                    && (text == null || name(id).toLowerCase(Locale.ROOT).contains(text))
                    && (layer < 0 || context.layerService().getLayerEntity(layerIndex(id)) == layer)) {
                matches.add(row(id));
            }
        });
        var out = result(page, matches.size());
        out.put("entities", summaries(matches, page));
        return Map.copyOf(out);
    }

    private List<Map<String, Object>> summaries(List<Row> rows, Page page) {
        rows.sort(ORDER);
        return rows.stream().skip(page.offset()).limit(page.limit()).map(row -> Map.copyOf(summary(row))).toList();
    }

    void reference(Map<String, Object> out, String key, int id) {
        if (editable(id)) {
            out.put(key, refs.issue(stable(context, id)));
        }
    }

    Map<String, Object> selection(Page page) {
        var selection = context.selectionService();
        var ids = selection.getSelectionSnapshot();
        var rows = new ArrayList<Row>();
        for (int i = 0; i < ids.size; i++) {
            if (editable(ids.get(i))) {
                rows.add(row(ids.get(i)));
            }
        }
        var out = result(page, rows.size());
        out.put("entities", summaries(rows, page));
        out.put("editingMode", context.sceneSubmode().name());
        out.put("entityEditMode", selection.peekEntityEditMode().name());
        if (active != null) {
            out.put("activeLayer", active);
        }
        int first = selection.getFirstSelectedEntityId();
        if (ids.contains(first)) {
            reference(out, "primaryRef", first);
        }
        reference(out, "tiledTargetRef", selection.peekTiledMapEditingTarget());
        var tiles = context.spatialTileSelectionService();
        if (tiles.hasSelection()) {
            out.put("cells", Map.of("count", tiles.getCellCount(), "minX", tiles.getMinGx(), "minY", tiles.getMinGy(),
                    "maxX", tiles.getMaxGx(), "maxY", tiles.getMaxGy()));
            reference(out, "cellMapRef", tiles.getMapEntityId());
        }
        var blocks = context.spatialBlockSelectionService();
        out.put("blockCount", blocks.selectedBlockCount());
        reference(out, "blockMapRef", blocks.getEditingMapEntityId());
        var physics = context.physicsSelectionService();
        out.put("shapeSelected", physics.hasSelectedShape());
        out.put("jointSelected", physics.hasSelectedJoint());
        reference(out, "bodyRef", physics.getFocusedBodyEid());
        reference(out, "jointRef", physics.getSelectedJointEid());
        return Map.copyOf(out);
    }

    // Build locally and freeze only the final row, after any detail fields have been added.
    private Map<String, Object> summary(Row row) {
        int id = row.id();
        var out = new LinkedHashMap<String, Object>();
        out.put("entityRef", refs.issue(row.stable()));
        out.put("name", name(id));
        out.put("kind", kind(id));
        if (world().getMapper(EntityIndexComponent.class).has(id)) {
            out.put("zIndex", row.z());
        }
        int layer = context.layerService().getLayerEntity(row.layer());
        int stable = stable(context, layer);
        if (stable > 0) {
            out.put("layerRef", layers.issueLayer(context, stable));
            out.put("layerIndex", row.layer());
            visibility(out, "layerVisible", layer);
        }
        visibility(out, "visible", id);
        out.put("editorVisible", context.layerService().isPublishedContentVisible(id)
                && context.layerService().isTiledEditorVisible(id));
        var member = world().getMapper(GameObjectMemberComponent.class).getSafe(id, null);
        if (member != null) {
            reference(out, "parentRef", context.identityRegistry().findByStableId(member.parentStableId));
        }
        var transform = world().getMapper(TransformComponent.class).getSafe(id, null);
        if (transform != null) {
            out.put("localPosition", new Position(transform.x, transform.y));
            if (member == null) {
                out.put("worldPosition", out.get("localPosition"));
            } else {
                var hierarchy = world().getSystem(GameObjectHierarchySystem.class);
                if (hierarchy != null && hierarchy.worldTransforms().isResolved(id)) {
                    var pose = AuthoredGeometryTransform.resolvedPose(world(), id, new TransformComponent());
                    out.put("worldPosition", new Position(pose.x, pose.y));
                }
            }
        }
        return out;
    }

    private void visibility(Map<String, Object> out, String key, int id) {
        var visibility = world().getMapper(VisibilityComponent.class).getSafe(id, null);
        if (visibility != null) {
            out.put(key, visibility.visible);
        }
    }

    Map<String, Object> physics(String view, String entityRef, String shapeRef, String jointRef, Page page,
                                Map<String, PhysicsShapeReferences> shapes, Map<String, TiledVolumes> volumes,
                                Map<List<?>, List<?>> pages) {
        boolean scene = "scene".equals(view);
        boolean bodies = "bodies".equals(view);
        boolean fixtures = "shapes".equals(view);
        boolean joints = "joints".equals(view);
        require((scene || bodies || fixtures || joints) && (!scene || entityRef == null && page.offset() == 0)
                && (!fixtures || entityRef != null) && (shapeRef == null || fixtures && page.offset() == 0)
                && (jointRef == null || joints && entityRef == null && page.offset() == 0), "INVALID_QUERY");
        var meta = context.sceneMeta();
        require(meta != null, "BUSY");
        float ppm = meta.pixelsPerMeter;
        require(Float.isFinite(ppm) && ppm > 0, "INVALID_PPM");
        require(Float.isFinite(meta.gravityX) && Float.isFinite(meta.gravityY), "INVALID_PHYSICS");
        var out = result();
        out.put("view", view);
        out.put("physicsEnabled", meta.physicsEnabled);
        out.put("pixelsPerMeter", ppm);
        out.put("gravity", new Position(meta.gravityX, meta.gravityY));
        out.put("doSleep", meta.doSleep);
        if (scene) {
            var subscriptions = world().getAspectSubscriptionManager();
            out.put("bodyCount", subscriptions.get(Aspect.all(PhysicsBodyComponent.class)).getEntities().size());
            out.put("jointCount", subscriptions.get(Aspect.all(PhysicsJointComponent.class)).getEntities().size());
            return Map.copyOf(out);
        }
        int owner = entityRef == null ? -1 : resolveEntity(entityRef);
        require(owner < 0 || world().getMapper(PhysicsBodyComponent.class).has(owner), "BODY_REQUIRED");
        var rows = new ArrayList<Map<String, Object>>();
        int total;
        List<?> membership;
        try {
            if (fixtures) {
                out.put("entityRef", entityRef);
                var collection = world().getMapper(PhysicsShapesComponent.class).getSafe(owner, null);
                var index = shapeIndex(shapes, entityRef, collection, shapeRef, page);
                if (shapeRef != null) {
                    var shape = index == null ? null : index.resolve(collection, shapeRef);
                    require(shape != null, "INVALID_REFERENCE");
                    rows.add(physicsShape(shape, shapeRef, entityRef, owner, ppm, volumes));
                    total = 1;
                } else {
                    total = collection == null ? 0 : collection.shapes.size;
                    for (int i = page.offset(); i < total && page.includes(i); i++) {
                        rows.add(physicsShape(collection.shapes.get(i), index.reference(i), entityRef, owner, ppm, volumes));
                    }
                }
                membership = index == null ? List.of() : List.of(index);
            } else {
                var ids = physicsEntities(bodies, owner, jointRef);
                total = ids.size();
                membership = bodies ? ids.stream().map(id -> stable(context, id)).toList()
                        : ids.stream().map(id -> refs.issueJoint(context, id)).toList();
                for (int i = page.offset(); i < total && page.includes(i); i++) {
                    int id = ids.get(i);
                    rows.add(bodies ? PhysicsInspection.body(world(), id, physicsBodyRef(id), name(id))
                            : PhysicsJointState.joint(world(), id, refs.issueJoint(context, id), ppm,
                                    this::physicsBodyRef, joint -> refs.issueJoint(context, joint)));
                }
            }
        } catch (IllegalStateException invalid) {
            throw new StudioAutomation.Failure("INVALID_PHYSICS");
        }
        if (shapeRef == null && jointRef == null) {
            var key = List.of(view, entityRef == null ? "" : entityRef);
            var version = List.of(Map.copyOf(out), membership);
            require(page.offset() == 0 || version.equals(pages.get(key)), "RESTART_PAGINATION");
            pages.put(key, version);
            if (pages.size() > 16) {
                pages.remove(pages.keySet().iterator().next());
            }
        }
        out.putAll(result(page, total));
        out.put(view, List.copyOf(rows));
        return Map.copyOf(out);
    }

    private List<Integer> physicsEntities(boolean bodies, int owner, String jointRef) {
        if (bodies && owner >= 0) {
            return List.of(owner);
        }
        if (jointRef != null) {
            return List.of(refs.resolveJoint(context, jointRef));
        }
        // One cold collection visit. Filter connected joints without scanning per body.
        var aspect = bodies ? Aspect.all(PhysicsBodyComponent.class) : Aspect.all(PhysicsJointComponent.class);
        var live = world().getAspectSubscriptionManager().get(aspect).getEntities();
        require(live.size() <= 65536, "DATA_LIMIT");
        var ids = new ArrayList<Integer>();
        var jointMapper = world().getMapper(PhysicsJointComponent.class);
        for (int i = 0; i < live.size(); i++) {
            int id = live.get(i);
            if (bodies) {
                require(editable(id) && world().getMapper(PhysicsBodyComponent.class).has(id), "BUSY");
            } else {
                var joint = jointMapper.getSafe(id, null);
                require(joint != null, "BUSY");
                if (owner >= 0 && joint.aEid != owner && joint.bEid != owner) {
                    continue;
                }
            }
            ids.add(id);
        }
        return ids;
    }

    List<String> shapeRefs(int entity, String ref, Map<String, PhysicsShapeReferences> shapes) {
        var sources = world().getMapper(PhysicsShapesComponent.class).get(entity);
        var index = shapeIndex(shapes, ref, sources, null, new Page(0, 100));
        var result = new ArrayList<String>();
        for (int i = 0; i < sources.shapes.size; i++) {
            result.add(index.reference(i));
        }
        return List.copyOf(result);
    }

    private static PhysicsShapeReferences shapeIndex(Map<String, PhysicsShapeReferences> shapes, String ref,
                                                       PhysicsShapesComponent collection, String shapeRef, Page page) {
        if (collection == null) {
            shapes.remove(ref);
            return null;
        }
        require(collection.shapes.size <= 65536, "DATA_LIMIT");
        var index = shapes.get(ref);
        if (shapeRef == null && (index == null || !index.matches(collection))) {
            shapes.remove(ref);
            require(page.offset() == 0, "RESTART_PAGINATION");
            index = new PhysicsShapeReferences(collection, StudioAutomation::reference);
            shapes.put(ref, index);
            if (shapes.size() > 8) {
                shapes.remove(shapes.keySet().iterator().next());
            }
        }
        return index;
    }

    private String physicsBodyRef(int id) {
        require(editable(id) && world().getMapper(PhysicsBodyComponent.class).has(id), "BUSY");
        return refs.issue(stable(context, id));
    }

    private Map<String, Object> physicsShape(PhysicsShapeData shape, String shapeRef, String ref, int owner,
                                             float ppm, Map<String, TiledVolumes> volumes) {
        require(shape.spatialBlockId > 0 || shape.geometry == null || shape.geometry.polygonVertexCount <= 100,
                "DATA_LIMIT");
        return PhysicsInspection.shape(shape, shapeRef, ppm, block -> {
            var blocks = world().getMapper(SpatialBlocksComponent.class).getSafe(owner, null);
            require(blocks != null, "INVALID_PHYSICS");
            var index = volumes.get(ref);
            if (index == null || !index.matches(blocks)) {
                tiled(ref, "volumes", null, null, new Page(0, 1), volumes, new LinkedHashMap<>());
                index = volumes.get(ref);
            }
            try {
                return index.reference(blocks, block);
            } catch (IllegalArgumentException missing) {
                throw new StudioAutomation.Failure("INVALID_PHYSICS");
            }
        });
    }

    Map<String, Object> tiled(String ref, String view, Map<?, ?> rect, String volumeRef, Page page,
                              Map<String, TiledVolumes> volumes, Map<List<?>, List<?>> pages) {
        require(("cells".equals(view) == (rect != null)) && (volumeRef == null || "volumes".equals(view)),
                "INVALID_QUERY");
        int id = resolveEntity(ref);
        TiledTarget target;
        try {
            target = TiledTarget.resolve(context, id);
        } catch (IllegalArgumentException invalid) {
            throw new StudioAutomation.Failure("INVALID_TILE_LAYER");
        } catch (IllegalStateException pending) {
            throw new StudioAutomation.Failure("BUSY");
        }
        var out = result();
        var data = target.tiles().data;
        var blocks = target.blocks();
        int collection = blocks == null ? 0 : blocks.revision;
        int count = blocks == null ? 0 : blocks.blocks.size;
        out.put("entityRef", ref);
        out.put("view", view);
        reference(out, "mapRef", target.map());
        out.put("layerRef", layers.issueLayer(context, stable(context, target.layer())));
        out.put("contentRevision", data.contentRevision());
        out.put("contentStateRevision", data.contentStateRevision());
        out.put("volumeRevision", collection);
        out.put("volumeCount", count);
        out.put("spatialEnabled", data.spatialEnabled);
        out.put("defaultTileAltitude", data.defaultTileAltitude);
        out.put("defaultTileHeight", data.defaultTileHeight);
        out.put("projection", data.projection.name());
        out.put("origin", new Position(data.originX, data.originY));
        if ("summary".equals(view)) {
            var map = world().getMapper(TiledMapComponent.class).get(target.map());
            out.put("mapWidth", map.width);
            out.put("mapHeight", map.height);
            out.put("widthCells", data.mapWidth);
            out.put("heightCells", data.mapHeight);
            out.put("tileWidth", data.tileWidth);
            out.put("tileHeight", data.tileHeight);
            out.put("chunkSize", data.chunkSize);
            out.put("visible", target.visible());
            out.put("locked", target.locked());
            out.put("collisionEnabled", data.collisionEnabled);
            var rejection = games.pixscape.runtime.service.SpatialScenePolicy.tiledActivationRejection(world(), id);
            out.put("activationAllowed", rejection == null && !target.locked());
            if (rejection != null) {
                out.put("activationRejection", rejection);
                reference(out, "conflictingMapRef", target.conflictingMap(context));
            } else if (target.locked()) {
                out.put("activationRejection", "The scene layer is locked.");
            }
            return Map.copyOf(out);
        }

        // A continuation must follow a first page in this session for exactly this window.
        var key = List.of(ref, view, rect == null ? Map.of() : Map.copyOf(rect), volumeRef == null ? "" : volumeRef);
        var version = List.of(Map.copyOf(out), data.mapWidth, data.mapHeight, data.tileWidth, data.tileHeight);
        require(page.offset() == 0 || version.equals(pages.get(key)), "RESTART_PAGINATION");
        int total;
        if ("cells".equals(view)) {
            total = cells(data, rect, page, out);
        } else {
            require("volumes".equals(view), "INVALID_QUERY");
            var index = volumes.get(ref);
            if (blocks == null) {
                volumes.remove(ref);
                require(volumeRef == null, "INVALID_REFERENCE");
                out.put("volumes", List.of());
                total = 0;
            } else {
                require((long) count + blocks.links.size <= 65536, "DATA_LIMIT");
                try {
                    if (index == null || !index.matches(blocks)) {
                        require(page.offset() == 0, "RESTART_PAGINATION");
                        index = new TiledVolumes(blocks, StudioAutomation::reference);
                        volumes.put(ref, index);
                        if (volumes.size() > 8) {
                            volumes.remove(volumes.keySet().iterator().next());
                        }
                    }
                    var shapes = world().getMapper(PhysicsShapesComponent.class).getSafe(id, null);
                    total = index.page(out, blocks, shapes, volumeRef, page.offset(), page.limit());
                } catch (IllegalArgumentException expired) {
                    throw new StudioAutomation.Failure("INVALID_REFERENCE");
                } catch (IllegalStateException pending) {
                    volumes.remove(ref);
                    throw new StudioAutomation.Failure("BUSY");
                }
            }
        }
        pages.put(key, version);
        if (pages.size() > 64) {
            pages.remove(pages.keySet().iterator().next());
        }
        out.putAll(result(page, total));
        return Map.copyOf(out);
    }

    private static int cells(TiledLayerData data, Map<?, ?> rect, Page page, Map<String, Object> out) {
        int x = coordinate(rect, "x");
        int y = coordinate(rect, "y");
        int width = coordinate(rect, "width");
        int height = coordinate(rect, "height");
        require(rect.size() == 4 && width > 0 && height > 0 && width <= data.mapWidth - x
                && height <= data.mapHeight - y, "INVALID_RECT");
        require((long) width * height <= 65536, "DATA_LIMIT");
        int total = width * height;
        var rows = new ArrayList<Map<String, Object>>();
        float[] vertices = new float[8];
        for (int i = page.offset(); i < total && page.includes(i); i++) {
            int gx = x + i % width;
            int gy = y + i / width;
            var chunk = data.getChunk(gx / data.chunkSize, gy / data.chunkSize);
            require(chunk != null, "BUSY");
            data.tileToCellVertices(gx, gy, vertices);
            var corners = new ArrayList<Position>(4);
            for (int j = 0; j < 8; j += 2) {
                require(Float.isFinite(vertices[j]) && Float.isFinite(vertices[j + 1]), "PROJECTION_UNAVAILABLE");
                corners.add(new Position(vertices[j], vertices[j + 1]));
            }
            int flags = Byte.toUnsignedInt(chunk.getTransformFlags(gx % data.chunkSize, gy % data.chunkSize));
            rows.add(Map.of("x", gx, "y", gy, "occupied", data.getTile(gx, gy) > 0,
                    "override", data.hasTileSpatialOverride(gx, gy), "altitude", data.getTileAltitude(gx, gy),
                    "height", data.getTileHeight(gx, gy), "spatialFlags", data.getTileSpatialFlags(gx, gy),
                    "transformFlags", flags, "vertices", corners));
        }
        out.put("cells", rows);
        return total;
    }

    static int coordinate(Map<?, ?> rect, String field) {
        Object value = rect.get(field);
        require(value instanceof Number number && number.doubleValue() == number.intValue()
                && number.intValue() >= 0, "INVALID_RECT");
        return ((Number) value).intValue();
    }

    int resolveEntity(String ref) {
        int id = refs.resolve(context, ref);
        require(editable(id), "INVALID_REFERENCE");
        return id;
    }

    Bounds framingBounds(String ref, List<String> emitterPoints) {
        int id = resolveEntity(ref);
        var type = kind(id);
        boolean emitter = type.equals("PARTICLE");
        boolean group = type.equals("GAME_OBJECT");
        require(emitter || group || type.equals("SPRITE") || type.equals("ANIMATION"), "UNSUPPORTED_TARGET");
        var world = world();
        var hierarchy = world.getSystem(GameObjectHierarchySystem.class);
        var composition = world.getSystem(GameObjectCompositionSystem.class);
        var dirty = world.getSystem(DirtyTrackerSystem.class);
        require(context.hasCurrentGeometry() && hierarchy != null && hierarchy.worldTransforms().isResolved(id)
                && composition != null && id < composition.state().hierarchyVisible.length
                && (dirty == null || dirty.geomSub(id) == 0), "BOUNDS_UNAVAILABLE");
        var layers = context.layerService();
        int layer = layers.getLayerEntity(layers.getPublishedEffectiveLayerIndex(id));
        require(layer >= 0 && world.getEntityManager().isActive(layer), "BOUNDS_UNAVAILABLE");
        require(layers.isPublishedContentVisible(id) && layers.isTiledEditorVisible(id), "TARGET_HIDDEN");
        if (emitter) {
            var transforms = hierarchy.worldTransforms();
            float x = transforms.x[id];
            float y = transforms.y[id];
            require(world.getMapper(ParticleEmitterComponent.class).has(id)
                    && Float.isFinite(x) && Float.isFinite(y), "BOUNDS_UNAVAILABLE");
            emitterPoints.add(ref);
            return new Bounds(x, y, x, y);
        }
        require(group == world.getMapper(GameObjectComponent.class).has(id)
                && (group || composition.contributesDrawableBounds(id)), "BOUNDS_UNAVAILABLE");
        var b = EntityPlacementService.publishedBounds(world, id);
        require(b != null && Float.isFinite(b.left()) && Float.isFinite(b.right())
                && Float.isFinite(b.bottom()) && Float.isFinite(b.top())
                && b.left() <= b.right() && b.bottom() <= b.top(), "BOUNDS_UNAVAILABLE");
        return new Bounds(b.left(), b.bottom(), b.right(), b.top());
    }

    Map<String, Object> entity(String ref) {
        int id = resolveEntity(ref);
        var detail = summary(row(id));
        var transform = world().getMapper(TransformComponent.class).getSafe(id, null);
        if (transform != null) {
            detail.put("origin", new Position(transform.originX, transform.originY));
            detail.put("scale", new Position(transform.scaleX, transform.scaleY));
            detail.put("rotationRad", transform.rotationRad);
            // StudioDisplayOffsetResolver and CoordSpaces disable parallax in authoring mode.
            detail.put("displayOffset", new Position(0, 0));
        }
        var size = world().getMapper(DimensionsComponent.class).getSafe(id, null);
        if (size != null) {
            detail.put("width", size.width);
            detail.put("height", size.height);
        }
        var asset = world().getMapper(AssetRefComponent.class).getSafe(id, null);
        if (asset != null) {
            images.describe(asset.assetId, detail);
        }
        describeType(id, detail);
        var out = result();
        out.put("entity", Map.copyOf(detail));
        return Map.copyOf(out);
    }

    private void describeType(int id, Map<String, Object> detail) {
        var map = world().getMapper(TiledMapComponent.class).getSafe(id, null);
        var tiles = world().getMapper(TiledLayerComponent.class).getSafe(id, null);
        if (map != null || tiles != null) {
            var projection = map != null ? map.projection : tiles.projection;
            if (projection != null) {
                detail.put("projection", projection.name());
            }
            detail.put("widthCells", map != null ? map.width : tiles.mapWidthCells);
            detail.put("heightCells", map != null ? map.height : tiles.mapHeightCells);
            detail.put("tileWidth", map != null ? map.tileWidth : tiles.tileWidth);
            detail.put("tileHeight", map != null ? map.tileHeight : tiles.tileHeight);
        }
        if (tiles != null) {
            detail.put("spatialEnabled", tiles.spatialEnabled);
        }
        var sublayer = world().getMapper(TiledMapLayerComponent.class).getSafe(id, null);
        if (sublayer != null && sublayer.kind != null) {
            detail.put("tiledLayerKind", sublayer.kind.name());
        }
        var animation = world().getMapper(AnimationComponent.class).getSafe(id, null);
        if (animation != null) {
            if (animation.currentClip != null) {
                detail.put("clip", label(animation.currentClip));
            }
            detail.put("fps", animation.fps);
            detail.put("loop", animation.loop);
            detail.put("playing", animation.playing);
        }
        var particle = world().getMapper(ParticleEmitterComponent.class).getSafe(id, null);
        if (particle != null) {
            detail.put("autoStart", particle.autoStart);
            detail.put("loop", particle.looping);
            detail.put("paused", particle.paused);
        }
        var point = world().getMapper(PointLightComponent.class).getSafe(id, null);
        var cone = world().getMapper(ConeLightComponent.class).getSafe(id, null);
        if (point != null || cone != null) {
            detail.put("intensity", point != null ? point.intensity : cone.intensity);
            detail.put("radius", point != null ? point.radius : cone.radius);
            detail.put("enabled", point != null ? point.enabled : cone.enabled);
        }
        if (cone != null) {
            detail.put("coneAngleDeg", cone.coneAngleDeg);
            var transform = world().getMapper(TransformComponent.class).getSafe(id, null);
            detail.put("rotationDeg", transform == null ? cone.rotationDeg : LightProperty.rotationDegrees(transform));
        }
        var joint = world().getMapper(PhysicsJointComponent.class).getSafe(id, null);
        if (joint != null) {
            detail.put("jointType", joint.type);
        }
    }
}
