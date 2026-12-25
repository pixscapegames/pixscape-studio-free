package games.pixscape.studio.automation;

import com.artemis.Aspect;
import com.artemis.World;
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
        return rows.stream().skip(page.offset()).limit(page.limit()).map(this::summary).toList();
    }

    private void reference(Map<String, Object> out, String key, int id) {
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
        return Map.copyOf(out);
    }

    private void visibility(Map<String, Object> out, String key, int id) {
        var visibility = world().getMapper(VisibilityComponent.class).getSafe(id, null);
        if (visibility != null) {
            out.put(key, visibility.visible);
        }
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
        var detail = new LinkedHashMap<>(summary(row(id)));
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
