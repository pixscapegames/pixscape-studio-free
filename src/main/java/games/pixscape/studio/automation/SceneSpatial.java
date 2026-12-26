package games.pixscape.studio.automation;

import games.pixscape.studio.history.commands.SpatialActorTransition;
import games.pixscape.studio.history.commands.SpatialLayerTransition;
import games.pixscape.studio.service.property.LayerPropertyService;
import games.pixscape.studio.history.commands.SpatialActorTransition.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Immutable, session-local proofs and their projection to opaque references. */
final class SceneSpatial {
    record Binding(String ref, long history, boolean hidden) {}
    record State(SpatialActorTransition plan, SpatialLayerTransition role, String layer,
                 LayerPropertyService.State properties, Map<Integer, Binding> bindings) {
        State {
            if ((plan == null) == (role == null)) {
                throw new IllegalArgumentException("Expected a single spatial transition.");
            }
        }

        boolean changed() {
            return role == null ? plan.changed() : role.changed();
        }

        String action() {
            return role == null ? plan.action().name().toLowerCase(Locale.ROOT) : role.after() ? "enable" : "disable";
        }

        Map<Integer, Effect> effects() {
            return role == null ? plan.effects() : role.effects();
        }

        boolean sameModel(State other) {
            return layer.equals(other.layer) && java.util.Objects.equals(properties, other.properties)
                    && java.util.Objects.equals(plan, other.plan) && (role == null ? other.role == null
                    : other.role != null && !role.changed() && role.target() == other.role.target()
                    && role.index() == other.role.index() && role.before() == other.role.before()
                    && role.other() == other.role.other() && role.dependencies().equals(other.role.dependencies()));
        }

        boolean applied(State other) {
            return layer.equals(other.layer) && java.util.Objects.equals(properties, other.properties)
                    && (role == null ? plan.applied(other.plan) : role.applied(other.role));
        }
    }
    record Preview(String ref, long revision, long deadline, State state, List<String> affected,
                   TiledDepthPlan tiled, VolumeProposal volume) {}
    record Proof(State before, State after) {}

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
        if (state.role == null) {
            result.put("entityRef", state.bindings.get(plan.target()).ref);
            result.put("source", plan.source());
            result.put("before", circle(state, plan.target(), plan.before()));
            result.put("after", circle(state, plan.target(), plan.after()));
        } else {
            result.put("spatialEnabledBefore", state.role.before());
            result.put("spatialEnabledAfter", state.role.after());
            result.put("reactivationRestoresFootprints", false);
            result.put("undoRestoresRemovedFootprints", true);
        }
        result.put("layerRef", state.layer);
        result.put("action", state.action());
        result.put("previewOnly", previewOnly);
        result.put("changed", !previewOnly && state.changed());
        result.put("wouldChange", state.changed());
        result.put("revision", preview.revision + (previewOnly ? 0 : 1));
        result.put("affectedRefs", preview.affected);
        result.put("dependencyRefs", state.bindings.keySet().stream().sorted()
                .filter(key -> !state.effects().containsKey(key)).map(key -> state.bindings.get(key).ref).toList());
        if (previewOnly && preview.ref != null) {
            result.put("previewRef", preview.ref);
        }
        int removed = 0;
        int hidden = 0;
        var rows = new ArrayList<Map<String, Object>>();
        for (int key : state.effects().keySet().stream().sorted().toList()) {
            var effect = state.effects().get(key);
            var row = new HashMap<String, Object>();
            row.put("entityRef", state.bindings.get(key).ref);
            if (effect.ownerBefore() > 0) {
                row.put("ownerBefore", state.bindings.get(effect.ownerBefore()).ref);
            }
            if (state.role != null && state.role.after()) {
                row.put("ownerAfter", state.bindings.get(effect.ownerBefore()).ref);
            } else if (plan != null && plan.after() != null) {
                row.put("ownerAfter", state.bindings.get(plan.after().owner()).ref);
            }
            if (state.bindings.get(key).hidden) {
                hidden++;
            }
            row.put("hidden", state.bindings.get(key).hidden);
            var lost = effect.removed();
            if (lost != null) {
                removed++;
                row.put("removedFootprint", Map.of("radius", lost.radius(), "altitude", lost.altitude(),
                        "offsetX", lost.offsetX(), "offsetY", lost.offsetY()));
            }
            row.put("discardOverride", plan != null && key == plan.target() && plan.action() == Action.INHERIT);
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
        result.put("removedFootprintCount", removed);
        result.put("affectedCount", rows.size());
        result.put("hiddenAffectedCount", hidden);
        if (state.role != null && removed > 0) {
            result.put("warning", "This removes stored footprints. Enabling again restores only the layer role. "
                    + "Only Undo restores the removed footprints. Visual data, lighting and physics are preserved.");
        } else if (state.role != null && state.role.after() && !rows.isEmpty()) {
            result.put("warning", "Existing footprints participate again. Undo preserves these retained values.");
        } else if (removed > 0) {
            result.put("warning", "This removes stored footprints. Undo restores their exact values. "
                    + "Visual data, lighting and physics are preserved.");
        }
        return result;
    }
}
