package games.pixscape.studio.service.gameobject;

import games.pixscape.studio.history.commands.SpatialInsertion;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.asset.ModelResources;
import games.pixscape.studio.service.property.LayerPropertyService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Value-only placement evidence. Never retain the loaded asset or an editor object across calls. */
public record InstancePlan(GameObjectCatalog.Entry source, ModelResources resources,
                           Map<String, ModelResources.FileProof> files, int layer, LayerPropertyService.State properties,
                           boolean physics, float ppm, boolean lighting, boolean forward, int activeLights,
                           boolean legacy, GameObjectInspection.Pose pose, int entities, int bodies,
                           int shapes, int joints, int lights, List<String> footprints, List<String> representations,
                           SpatialInsertion.Evidence insertion) {
    public static InstancePlan prepare(SceneEditorContext context, GameObjectAssetService service,
                                       GameObjectModel.Decoded decoded, GameObjectCatalog.Entry source,
                                       ModelResources resources, Map<String, ModelResources.FileProof> files,
                                       int layer, LayerPropertyService.State properties, float x, float y,
                                       SpatialInsertion insertion) {
        var model = decoded.model();
        var meta = context.sceneMeta();
        int bodies = 0;
        int shapes = 0;
        int lights = 0;
        var footprints = new ArrayList<String>();
        var representations = new ArrayList<String>();
        for (var item : model.items()) {
            if (!item.body().equals("NONE")) {
                bodies++;
            }
            shapes += item.shapes().size();
            if (item.role().visual().endsWith("_LIGHT")) {
                lights++;
            }
            if (item.footprint()) {
                footprints.add("n" + item.key());
            }
            if (item.representation()) {
                representations.add("n" + item.key());
            }
        }
        checkLimits(model.items().size(), shapes, model.joints().size(), resources.sources().size());
        var root = model.items().getFirst().local();
        var pose = new GameObjectInspection.Pose(root.x() + (x - root.x()), root.y() + (y - root.y()),
                root.originX(), root.originY(), root.scaleX(), root.scaleY(), root.rotationRad());
        if (!Float.isFinite(pose.x()) || !Float.isFinite(pose.y())) {
            throw new IllegalArgumentException("Invalid placement.");
        }
        var history = context.historyManager();
        int additional = service.prepareRoot(decoded.asset(), layer);
        service.checkPlacementScale(decoded.asset(), meta.pixelsPerMeter);
        return new InstancePlan(source, resources, files, layer, properties, meta.physicsEnabled, meta.pixelsPerMeter,
                meta.lightingEnabled, meta.forwardLighting, history.activeLightCount(),
                history.requiresLegacyCreation(additional), pose, model.items().size(), bodies, shapes,
                model.joints().size(), lights, List.copyOf(footprints), List.copyOf(representations),
                insertion == null ? null : insertion.evidence());
    }

    static void checkLimits(int entities, int shapes, int joints, int resources) {
        GameObjectInspection.limit(entities <= 100 && shapes <= 100 && joints <= 100 && resources <= 100);
    }

    public Map<String, Object> impact() {
        var result = new java.util.LinkedHashMap<String, Object>();
        result.putAll(Map.of("entities", entities, "bodies", bodies, "shapes", shapes, "joints", joints, "lights", lights,
                "legacySwitch", legacy, "footprints", footprints, "representations", representations,
                "resources", resources.sources().stream().map(s -> Map.of("name", s.label(),
                        "type", s.frames() > 0 ? "ANIMATION" : "IMAGE", "frames", s.frames())).toList()));
        if (insertion != null) {
            result.put("inherited", insertion.inherited());
            result.put("initialized", insertion.initialized().stream().map(id -> "n" + id).toList());
            result.put("groundToSprite", insertion.converted().stream().map(id -> "n" + id).toList());
        }
        return result;
    }
}
