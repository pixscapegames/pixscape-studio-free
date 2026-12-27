package games.pixscape.studio.automation;

import games.pixscape.studio.history.commands.ItemMove;
import games.pixscape.studio.history.commands.ItemMovePreparation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.IntFunction;

/** Strict parsing and a detached view of an Items drop. No world or session retained. */
final class ItemMoves {
    private static final Set<String> FIELDS = Set.of("sceneRef", "expectedRevision", "action", "entityRefs",
            "layerRef", "parentRef", "beforeRef", "afterRef", "previewOnly", "previewRef");

    record Gesture(String scene, long revision, List<String> sources, String layer, String parent,
                   String before, String after) {}

    record Request(Gesture gesture, String confirmation) {}

    private ItemMoves() {}

    static Request parse(Map<String, Object> args) {
        if (args == null || !FIELDS.containsAll(args.keySet()) || !"move".equals(args.get("action"))
                || !(args.get("entityRefs") instanceof List<?> list) || list.isEmpty() || list.size() > 100
                || !(args.getOrDefault("previewOnly", true) instanceof Boolean preview)
                || preview == args.containsKey("previewRef")
                || args.containsKey("layerRef") == args.containsKey("parentRef")
                || args.containsKey("beforeRef") && args.containsKey("afterRef")) {
            throw new IllegalArgumentException();
        }
        for (var entry : args.entrySet()) {
            switch (entry.getKey()) {
                case "previewOnly", "entityRefs", "expectedRevision" -> {}
                default -> reference(entry.getValue());
            }
        }
        long revision = revision(args);
        var sources = list.stream().map(ItemMoves::reference).toList();
        if (Set.copyOf(sources).size() != sources.size()) {
            throw new IllegalArgumentException();
        }
        return new Request(new Gesture(reference(args.get("sceneRef")), revision, sources,
                (String) args.get("layerRef"), (String) args.get("parentRef"),
                (String) args.get("beforeRef"), (String) args.get("afterRef")), (String) args.get("previewRef"));
    }

    static long revision(Map<String, Object> args) {
        Object value = args.get("expectedRevision");
        if (!(value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte)
                || ((Number) value).longValue() < 0) {
            throw new IllegalArgumentException();
        }
        return ((Number) value).longValue();
    }

    static String reference(Object value) {
        if (value instanceof String text && !text.isBlank() && text.length() <= 64) {
            return text;
        }
        throw new IllegalArgumentException();
    }

    static Map<String, Object> pose(ItemMovePreparation.Pose value) {
        return Map.of("x", value.x(), "y", value.y(), "originX", value.originX(), "originY", value.originY(),
                "rotationRad", value.rotation(), "scaleX", value.scaleX(), "scaleY", value.scaleY());
    }

    private static Map<String, Object> placement(ItemMovePreparation.State state, String layer, int rank,
                                                  IntFunction<String> ref) {
        var result = new LinkedHashMap<String, Object>();
        result.put("layerRef", layer);
        result.put("layerRoot", state.parentStableId() == 0);
        if (state.parentStableId() != 0) {
            result.put("parentRef", ref.apply(state.parentStableId()));
        }
        result.put("rank", rank);
        result.put("z", state.z());
        result.put("localPose", pose(state.pose()));
        return result;
    }

    static Map<String, Object> impact(ItemMove.Projection plan, IntFunction<String> ref, IntFunction<String> layer) {
        var roots = new ArrayList<Map<String, Object>>();
        var promotions = new ArrayList<String>();
        var siblings = new ArrayList<Map<String, Object>>();
        var owners = new ArrayList<Map<String, Object>>();
        var initialized = new ArrayList<String>();
        var conversions = new ArrayList<String>();
        var modified = new TreeSet<Integer>();
        var next = new HashMap<Integer, ItemMovePreparation.State>();
        var beforeRanks = new HashMap<Integer, Integer>();
        var afterRanks = new HashMap<Integer, Integer>();
        for (var order : plan.orders()) {
            for (int i = 0; i < order.before().size(); i++) {
                beforeRanks.put(order.before().get(i), i);
            }
            for (int i = 0; i < order.after().size(); i++) {
                afterRanks.put(order.after().get(i), i);
            }
        }
        for (var change : plan.changes()) {
            int id = change.before().stableId();
            modified.add(id);
            next.put(id, change.after());
            if (!change.before().composition() && change.after().composition()) {
                promotions.add(ref.apply(id));
            }
            if (!plan.roots().contains(id) && change.before().z() != change.after().z()) {
                siblings.add(Map.of("entityRef", ref.apply(id), "beforeZ", change.before().z(),
                        "afterZ", change.after().z()));
            }
        }
        for (int id : plan.roots()) {
            var old = plan.state(id);
            var dep = plan.dependencies().get(id);
            roots.add(Map.of("entityRef", ref.apply(id), "worldPose", pose(dep.worldPose()),
                    "before", placement(old, layer.apply(dep.layer()), beforeRanks.get(id), ref),
                    "after", placement(next.getOrDefault(id, old), layer.apply(plan.destinationLayer()),
                            afterRanks.get(id), ref)));
        }
        var covered = new ArrayList<String>();
        for (int id : new TreeSet<>(plan.branch().keySet())) {
            var effect = plan.branch().get(id);
            var old = plan.dependencies().get(id);
            var row = new LinkedHashMap<String, Object>();
            String name = ref.apply(id);
            row.put("entityRef", name);
            if (!plan.roots().contains(id)) {
                covered.add(name);
            }
            if (old.owner() != 0) {
                row.put("beforeRef", ref.apply(old.owner()));
            }
            if (effect.owner() != 0) {
                row.put("afterRef", ref.apply(effect.owner()));
            }
            owners.add(row);
            if (effect.convert()) {
                conversions.add(name);
                modified.add(id);
            }
            if (effect.initializes()) {
                initialized.add(name);
                modified.add(id);
            }
        }
        return Map.of("roots", roots, "coveredDescendants", covered, "promotions", promotions,
                "renumbered", siblings, "spatialOwners", owners, "initialized", initialized,
                "groundToSprite", conversions, "modified", modified.stream().map(ref::apply).toList(),
                "dependencies", plan.dependencies().keySet().stream().sorted().map(ref::apply).toList(),
                "layers", plan.layers().keySet().stream().sorted().map(layer::apply).toList());
    }

    // Count variable values, not schema keys. Opaque handles may occur in multiple response fields.
    static long units(Object value) {
        if (value instanceof Map<?, ?> map) {
            return units(map.values());
        }
        if (value instanceof Iterable<?> values) {
            long cost = 0;
            for (Object item : values) {
                cost += units(item);
            }
            return cost;
        }
        return value instanceof String text ? text.length() : 1;
    }
}
