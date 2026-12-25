package games.pixscape.studio.automation;

import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.CustomPropertiesComponent;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.studio.automation.StudioAutomation.Position;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.DeleteEntitiesCommand;
import games.pixscape.studio.history.commands.DeleteEntitiesCommandFactory;
import games.pixscape.studio.history.commands.DeleteGameObjectHierarchyCommand;
import games.pixscape.studio.history.commands.ItemMovePreparation;
import games.pixscape.studio.ops.EditorOps;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.entitygraph.SelectionDuplication;
import games.pixscape.studio.service.zorder.LayerLogicalOrderService;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static games.pixscape.studio.automation.SceneReferences.stable;
import static games.pixscape.studio.automation.StudioAutomation.require;

/** One Studio-thread call. Only stable identities and immutable values survive the call. */
final class SceneStructure {
    static final int IMPACT_LIMIT = 100;

    record State(int layer, Position position, int z) {}
    record Proof(int root, State before, State after, List<Integer> affected,
                 Map<Integer, State> copies, String operation) implements StudioAutomation.EditProof {}
    record Preview(long revision, int root, State state, Map<String, String> roles) {}
    record Result(String ref, Map<String, Object> fields, Proof proof, Preview preview) {}

    private final SceneEditorDocument document;
    private final SceneEditorContext context;
    private final World world;
    private final HistoryManager history;
    private final SceneReferences entities;
    private final SceneReferences layers;
    private final SceneInspection inspection;
    private final Supplier<EditorOps> ops;
    private final long revision;
    private final int cursor;

    SceneStructure(SceneEditorDocument document, SceneReferences entities, SceneReferences layers,
                   SceneInspection inspection, Supplier<EditorOps> ops) {
        this.document = document;
        this.context = document.context();
        this.world = context.world();
        this.history = context.historyManager();
        this.entities = entities;
        this.layers = layers;
        this.inspection = inspection;
        this.ops = ops;
        this.revision = history.getMutationRevision();
        this.cursor = history.getCursor();
    }

    private int root(String ref) {
        int id = inspection.resolveEntity(ref);
        require(!world.getMapper(GameObjectMemberComponent.class).has(id), "MEMBER_REQUIRES_ROOT");
        checkItem(id);
        return id;
    }

    private void checkItem(int id) {
        var reason = SelectionDuplication.restriction(world, id);
        require(reason == null, reason);
    }

    private int layerIndex(int key) {
        int layer = context.identityRegistry().findByStableId(key);
        require(layer >= 0 && stable(context, layer) == key && context.layerService().isLayerEntity(layer),
                "INVALID_REFERENCE");
        String restriction = SceneProperties.layerRestriction(context, layer);
        require(restriction == null, restriction);
        int index = world.getMapper(LayerComponent.class).get(layer).layerIndex;
        require(context.layerService().getLayerEntity(index) == layer, "INCOMPATIBLE_LAYER");
        return index;
    }

    private State state(int id) {
        int key = stable(context, SceneProperties.writableLayer(context, id));
        var index = world.getMapper(EntityIndexComponent.class).get(id);
        require(layerIndex(key) == index.layerIndex, "INCOMPATIBLE_LAYER");
        var pose = world.getMapper(TransformComponent.class).get(id);
        return new State(key, new Position(pose.x, pose.y), index.zIndex);
    }

    private void applied(Command command) {
        require(history.getMutationRevision() != revision, "NOT_APPLIED");
        require(history.getMutationRevision() == revision + 1 && history.getCursor() == cursor + 1
                && command != null && history.undoHead() == command, "OUTCOME_UNKNOWN");
    }

    Result duplicate(List<?> refs, Position offset, boolean collective) {
        var requested = new IntArray();
        var sources = new LinkedHashMap<Integer, String>();
        for (var value : refs) {
            if (!(value instanceof String ref)) {
                throw new StudioAutomation.Failure("INVALID_REFERENCE");
            }
            int id = inspection.resolveEntity(ref);
            require(sources.put(id, ref) == null, "DUPLICATE_TARGET");
            requested.add(id);
        }
        SelectionDuplication.Result result;
        try {
            result = SelectionDuplication.apply(context, revision, requested, offset.x(), offset.y(),
                    ops.get()::prepareDuplicate);
        } catch (SelectionDuplication.Invalid invalid) {
            throw new StudioAutomation.Failure(invalid.getMessage());
        }
        var created = identities(result.created());
        var copies = new LinkedHashMap<Integer, State>();
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < result.originals().size; i++) {
            int source = result.originals().get(i);
            int copy = result.copies().get(i);
            int key = stable(context, copy);
            var original = state(source);
            var after = state(copy);
            var expected = new Position(original.position.x() + offset.x(), original.position.y() + offset.y());
            require(key != stable(context, source) && original.layer == after.layer && expected.equals(after.position)
                    && copies.put(key, after) == null, "OUTCOME_UNKNOWN");
            rows.add(Map.of("originalRef", sources.get(source), "entityRef", entities.issue(key),
                    "layerRef", layers.issueLayer(context, after.layer), "position", after.position));
        }
        int first = copies.keySet().iterator().next();
        var after = copies.get(first);
        Map<String, Object> fields = collective
                ? Map.of("copies", rows, "rootCount", rows.size(), "createdCount", created.size())
                : Map.of("originalRef", refs.getFirst(), "createdCount", created.size(),
                        "layerRef", layers.issueLayer(context, after.layer), "position", after.position);
        return new Result(entities.issue(first), fields, new Proof(first, null, after, created, Map.copyOf(copies),
                collective ? "duplicate_entities" : "duplicate_entity"), null);
    }

    private List<Integer> identities(IntArray ids) {
        var result = new ArrayList<Integer>(ids.size);
        var unique = new HashSet<Integer>();
        for (int i = 0; i < ids.size; i++) {
            int id = ids.get(i);
            int key = stable(context, id);
            require(key > 0 && unique.add(key), "UNREPRESENTABLE_IMPACT");
            result.add(key);
        }
        return List.copyOf(result);
    }

    private int slot(int id, int layer) {
        var items = new LayerLogicalOrderService(world).derive(layerIndex(layer)).items();
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).entityId() == id) {
                return i;
            }
        }
        throw new StudioAutomation.Failure("INVALID_ORDER");
    }

    Result move(String ref, String target) {
        int id = root(ref);
        int key = stable(context, id);
        var before = state(id);
        int destination = stable(context, layers.resolveLayer(context, target));
        layerIndex(destination);
        int from = slot(id, before.layer);
        boolean changed = destination != before.layer;
        if (changed) {
            var result = ItemMovePreparation.prepare(document, List.of(key),
                    new ItemMovePreparation.Destination(document, destination, 0, 0));
            require(result.accepted() && result.move().isCurrent() && !result.move().isNoop(), "MOVE_REJECTED");
            var command = result.move().command();
            history.execute(command);
            applied(command);
        }
        var after = state(id);
        int to = slot(id, destination);
        require(after.layer == destination && after.position.equals(before.position)
                && to == (changed ? 0 : from), "OUTCOME_UNKNOWN");
        return new Result(ref, Map.of("previousLayerRef", layers.issueLayer(context, before.layer), "layerRef", target,
                "previousPosition", before.position, "position", after.position, "previousOrder", from,
                "order", to, "previousZ", before.z, "zIndex", after.z),
                changed ? new Proof(key, before, after, List.of(key), Map.of(), "move_to_layer") : null, null);
    }

    Result delete(String ref, boolean previewOnly, List<?> confirmed, Preview previous) {
        int id = root(ref);
        var before = state(id);
        int key = stable(context, id);
        IntArray scope = DeleteEntitiesCommandFactory.impact(world, id);
        require(scope.size > 0 && scope.first() == id && scope.size <= IMPACT_LIMIT, "IMPACT_LIMIT");
        var keys = identities(scope);
        var roles = new LinkedHashMap<String, String>();
        var removed = new IntSet();
        for (int i = 0; i < scope.size; i++) {
            int part = scope.get(i);
            require(inspection.editable(part), "UNREPRESENTABLE_IMPACT");
            boolean joint = world.getMapper(PhysicsJointComponent.class).has(part);
            if (joint) {
                var link = world.getMapper(PhysicsJointComponent.class).get(part);
                SceneProperties.writableLayer(context, link.aEid);
                SceneProperties.writableLayer(context, link.bEid);
                if (world.getMapper(EntityIndexComponent.class).has(part)) {
                    SceneProperties.writableLayer(context, part);
                }
            } else {
                checkItem(part);
                require(stable(context, SceneProperties.writableLayer(context, part)) == before.layer, "INCOMPATIBLE_LAYER");
            }
            removed.add(part);
            roles.put(entities.issue(keys.get(i)), joint ? "dependency" : part == id ? "root" : "descendant");
        }
        requireNoSurvivingReferences(Set.copyOf(keys));
        var impact = new Preview(revision, key, before, Map.copyOf(roles));
        var rows = roles.entrySet().stream().map(e -> Map.of("entityRef", e.getKey(), "role", e.getValue())).toList();
        var fields = Map.<String, Object>of("previewOnly", previewOnly, "layerRef", layers.issueLayer(context, before.layer),
                "affectedCount", rows.size(), "affected", rows, "position", before.position);
        if (previewOnly) {
            require(confirmed == null, "INVALID_CONFIRMATION");
            return new Result(ref, fields, null, impact);
        }
        if (scope.size > 1 || confirmed != null) {
            require(confirmed != null && impact.equals(previous), "PREVIEW_REQUIRED");
            require(confirmed.size() == roles.size() && roles.keySet().equals(new HashSet<>(confirmed)), "IMPACT_MISMATCH");
        }
        ops.get().deleteEntities(IntArray.with(id));
        var command = history.undoHead();
        applied(command);
        require(command instanceof DeleteEntitiesCommand || command instanceof DeleteGameObjectHierarchyCommand,
                "OUTCOME_UNKNOWN");
        requireAbsent(keys, "OUTCOME_UNKNOWN");
        context.selectionService().reconcileActiveSelection(removed);
        return new Result(ref, fields, new Proof(key, before, null, keys, Map.of(), "delete_entity"), null);
    }

    /** Cold deletion preflight. Walk nested OBJECT values, including nonselected owners and pending creations. */
    void requireNoSurvivingReferences(Set<Integer> keys) {
        IntArray all = new IntArray();
        context.identityRegistry().collectIndexedEntityIds(all);
        var mapper = world.getMapper(CustomPropertiesComponent.class);
        for (int i = 0; i < all.size; i++) {
            int owner = all.get(i);
            var custom = mapper.getSafe(owner, null);
            if (custom != null && custom.properties != null && !keys.contains(stable(context, owner))) {
                custom.properties.visitObjectReferences(target -> require(!keys.contains(target), "OBJECT_REFERENCE_IN_USE"));
            }
        }
    }

    private void requireAbsent(List<Integer> keys, String reason) {
        for (int key : keys) {
            require(context.identityRegistry().findByStableId(key) < 0, reason);
        }
    }

    Position undo(Proof proof, Runnable action) {
        IntSet removed = new IntSet();
        if (proof.before != null) {
            layerIndex(proof.before.layer);
        }
        if (proof.after == null) {
            requireAbsent(proof.affected, "UNDO_CONFLICT");
        } else {
            int id = context.identityRegistry().findByStableId(proof.root);
            require(id >= 0 && proof.after.equals(state(id)), "UNDO_CONFLICT");
            if (proof.before == null) {
                for (var entry : proof.copies.entrySet()) {
                    int copy = context.identityRegistry().findByStableId(entry.getKey());
                    require(copy >= 0 && entry.getValue().equals(state(copy)), "UNDO_CONFLICT");
                }
                requireNoSurvivingReferences(Set.copyOf(proof.affected));
                for (int key : proof.affected) {
                    int part = context.identityRegistry().findByStableId(key);
                    require(part >= 0, "UNDO_CONFLICT");
                    removed.add(part);
                }
            }
        }
        action.run();
        if (proof.before == null) {
            requireAbsent(proof.affected, "OUTCOME_UNKNOWN");
            context.selectionService().reconcileActiveSelection(removed);
            return null;
        }
        for (int key : proof.affected) {
            require(context.identityRegistry().findByStableId(key) >= 0, "OUTCOME_UNKNOWN");
        }
        int id = context.identityRegistry().findByStableId(proof.root);
        require(proof.before.equals(state(id)), "OUTCOME_UNKNOWN");
        return proof.before.position;
    }
}
