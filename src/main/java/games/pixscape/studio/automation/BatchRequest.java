package games.pixscape.studio.automation;

import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.helper.GeometryHelper;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.EditTransformCommand.Snapshot;
import games.pixscape.studio.service.GroupTransform;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.AlignService;
import games.pixscape.studio.service.ClipboardService;
import games.pixscape.studio.service.EntityPlacementService;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.property.LayerProjection;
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

    record Proof(List<Integer> targets, Set<Integer> copies, List<String> operations,
                 LayerProjection.Proof layers, Map<Integer, SceneBatch.FinalState> states) implements StudioAutomation.EditProof {
        boolean representsLayer() {
            return layers != null && layers.representative() > 0;
        }
    }

    private final Map<String, LayerProjection.Created> layerAliases = new HashMap<>();
    private final SceneReferences layerRefs;
    private final Map<SceneBatch.Reference, String> names = new HashMap<>();
    private final Map<String, SceneBatch.Created> aliases = new HashMap<>();
    private final List<SceneBatch.Operation> operations = new ArrayList<>();
    private final List<String> types = new ArrayList<>();
    private final SceneEditorContext context;
    private final SceneInspection inspection;
    private final SceneProperties codec;

    BatchRequest(SceneEditorContext context, SceneInspection inspection, SceneProperties codec, SceneReferences layerRefs) {
        this.layerRefs = layerRefs;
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
            require(!layerAliases.containsKey(ref), "ALIAS_TYPE");
            target = aliases.get(ref);
            require(target != null, "UNKNOWN_ALIAS");
        } else {
            int id = inspection.resolveEntity(ref);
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

    private static double number(Map<?, ?> item, String key) {
        if (!(item.get(key) instanceof Number number) || !Double.isFinite(number.doubleValue())) {
            throw new Failure("INVALID_NUMBER");
        }
        return number.doubleValue();
    }

    private static GroupTransform action(Map<?, ?> item) {
        try {
            var mode = GroupTransform.Mode.valueOf(String.valueOf(item.get("mode")));
            if (mode == GroupTransform.Mode.TRANSLATE) {
                require(item.keySet().equals(Set.of("entityRefs", "mode", "dx", "dy")), "INVALID_OPERATION");
                return GroupTransform.translate(number(item, "dx"), number(item, "dy"));
            }
            String key = mode == GroupTransform.Mode.ROTATE ? "angleDeg" : "factor";
            require(item.keySet().equals(Set.of("entityRefs", "mode", key, "pivot")), "INVALID_OPERATION");
            if (!(item.get("pivot") instanceof Map<?, ?> pivot)) {
                throw new Failure("INVALID_PIVOT");
            }
            var kind = GroupTransform.Pivot.valueOf(String.valueOf(pivot.get("kind")));
            GroupTransform.Point point = null;
            if (kind == GroupTransform.Pivot.WORLD_POINT) {
                require(pivot.keySet().equals(Set.of("kind", "x", "y")), "INVALID_PIVOT");
                point = new GroupTransform.Point(number(pivot, "x"), number(pivot, "y"));
            } else {
                require(pivot.keySet().equals(Set.of("kind")), "INVALID_PIVOT");
            }
            return GroupTransform.around(mode, number(item, key), kind, point);
        } catch (EntityPlacementService.Invalid invalid) {
            throw new Failure(invalid.getMessage());
        } catch (IllegalArgumentException invalid) {
            throw new Failure("INVALID_TRANSFORM");
        }
    }

    private SceneBatch.Transform transform(Map<?, ?> item) {
        var action = action(item);
        if (!(item.get("entityRefs") instanceof List<?> list) || list.size() < 2
                || list.size() > SceneBatch.MAX_PLACEMENT_TARGETS) {
            throw new Failure("PLACEMENT_LIMIT");
        }
        return new SceneBatch.Transform(list.stream().map(this::target).toList(), action);
    }

    SceneBatch.Result transform(long revision, Map<String, Object> input, EntityPlacementService live) {
        var fields = new HashMap<>(input);
        fields.remove("sceneRef");
        fields.remove("expectedRevision");
        return group(revision, transform(fields), live, "transform_entities");
    }

    SceneBatch.Result align(long revision, List<?> refs, String mode, String reference, Double gap,
                            EntityPlacementService live) {
        var alignment = alignment(mode, refs, reference, gap);
        return group(revision, alignment, live, "align_entities");
    }

    private SceneBatch.Result group(long revision, SceneBatch.Group alignment, EntityPlacementService live, String type) {
        operations.add(alignment);
        types.add(type);
        try {
            return new SceneBatch(context).group(revision, alignment, live);
        } catch (SceneBatch.Invalid invalid) {
            throw new Failure(invalid.getMessage(), null, null, invalid.missingSpace);
        } catch (AtomicCommand.Failure failed) {
            throw failure(failed, types);
        }
    }

    private LayerProjection.Ref layer(Object value) {
        if (!(value instanceof String ref) || ref.isBlank() || ref.length() > 64) {
            throw new Failure("INVALID_REFERENCE");
        }
        if (ref.startsWith("$")) {
            require(!aliases.containsKey(ref), "ALIAS_TYPE");
            var created = layerAliases.get(ref);
            require(created != null, "UNKNOWN_ALIAS");
            return created;
        }
        return LayerProjection.Key.of(context, layerRefs.resolveLayer(context, ref));
    }

    private void alias(Object raw, int index, int output) {
        if (!(raw instanceof String alias) || !ALIAS.matcher(alias).matches()) {
            throw new Failure("INVALID_ALIAS");
        }
        require(!aliases.containsKey(alias) && !layerAliases.containsKey(alias), "DUPLICATE_ALIAS");
        if (output < 0) {
            layerAliases.put(alias, new LayerProjection.Created(index));
        } else {
            aliases.put(alias, new SceneBatch.Created(index, output));
        }
    }

    private SceneBatch.Operation parse(int index, String type, Map<?, ?> item) {
        if ("move_to_layer".equals(type)) {
            require(item.keySet().equals(Set.of("operation", "entityRef", "targetLayerRef")), "INVALID_OPERATION");
            return new SceneBatch.Transfer(target(item.get("entityRef")), layer(item.get("targetLayerRef")));
        }
        if ("create_layer".equals(type) || "reorder_layer".equals(type)) {
            boolean create = "create_layer".equals(type);
            var allowed = create ? Set.of("operation", "name", "above", "below", "resultRef")
                    : Set.of("operation", "layerRef", "above", "below");
            require(allowed.containsAll(item.keySet()), "INVALID_OPERATION");
            boolean above = item.containsKey("above");
            boolean below = item.containsKey("below");
            require(above != below || create && !above, "INVALID_ANCHOR");
            var anchor = above || below ? layer(item.get(above ? "above" : "below")) : null;
            if (create) {
                require(item.get("name") instanceof String, "INVALID_NAME");
                if (item.containsKey("resultRef")) {
                    alias(item.get("resultRef"), index, -1);
                }
                return new SceneBatch.LayerAction(new LayerProjection.Create((String) item.get("name"), anchor, above));
            }
            return new SceneBatch.LayerAction(new LayerProjection.Reorder(layer(item.get("layerRef")), anchor, above));
        }
        if ("set_layer_properties".equals(type) && item.size() == 3 && item.get("properties") instanceof Map<?, ?> patch) {
            return new SceneBatch.LayerAction(new LayerProjection.Edit(layer(item.get("layerRef")), SceneLayers.decode(patch)));
        }
        if ("duplicate_entities".equals(type)) {
            require(Set.of("operation", "entityRefs", "offsetX", "offsetY", "resultRefs").containsAll(item.keySet()),
                    "INVALID_OPERATION");
            if (!(item.get("entityRefs") instanceof List<?> refs) || refs.isEmpty() || refs.size() > SceneBatch.MAX_COPIES) {
                throw new Failure("COPY_LIMIT");
            }
            // Resolve all inputs before declaring any outputs of this operation.
            var inputs = refs.stream().map(this::target).toList();
            if (item.containsKey("resultRefs")) {
                if (!(item.get("resultRefs") instanceof List<?> outputs) || outputs.size() != inputs.size()) {
                    throw new Failure("INVALID_ALIAS_COUNT");
                }
                for (int j = 0; j < outputs.size(); j++) {
                    alias(outputs.get(j), index, j);
                }
            }
            return new SceneBatch.Duplicate(inputs, offset(item, "offsetX", ClipboardService.PASTE_STEP_X),
                    offset(item, "offsetY", ClipboardService.PASTE_STEP_Y));
        }
        if ("transform_entities".equals(type)) {
            var fields = new HashMap<>(item);
            fields.remove("operation");
            return transform(fields);
        }
        if ("align_entities".equals(type)) {
            require(Set.of("operation", "mode", "entityRefs", "referenceRef", "gap").containsAll(item.keySet()),
                    "INVALID_OPERATION");
            return alignment(item.get("mode"), item.get("entityRefs"), item.get("referenceRef"), StudioAutomation.gap(item));
        }
        require("duplicate_entity".equals(type) || "set_properties".equals(type), "INVALID_OPERATION");
        var target = target(item.get("entityRef"));
        if ("duplicate_entity".equals(type)) {
            require(Set.of("operation", "entityRef", "offsetX", "offsetY", "resultRef").containsAll(item.keySet()),
                    "INVALID_OPERATION");
            if (item.containsKey("resultRef")) {
                alias(item.get("resultRef"), index, 0);
            }
            return new SceneBatch.Duplicate(target, offset(item, "offsetX", ClipboardService.PASTE_STEP_X),
                    offset(item, "offsetY", ClipboardService.PASTE_STEP_Y));
        }
        if ("set_properties".equals(type) && item.size() == 3 && item.get("properties") instanceof Map<?, ?> values) {
            return new SceneBatch.Edit(target, codec.decode(values));
        }
        throw new Failure("INVALID_OPERATION");
    }

    SceneBatch.Result apply(SceneEditorDocument document, List<?> items, String label, long revision, boolean dryRun,
                            Consumer<EntityGraph> validateAssets) {
        if (items == null || items.isEmpty()) {
            throw new StudioAutomation.BatchFailure("EMPTY_BATCH", -1, "batch", "validation");
        }
        int visits = 0;
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i) instanceof Map<?, ?> map ? map : Map.of();
            Object raw = item.get("operation");
            String type = switch (String.valueOf(raw)) {
                case "duplicate_entity", "duplicate_entities", "set_properties", "align_entities", "transform_entities",
                        "create_layer", "set_layer_properties", "reorder_layer", "move_to_layer", "delete_entity", "delete_layer",
                        "set_active_layer" -> (String) raw;
                default -> "unknown";
            };
            types.add(type);
            try {
                require(i < SceneBatch.MAX_OPERATIONS, "OPERATION_LIMIT");
                visits += item.get("entityRefs") instanceof List<?> refs
                        ? refs.size() : 1;
                require(visits <= SceneBatch.MAX_TARGET_VISITS, "PLACEMENT_LIMIT");
                operations.add(parse(i, type, item));
            } catch (Failure invalid) {
                throw new StudioAutomation.BatchFailure(invalid.getMessage(), i, type, "validation");
            }
        }
        try {
            return new SceneBatch(context, document).apply(revision, label, operations, dryRun, validateAssets);
        } catch (SceneBatch.Invalid invalid) {
            int i = invalid.index;
            throw new StudioAutomation.BatchFailure(invalid.getMessage(), i, i < 0 ? "batch" : types.get(i),
                    "OUTCOME_UNKNOWN".equals(invalid.getMessage()) ? "unknown" : "validation", invalid.missingSpace);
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
        return new Proof(result.targets(), Set.copyOf(result.created().values()), List.copyOf(types), result.layerProof(), result.finalStates());
    }

    private static Map<String, Object> pose(GroupTransform.Point pivot, Snapshot local) {
        return Map.of("pivotX", pivot.x(), "pivotY", pivot.y(), "localX", local.x(), "localY", local.y(),
                "rotationDeg", GeometryHelper.rotationRadToEditorDeg(local.rotationRad()),
                "scaleX", local.scaleX(), "scaleY", local.scaleY());
    }

    private Map<String, Object> transformed(SceneBatch.Transform transform, EntityPlacementService.Plan plan) {
        var fields = new HashMap<String, Object>();
        var action = transform.action();
        fields.put("mode", action.mode().name());
        if (action.pivot() != null) {
            fields.put("pivotKind", action.pivot().name());
        }
        var result = plan.transformation();
        if (result.center() != null) {
            fields.put("worldPivot", Map.of("x", result.center().x(), "y", result.center().y()));
        }
        fields.put("independentCount", plan.independentCount());
        fields.put("changedCount", plan.moves().size());
        var targets = new ArrayList<Map<String, Object>>();
        for (var change : result.targets()) {
            targets.add(Map.of("entityRef", names.get(transform.entities().get(change.index())),
                    "before", pose(change.from(), change.before()), "after", pose(change.to(), change.after()),
                    "repeatDisabled", change.repeatDisabled()));
        }
        fields.put("transforms", targets);
        return fields;
    }

    Map<String, Object> placement(int index, SceneBatch.Result result) {
        var plan = result.placements().get(index);
        if (operations.get(index) instanceof SceneBatch.Transform transform) {
            return transformed(transform, plan);
        }
        var alignment = (SceneBatch.Align) operations.get(index);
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
            if (operations.get(i) instanceof SceneBatch.Duplicate duplicate) {
                if ("duplicate_entities".equals(types.get(i))) {
                    row.put("rootCount", duplicate.entities().size());
                    if (!dryRun) {
                        var outputs = new ArrayList<String>();
                        for (int j = 0; j < duplicate.entities().size(); j++) {
                            outputs.add(refs.issue(result.created().get(new SceneBatch.Created(i, j))));
                        }
                        row.put("entityRefs", outputs);
                    }
                } else if (!dryRun) {
                    row.put("entityRef", refs.issue(result.created().get(new SceneBatch.Created(i, 0))));
                }
            }
            var transfer = result.transfers().get(i);
            if (transfer != null) {
                row.put("previousIndex", transfer.from());
                row.put("layerIndex", transfer.to());
                row.put("previousOrder", transfer.previousOrder());
                row.put("order", transfer.order());
                row.put("previousZ", transfer.previousZ());
                row.put("zIndex", transfer.z());
                if (!dryRun) {
                    row.put("previousLayerRef", handle(result, transfer.source()));
                    row.put("layerRef", handle(result, transfer.destination()));
                }
            }
            var layer = result.layers().get(i);
            if (layer != null) {
                row.put("layerIndex", layer.index());
                if (layer.previousIndex() >= 0) {
                    row.put("previousIndex", layer.previousIndex());
                }
                if (!dryRun) {
                    row.put("layerRef", handle(result, layer.target()));
                }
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
        var cost = new HashMap<>(Map.of("operations", rows.size(), "entities", result.affected(),
                "copies", result.copies(), "dataUnits", result.dataUnits(), "targetVisits", result.visits()));
        response.put("cost", cost);
        if (!result.layers().isEmpty() || !result.transfers().isEmpty()) {
            if (dryRun) {
                for (int i = 0; i < operations.size(); i++) {
                    if (operations.get(i) instanceof SceneBatch.Duplicate duplicate) {
                        var symbolic = new ArrayList<String>();
                        for (int j = 0; j < duplicate.entities().size(); j++) {
                            var output = new SceneBatch.Created(i, j);
                            aliases.forEach((name, key) -> {
                                if (key.equals(output)) {
                                    symbolic.add(name);
                                }
                            });
                        }
                        if (!symbolic.isEmpty()) {
                            if ("duplicate_entity".equals(types.get(i))) {
                                rows.get(i).put("resultRef", symbolic.getFirst());
                            } else {
                                rows.get(i).put("resultRefs", symbolic);
                            }
                        }
                    }
                }
            }
            cost.put("createdLayers", (int) result.layers().values().stream().filter(c -> c.previousIndex() < 0).count());
            if (!layerAliases.isEmpty()) {
                var resolved = new HashMap<String, String>();
                layerAliases.forEach((name, ref) -> {
                    if (dryRun) {
                        rows.get(ref.operation()).put("resultRef", name);
                    } else {
                        resolved.put(name, layerRefs.issueLayer(context, result.layerProof().created().get(ref.operation())));
                    }
                });
                if (!dryRun) {
                    response.put("layerAliases", resolved);
                }
            }
        }
        if (dryRun) {
            response.put("prediction", "Validation only. No IDs reserved. The real call checks the document again.");
        } else if (!aliases.isEmpty()) {
            var resolved = new HashMap<String, String>();
            aliases.forEach((name, i) -> resolved.put(name, refs.issue(result.created().get(i))));
            response.put("aliases", resolved);
        }
        return response;
    }

    private String handle(SceneBatch.Result result, LayerProjection.Ref ref) {
        int stable = ref instanceof LayerProjection.Key key ? key.stable()
                : result.layerProof().created().get(((LayerProjection.Created) ref).operation());
        return layerRefs.issueLayer(context, stable);
    }
}
