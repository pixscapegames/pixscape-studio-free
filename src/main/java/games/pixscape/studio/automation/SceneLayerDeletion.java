package games.pixscape.studio.automation;

import games.pixscape.studio.ops.EditorOps;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.LayerRemoval;
import games.pixscape.studio.service.LayerRemoval.Impact;
import games.pixscape.studio.service.LayerRemoval.Key;
import games.pixscape.studio.service.LayerRemoval.Part;
import games.pixscape.studio.service.LayerRemoval.Role;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static games.pixscape.studio.automation.SceneReferences.stable;
import static games.pixscape.studio.automation.StudioAutomation.require;

/** One Studio-thread call. Session records contain only bounded values and opaque references. */
final class SceneLayerDeletion {
    record Preview(long revision, Impact impact, String target, long activation, String resultingActive,
                   List<Map<String, Object>> rows) {
    }

    record Proof(Impact before) implements StudioAutomation.EditProof {
    }

    private final SceneEditorContext context;
    private final SceneReferences layers;
    private final SceneReferences entities;
    private final LayerRemoval removal;

    SceneLayerDeletion(SceneEditorContext context, SceneReferences layers, SceneReferences entities) {
        this.context = context;
        this.layers = layers;
        this.entities = entities;
        removal = new LayerRemoval(context);
    }

    Preview inspect(String ref, long revision, SceneStructure structure) {
        int id = layers.resolveLayer(context, ref);
        Impact impact;
        try {
            impact = removal.inspect(id);
        } catch (LayerRemoval.Locked locked) {
            throw new StudioAutomation.Failure("LAYER_LOCKED");
        } catch (IllegalArgumentException | IllegalStateException unsupported) {
            throw new StudioAutomation.Failure("UNREPRESENTABLE_IMPACT");
        }
        require(impact.parts().size() <= SceneStructure.IMPACT_LIMIT, "IMPACT_LIMIT");
        var keys = new HashSet<>(impact.parts().keySet());
        keys.add(impact.layer().stable());
        structure.requireNoSurvivingReferences(keys);
        var selection = context.selectionService();
        int active = selection.getActivelayerId();
        String resulting = active == id ? layerRef(impact.fallback())
                : active < 0 ? null : layers.issueLayer(context, stable(context, active));
        var selected = new HashSet<Integer>();
        for (int item : selection.getSelectionSnapshot().toArray()) {
            selected.add(stable(context, item));
        }

        // At most six UUIDs per row, fixed field names and six JSON bytes per UTF-16 unit.
        // Leave room for all 100 rows, revision, flags and the eventual undo token before writing.
        String name = impact.state().name();
        require(name != null && name.length() <= 256 && impact.state().description() != null
                && impact.state().description().length() <= 2048, "UNREPRESENTABLE_IMPACT");
        int budget = 65536 - 4096;
        var rows = new ArrayList<Map<String, Object>>();
        for (Part part : impact.parts().values().stream().sorted(Comparator.comparingInt(p -> p.key().stable())).toList()) {
            require(part.name().length() <= 256, "UNREPRESENTABLE_IMPACT");
            budget -= 430 + 6 * part.name().length();
            require(budget >= 0, "IMPACT_LIMIT");
            var row = new HashMap<String, Object>();
            row.put("entityRef", entities.issue(part.key().stable()));
            row.put("role", part.role().name().toLowerCase(Locale.ROOT));
            row.put("name", part.name());
            row.put("selected", selected.contains(part.key().stable()));
            if (part.layer() != null) {
                row.put("layerRef", layerRef(part.layer()));
            }
            if (part.role() == Role.DESCENDANT) {
                require(keys.contains(part.parent()), "UNREPRESENTABLE_IMPACT");
                row.put("parentRef", entities.issue(part.parent()));
            }
            if (part.role() == Role.DEPENDENCY) {
                row.put("linkedRefs", part.links().stream().map(link -> entities.issue(link.stable())).toList());
            }
            rows.add(Map.copyOf(row));
        }
        return new Preview(revision, impact, ref, selection.activeLayerRevision(), resulting, List.copyOf(rows));
    }

    private String layerRef(Key key) {
        return key == null ? null : layers.issueLayer(context, key.stable());
    }

    Map<String, Object> response(String scene, Preview preview, boolean previewOnly) {
        var result = new HashMap<String, Object>();
        var impact = preview.impact;
        result.put("sceneRef", scene);
        result.put("layerRef", preview.target);
        result.put("name", impact.state().name());
        result.put("index", impact.index());
        result.put("active", context.selectionService().getActivelayerId() == impact.layer().resolve(context));
        result.put("visible", impact.state().visible());
        result.put("spatialEnabled", impact.spatial());
        result.put("revision", preview.revision + (previewOnly ? 0 : 1));
        result.put("previewOnly", previewOnly);
        result.put("changed", !previewOnly);
        result.put("exists", previewOnly);
        result.put("affectedCount", preview.rows.size());
        result.put("affected", preview.rows);
        result.put("hasActiveLayerAfter", preview.resultingActive != null);
        if (preview.resultingActive != null) {
            result.put("activeLayerRefAfter", preview.resultingActive);
        }
        return result;
    }

    Proof execute(Preview preview, Preview previous, List<?> confirmed, Supplier<EditorOps> ops) {
        require(preview.equals(previous), "PREVIEW_REQUIRED");
        Set<?> supplied = new HashSet<>(confirmed);
        require(confirmed.size() == preview.rows.size() && supplied.size() == confirmed.size()
                && preview.rows.stream().allMatch(row -> supplied.contains(row.get("entityRef"))), "IMPACT_MISMATCH");
        var history = context.historyManager();
        int cursor = history.getCursor();
        LayerRemoval.Prepared prepared;
        try {
            var editor = ops.get();
            prepared = removal.prepare(preview.impact.layer().resolve(context),
                    editor == null ? null : editor::rebindHistoryEntityRenderAssets);
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            throw new StudioAutomation.Failure("UNREPRESENTABLE_IMPACT");
        }
        var command = prepared.command();
        try {
            history.execute(command);
        } catch (RuntimeException uncertain) {
            throw new StudioAutomation.Failure("OUTCOME_UNKNOWN");
        }
        if (command.failure() != null) {
            throw new StudioAutomation.Failure(command.failure().recoveryFailed ? "OUTCOME_UNKNOWN" : "LAYER_REJECTED");
        }
        require(history.getMutationRevision() == preview.revision + 1 && history.getCursor() == cursor + 1
                && history.undoHead() == command && removal.canRestore(prepared.impact()), "OUTCOME_UNKNOWN");
        layers.remove(preview.impact.layer().stable());
        preview.impact.parts().keySet().forEach(entities::remove);
        return new Proof(prepared.impact());
    }

    String undo(Proof proof, Runnable action) {
        require(removal.canRestore(proof.before), "UNDO_CONFLICT");
        try {
            action.run();
            int id = proof.before.layer().resolve(context);
            require(id >= 0 && proof.before.equals(removal.inspect(id)), "OUTCOME_UNKNOWN");
            return layerRef(proof.before.layer());
        } catch (StudioAutomation.Failure failure) {
            throw failure;
        } catch (RuntimeException uncertain) {
            throw new StudioAutomation.Failure("OUTCOME_UNKNOWN");
        }
    }
}
