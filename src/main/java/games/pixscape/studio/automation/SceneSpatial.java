package games.pixscape.studio.automation;

import games.pixscape.studio.history.commands.SpatialActorTransition;
import games.pixscape.studio.history.commands.SpatialActorTransition.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Immutable, session-local proofs and their projection to opaque references. */
final class SceneSpatial {
    record Binding(String ref, long history) {}
    record State(SpatialActorTransition plan, String layer, Map<Integer, Binding> bindings) {}
    record Preview(String ref, long revision, long deadline, State state, List<String> affected) {}
    record Proof(SpatialActorTransition before, State after) {}

    static String action(SpatialActorTransition plan) {
        return plan.action().name().toLowerCase(Locale.ROOT);
    }

    private static Map<String, Object> circle(State state, int key, Circle circle) {
        if (circle == null) {
            return Map.of("mode", "none");
        }
        var local = circle.local();
        return Map.of("mode", circle.owner() == key ? "own" : "inherited", "ownerRef", state.bindings.get(circle.owner()).ref,
                "offsetX", local.offsetX(), "offsetY", local.offsetY(), "radius", local.radius(),
                "altitude", local.altitude(), "worldX", circle.worldX(), "worldY", circle.worldY());
    }

    private static Map<String, Float> pivot(Pivot pivot) {
        return Map.of("x", pivot.x(), "y", pivot.y(), "projectedX", pivot.projectedX(), "projectedY", pivot.projectedY());
    }

    static Map<String, Object> response(String scene, Preview preview, boolean previewOnly) {
        var state = preview.state;
        var plan = state.plan;
        var result = new HashMap<String, Object>();
        result.put("sceneRef", scene);
        result.put("entityRef", state.bindings.get(plan.target()).ref);
        result.put("layerRef", state.layer);
        result.put("action", action(plan));
        result.put("source", plan.source());
        result.put("previewOnly", previewOnly);
        result.put("changed", !previewOnly && plan.changed());
        result.put("wouldChange", plan.changed());
        result.put("revision", preview.revision + (previewOnly ? 0 : 1));
        result.put("before", circle(state, plan.target(), plan.before()));
        result.put("after", circle(state, plan.target(), plan.after()));
        result.put("affectedRefs", preview.affected);
        result.put("dependencyRefs", state.bindings.keySet().stream().sorted()
                .filter(key -> !plan.effects().containsKey(key)).map(key -> state.bindings.get(key).ref).toList());
        if (previewOnly && preview.ref != null) {
            result.put("previewRef", preview.ref);
        }
        var rows = new ArrayList<Map<String, Object>>();
        for (int key : plan.effects().keySet().stream().sorted().toList()) {
            var effect = plan.effects().get(key);
            var row = new HashMap<String, Object>();
            row.put("entityRef", state.bindings.get(key).ref);
            if (plan.before() != null) {
                row.put("ownerBefore", state.bindings.get(plan.before().owner()).ref);
            }
            row.put("ownerAfter", state.bindings.get(plan.after().owner()).ref);
            row.put("discardOverride", key == plan.target() && plan.action() == Action.INHERIT);
            row.put("groundToSprite", effect.convert());
            row.put("initializeVisual", effect.initialize());
            if (effect.before() != null) {
                row.put("pivotBefore", pivot(effect.before()));
            }
            if (effect.after() != null) {
                row.put("pivotAfter", pivot(effect.after()));
            }
            rows.add(Map.copyOf(row));
        }
        result.put("effects", rows);
        return result;
    }
}
