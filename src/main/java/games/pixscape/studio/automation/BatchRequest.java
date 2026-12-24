package games.pixscape.studio.automation;

import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.AlignService;
import games.pixscape.studio.service.ClipboardService;
import games.pixscape.studio.service.EntityPlacementService;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.property.SceneBatch;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static games.pixscape.studio.automation.StudioAutomation.require;

/** One request owns its entire alias namespace. No durable reference is issued during decoding. */
final class BatchRequest {
    static final Pattern ALIAS = Pattern.compile("[$][A-Za-z][A-Za-z0-9_]{0,30}");

    record Proof(List<Integer> targets, List<String> operations) implements StudioAutomation.EditProof {}

    private final Map<SceneBatch.Reference, String> names = new HashMap<>();
    private final Map<String, Integer> aliases = new HashMap<>();
    private final List<SceneBatch.Operation> operations = new ArrayList<>();
    private final List<String> types = new ArrayList<>();
    private final SceneEditorContext context;
    private final SceneInspection inspection;
    private final SceneProperties codec;

    BatchRequest(SceneEditorContext context, SceneInspection inspection, SceneProperties codec) {
        this.context = context;
        this.inspection = inspection;
        this.codec = codec;
    }

    private float offset(Map<?, ?> item, String key, float fallback) {
        if (!item.containsKey(key)) {
            return fallback;
        }
        if (!(item.get(key) instanceof Number number) || !Float.isFinite(number.floatValue())) {
            throw new Failure("INVALID_COORDINATES");
        }
        return number.floatValue();
    }

    private SceneBatch.Reference target(Object value) {
        if (!(value instanceof String ref) || ref.isBlank() || ref.length() > 64) {
            throw new Failure("INVALID_REFERENCE");
        }
        SceneBatch.Reference target;
        if (ref.startsWith("$")) {
            Integer prior = aliases.get(ref);
            require(prior != null, "UNKNOWN_ALIAS");
            target = new SceneBatch.Created(prior);
        } else {
            int id = inspection.resolveEntity(ref);
            try {
                SceneProperties.writableLayer(context, id);
            } catch (IllegalArgumentException invalid) {
                throw new Failure("INVALID_HIERARCHY");
            }
            target = new SceneBatch.Existing(SceneReferences.stable(context, id));
        }
        names.put(target, ref);
        return target;
    }

    private SceneBatch.Align alignment(Object mode, Object entities, Object reference, Double gap) {
        if (!(entities instanceof List<?> list) || list.size() < 2 || list.size() > SceneBatch.MAX_PLACEMENT_TARGETS) {
            throw new Failure("PLACEMENT_LIMIT");
        }
        AlignService.Operation operation;
        try {
            operation = AlignService.Operation.valueOf(String.valueOf(mode));
        } catch (IllegalArgumentException invalid) {
            throw new Failure("INVALID_PLACEMENT_MODE");
        }
        require(gap == null || operation.spacing(), "INVALID_GAP");
        require(reference == null || operation.usesReference(), "INVALID_PLACEMENT_REFERENCE");
        return new SceneBatch.Align(list.stream().map(this::target).toList(),
                reference == null ? null : target(reference), operation, gap);
    }

    SceneBatch.Result align(long revision, List<?> refs, String mode, String reference, Double gap,
                            EntityPlacementService live) {
        var alignment = alignment(mode, refs, reference, gap);
        operations.add(alignment);
        types.add("align_entities");
        try {
            return new SceneBatch(context).align(revision, alignment, live);
        } catch (SceneBatch.Invalid invalid) {
            throw new Failure(invalid.getMessage(), null, null, invalid.missingSpace);
        } catch (AtomicCommand.Failure failed) {
            throw failure(failed, types);
        }
    }

    private SceneBatch.Operation parse(int index, String type, Map<?, ?> item) {
        if ("align_entities".equals(type)) {
            require(Set.of("operation", "mode", "entityRefs", "referenceRef", "gap").containsAll(item.keySet()),
                    "INVALID_OPERATION");
            return alignment(item.get("mode"), item.get("entityRefs"), item.get("referenceRef"), StudioAutomation.gap(item));
        }
        var target = target(item.get("entityRef"));
        if ("duplicate_entity".equals(type)) {
            require(Set.of("operation", "entityRef", "offsetX", "offsetY", "resultRef").containsAll(item.keySet()),
                    "INVALID_OPERATION");
            if (item.containsKey("resultRef")) {
                if (!(item.get("resultRef") instanceof String alias) || !ALIAS.matcher(alias).matches()) {
                    throw new Failure("INVALID_ALIAS");
                }
                require(aliases.putIfAbsent(alias, index) == null, "DUPLICATE_ALIAS");
            }
            return new SceneBatch.Duplicate(target, offset(item, "offsetX", ClipboardService.PASTE_STEP_X),
                    offset(item, "offsetY", ClipboardService.PASTE_STEP_Y));
        }
        if ("set_properties".equals(type) && item.size() == 3 && item.get("properties") instanceof Map<?, ?> values) {
            return new SceneBatch.Edit(target, codec.decode(values));
        }
        throw new Failure("INVALID_OPERATION");
    }

    SceneBatch.Result apply(List<?> items, String label, long revision, boolean dryRun,
                            Consumer<EntityGraph> validateAssets) {
        if (items == null || items.isEmpty()) {
            throw new StudioAutomation.BatchFailure("EMPTY_BATCH", -1, "batch", "validation");
        }
        int visits = 0;
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i) instanceof Map<?, ?> map ? map : Map.of();
            Object raw = item.get("operation");
            String type = switch (String.valueOf(raw)) {
                case "duplicate_entity", "set_properties", "align_entities" -> (String) raw;
                default -> "unknown";
            };
            types.add(type);
            try {
                require(i < SceneBatch.MAX_OPERATIONS, "OPERATION_LIMIT");
                visits += "align_entities".equals(type) && item.get("entityRefs") instanceof List<?> refs
                        ? refs.size() : 1;
                require(visits <= SceneBatch.MAX_TARGET_VISITS, "PLACEMENT_LIMIT");
                operations.add(parse(i, type, item));
            } catch (Failure invalid) {
                throw new StudioAutomation.BatchFailure(invalid.getMessage(), i, type, "validation");
            }
        }
        try {
            return new SceneBatch(context).apply(revision, label, operations, dryRun, validateAssets);
        } catch (SceneBatch.Invalid invalid) {
            int i = invalid.index;
            throw new StudioAutomation.BatchFailure(invalid.getMessage(), i, i < 0 ? "batch" : types.get(i),
                    "validation", invalid.missingSpace);
        } catch (AtomicCommand.Failure failed) {
            throw failure(failed, types);
        }
    }

    static Failure failure(AtomicCommand.Failure failed, List<String> types) {
        String code = failed.recoveryFailed ? "RECOVERY_FAILED" : failed.refused ? "CHILD_REJECTED" : "CHILD_FAILED";
        return new StudioAutomation.BatchFailure(code, failed.index, types.get(failed.index),
                failed.recoveryFailed ? "unknown" : "restored");
    }

    Proof proof(SceneBatch.Result result) {
        return new Proof(result.targets(), List.copyOf(types));
    }

    Map<String, Object> placement(int index, SceneBatch.Result result) {
        var alignment = (SceneBatch.Align) operations.get(index);
        var plan = result.placements().get(index);
        var fields = new HashMap<String, Object>();
        fields.put("mode", alignment.mode().name());
        if (plan.referenceIndex() >= 0) {
            fields.put("referenceRef", names.get(alignment.entities().get(plan.referenceIndex())));
        }
        if (plan.interval() != null) {
            fields.put("axis", alignment.mode().horizontal() ? "X" : "Y");
            fields.put("units", "world");
            fields.put("spacingSource", alignment.gap() == null ? "calculated" : "explicit");
            fields.put(alignment.mode().centers() ? "centerStep" : "gap", plan.interval());
        }
        fields.put("independentCount", plan.independentCount());
        fields.put("movedCount", plan.moves().size());
        var movements = new ArrayList<Map<String, Object>>();
        for (var move : plan.moves()) {
            movements.add(Map.of("entityRef", names.get(alignment.entities().get(move.index())),
                    "dx", move.dx(), "dy", move.dy()));
        }
        fields.put("movements", movements);
        return fields;
    }

    Map<String, Object> response(SceneBatch.Result result, SceneReferences refs, boolean dryRun) {
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < types.size(); i++) {
            var row = new HashMap<String, Object>();
            row.put("index", i);
            row.put("operation", types.get(i));
            row.put("changed", result.changes().get(i));
            if (result.created().containsKey(i)) {
                row.put("entityRef", refs.issue(result.created().get(i)));
            }
            if (result.placements().containsKey(i)) {
                row.putAll(placement(i, result));
            }
            rows.add(row);
        }
        var response = new HashMap<String, Object>();
        response.put("mode", dryRun ? "dryRun" : "apply");
        response.put("revision", context.historyManager().getMutationRevision());
        response.put("changed", result.changes().contains(true));
        response.put("operations", rows);
        response.put("cost", Map.of("operations", rows.size(), "entities", result.affected(),
                "copies", result.copies(), "dataUnits", result.dataUnits(), "targetVisits", result.visits()));
        if (dryRun) {
            response.put("prediction", "Validation only. No IDs reserved. The real call checks the document again.");
        } else if (!aliases.isEmpty()) {
            var resolved = new HashMap<String, String>();
            aliases.forEach((name, i) -> resolved.put(name, refs.issue(result.created().get(i))));
            response.put("aliases", resolved);
        }
        return response;
    }
}
