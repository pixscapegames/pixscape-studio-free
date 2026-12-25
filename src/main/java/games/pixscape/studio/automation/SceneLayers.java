package games.pixscape.studio.automation;

import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.ChangeLayerOrderCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.CreateLayerCommand;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.LayerService;
import games.pixscape.studio.service.property.LayerPropertyService;
import games.pixscape.studio.service.property.LayerPropertyService.Patch;
import games.pixscape.studio.service.property.LayerPropertyService.State;

import java.util.Map;
import java.util.Objects;

import static games.pixscape.studio.automation.SceneReferences.stable;
import static games.pixscape.studio.automation.StudioAutomation.require;

/** One Studio-thread operation. The session retains only an immutable proof, never a world or widget. */
final class SceneLayers {
    record Snapshot(int index, boolean spatial, State properties) {
    }

    record Proof(int stableId, long historyId, Snapshot before, Snapshot after) implements StudioAutomation.EditProof {
    }

    record Result(int entity, boolean changed, Integer previousIndex, Proof proof) {
    }

    private final SceneEditorContext context;
    private final SceneReferences refs;
    private final LayerService layers;
    private final LayerPropertyService properties;
    private final HistoryManager history;
    private final int cursor;
    private final long revision;

    SceneLayers(SceneEditorContext context, SceneReferences refs) {
        this.context = context;
        this.refs = refs;
        layers = context.layerService();
        properties = context.layerProperties();
        history = context.historyManager();
        cursor = history.getCursor();
        revision = history.getMutationRevision();
    }

    static Map<String, Object> describe(SceneEditorContext context, int entity) {
        var service = context.layerProperties();
        State state = service.read(service.target(entity));
        require(state != null, "INVALID_REFERENCE");
        String name = Objects.requireNonNullElse(state.name(), "");
        String description = Objects.requireNonNullElse(state.description(), "");
        require(name.length() <= 256 && description.length() <= 2048, "DATA_LIMIT");
        require(Float.isFinite(state.factorX()) && Float.isFinite(state.factorY()), "INVALID_FACTOR");
        return Map.of("name", name, "description", description, "visible", state.visible(), "locked", state.locked(),
                "parallax", Map.of("enabled", state.parallax(), "factorX", state.factorX(), "factorY", state.factorY()));
    }

    private Snapshot snapshot(int id, String error) {
        State state = properties.read(properties.target(id));
        require(state != null, error);
        var layer = context.world().getMapper(LayerComponent.class).get(id);
        return new Snapshot(layer.layerIndex, layer.spatialEnabled, state);
    }

    private int resolve(String ref) {
        int id = refs.resolveLayer(context, ref);
        require(properties.read(properties.target(id)) != null, "INVALID_REFERENCE");
        return id;
    }

    private int insertion(String above, String below, int sourceIndex) {
        if (above == null && below == null) {
            require(sourceIndex < 0, "INVALID_ANCHOR");
            return layers.insertionIndexAbove(context.selectionService().getActivelayerId());
        }
        require(above == null || below == null, "INVALID_ANCHOR");
        int anchor = resolve(above != null ? above : below);
        int index = context.world().getMapper(LayerComponent.class).get(anchor).layerIndex;
        require(index != sourceIndex, "INVALID_ANCHOR");
        return LayerService.insertionIndex(sourceIndex, index, above != null);
    }

    Result create(String name, String above, String below) {
        String normalized = LayerPropertyService.normalizedName(name);
        require(normalized != null, "INVALID_NAME");
        require(normalized.length() <= 256, "DATA_LIMIT");
        int index = insertion(above, below, -1);
        var selection = context.selectionService();
        var command = new CreateLayerCommand(layers, index, normalized, selection.getActivelayerId(),
                selection::setActivelayerId, selection::getActivelayerId);
        history.execute(command);
        int id = layers.getLayerEntity(index);
        require(id >= 0 && id == selection.getActivelayerId(), "OUTCOME_UNKNOWN");
        return applied(id, null, command, null);
    }

    Result activate(String ref) {
        int id = resolve(ref);
        boolean changed = id != context.selectionService().getActivelayerId();
        if (changed) {
            context.activateLayer(id);
        }
        return new Result(id, changed, null, null);
    }

    Result reorder(String ref, String above, String below) {
        int id = resolve(ref);
        var before = snapshot(id, "INVALID_REFERENCE");
        require(!before.properties.locked(), "LAYER_LOCKED");
        int index = insertion(above, below, before.index);
        var command = new ChangeLayerOrderCommand(layers, id, index);
        if (command.isNoop()) {
            return new Result(id, false, before.index, null);
        }
        history.execute(command);
        require(layers.getLayerEntity(index) == id, "OUTCOME_UNKNOWN");
        return applied(id, before, command, before.index);
    }

    static Patch decode(Map<?, ?> values) {
        require(values != null && !values.isEmpty()
                && java.util.Set.of("name", "description", "visible", "locked", "parallax").containsAll(values.keySet())
                && values.values().stream().noneMatch(Objects::isNull), "INVALID_ARGUMENT");
        if (values.containsKey("parallax")) {
            require(values.get("parallax") instanceof Map<?, ?> axes && !axes.isEmpty()
                    && java.util.Set.of("enabled", "factorX", "factorY").containsAll(axes.keySet())
                    && axes.values().stream().noneMatch(Objects::isNull), "INVALID_ARGUMENT");
        }
        try {
            var axes = values.get("parallax") instanceof Map<?, ?> fields ? fields : Map.of();
            return new Patch((String) values.get("name"), (String) values.get("description"),
                    (Boolean) values.get("visible"), (Boolean) values.get("locked"), (Boolean) axes.get("enabled"),
                    factor(axes.get("factorX")), factor(axes.get("factorY")));
        } catch (ClassCastException invalid) {
            throw new StudioAutomation.Failure("INVALID_ARGUMENT");
        }
    }

    private static Float factor(Object value) {
        return value == null ? null : ((Number) value).floatValue();
    }

    Result edit(String ref, Patch patch) {
        int id = resolve(ref);
        var before = snapshot(id, "INVALID_REFERENCE");
        require(patch != null && !patch.equals(new Patch(null, null, null, null, null, null, null)),
                "INVALID_ARGUMENT");
        require(!before.properties.locked() || Patch.lock(false).equals(patch), "LAYER_LOCKED");
        require((patch.name() == null || patch.name().length() <= 256)
                && (patch.description() == null || patch.description().length() <= 2048), "DATA_LIMIT");
        var plan = properties.prepare(properties.target(id), patch);
        return switch (plan.execute()) {
            case UNCHANGED -> new Result(id, false, null, null);
            case APPLIED -> applied(id, before, plan.command(), null);
            default -> throw new StudioAutomation.Failure(plan.result() == LayerPropertyService.Result.READY
                    ? "LAYER_REJECTED" : plan.result().name());
        };
    }

    private Result applied(int id, Snapshot before, Command command, Integer previousIndex) {
        int key = stable(context, id);
        long historyId = history.historyIds().historyIdOfEntity(id);
        require(key > 0 && historyId > 0 && history.undoHead() == command
                && history.getCursor() == cursor + 1 && history.getMutationRevision() == revision + 1,
                "OUTCOME_UNKNOWN");
        var after = snapshot(id, "OUTCOME_UNKNOWN");
        return new Result(id, true, previousIndex, new Proof(key, historyId, before, after));
    }

    private int verified(Proof proof, Snapshot expected, String error) {
        int id = history.historyIds().entityOfHistoryId(proof.historyId);
        require(id >= 0 && stable(context, id) == proof.stableId && expected.equals(snapshot(id, error)), error);
        return id;
    }

    void verifyUndo(Proof proof) {
        verified(proof, proof.after, "UNDO_CONFLICT");
        if (proof.before == null) {
            require(!layers.hasRootContent(proof.after.index), "UNDO_CONFLICT");
        }
    }

    String restored(Proof proof, String originalRef) {
        if (proof.before != null) {
            verified(proof, proof.before, "OUTCOME_UNKNOWN");
            return refs.issueLayer(context, proof.stableId);
        }
        require(history.historyIds().entityOfHistoryId(proof.historyId) < 0
                && context.identityRegistry().findByStableId(proof.stableId) < 0, "OUTCOME_UNKNOWN");
        refs.remove(proof.stableId);
        return originalRef;
    }
}
