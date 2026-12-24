package games.pixscape.studio.service.property;

import com.artemis.World;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.RenderRepeatComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService;
import games.pixscape.studio.service.property.EntityPropertyService.Key;
import games.pixscape.studio.service.property.EntityPropertyService.Projection;
import games.pixscape.studio.service.property.EntityPropertyService.Status;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Synchronous, document-local planning and execution on the editor thread. */
public final class SceneBatch {
    public static final int MAX_OPERATIONS = 128;
    public static final int MAX_COPIES = 32;
    public static final int MAX_NAME = 256;
    public static final int MAX_LABEL = 80;

    public sealed interface Reference permits Existing, Created {}
    public record Existing(int stable) implements Reference {}
    public record Created(int operationIndex) implements Reference {}
    public sealed interface Operation permits Duplicate, Edit {
        Reference target();
    }
    public record Duplicate(Reference target, float dx, float dy) implements Operation {}
    public record Edit(Reference target, Map<Key<?>, Object> values) implements Operation {
        public Edit {
            values = Map.copyOf(values);
        }
    }

    public record Result(List<Boolean> changes, int affected, int copies, int dataUnits,
                         Map<Integer, Integer> created, List<Integer> targets) {}

    public static final class Invalid extends IllegalArgumentException {
        public final int index;

        Invalid(int index, String reason) {
            super(reason);
            this.index = index;
        }
    }

    private final SceneEditorContext context;
    private final World world;
    private final HistoryIdRegistry ids;
    private final IdentityRegistry registry;
    private final EntityGraphInstantiationService graphs;

    public SceneBatch(SceneEditorContext context) {
        this.context = context;
        world = context.world();
        ids = context.historyManager().historyIds();
        registry = context.identityRegistry();
        graphs = new EntityGraphInstantiationService(world, context.historyManager(), registry, null, () -> false);
    }

    /** Validation is read-only. Asset checks are supplied by the document owner, never retained by history. */
    public Result apply(long revision, String label, List<Operation> operations, boolean dryRun,
                        Consumer<EntityGraph> validateAssets) {
        var history = context.historyManager();
        if (context.documentType() != EditorDocumentType.SCENE || !context.isActive()
                || context.world() != world || !history.isIdle()) {
            throw new Invalid(-1, "BUSY");
        }
        if (revision != history.getMutationRevision()) {
            throw new Invalid(-1, "STALE_REVISION");
        }
        if (label == null || label.isBlank() || label.length() > MAX_LABEL
                || label.chars().anyMatch(Character::isISOControl)) {
            throw new Invalid(-1, "INVALID_LABEL");
        }
        if (operations.isEmpty() || operations.size() > MAX_OPERATIONS) {
            throw new Invalid(operations.isEmpty() ? -1 : MAX_OPERATIONS, "OPERATION_LIMIT");
        }
        var originals = new LinkedHashMap<Integer, Slot>();
        var copies = new HashMap<Integer, Slot>();
        var templates = new HashMap<Integer, SpriteTemplate>();
        var steps = new ArrayList<AtomicCommand.Step>();
        var changes = new ArrayList<Boolean>();
        var budget = new SpriteTemplate.Budget();
        for (int i = 0; i < operations.size(); i++) {
            var operation = operations.get(i);
            Slot source;
            if (operation.target() instanceof Existing existing) {
                source = originals.get(existing.stable);
                if (source == null) {
                    source = original(i, existing.stable);
                    originals.put(existing.stable, source);
                }
            } else if (operation.target() instanceof Created created && copies.containsKey(created.operationIndex)) {
                source = copies.get(created.operationIndex);
            } else {
                throw new Invalid(i, "INVALID_REFERENCE");
            }
            int base = registry.findByStableId(source.template);
            var before = source.state;
            if (operation instanceof Duplicate duplicate) {
                if (copies.size() >= MAX_COPIES) {
                    throw new Invalid(i, "COPY_LIMIT");
                }
                var pose = before.pose();
                float x = pose.x() + duplicate.dx;
                float y = pose.y() + duplicate.dy;
                if (!Float.isFinite(x) || !Float.isFinite(y)) {
                    throw new Invalid(i, "INVALID_COORDINATES");
                }
                var after = new Projection(pose.withX(x).withY(y), before.name(), before.visible());
                var template = templates.get(source.template);
                if (template == null) {
                    template = SpriteTemplate.capture(world, base, i, validateAssets);
                    templates.put(source.template, template);
                }
                budget.charge(i, template.units() + after.name().length());
                var graph = template.project(world, after);
                try {
                    graphs.validateDuplicate(graph, source.layer);
                } catch (IllegalArgumentException | IllegalStateException rejected) {
                    throw new Invalid(i, "DUPLICATE_REJECTED");
                }
                var copy = new Slot(source.template, source.layer, source.layerStable, source.z, after);
                copies.put(i, copy);
                steps.add(new Creation(i, copy, graph, after));
                changes.add(true);
            } else {
                var values = ((Edit) operation).values;
                if (values.get(EntityPropertyService.NAME) instanceof String name) {
                    if (name.length() > MAX_NAME) {
                        throw new Invalid(i, "NAME_LIMIT");
                    }
                    budget.charge(i, name.length());
                }
                var edit = context.entityProperties().target(base).project(before, values);
                if (edit.result().status() == Status.REFUSED) {
                    throw new Invalid(i, edit.result().reason().name());
                }
                boolean changed = edit.result().status() == Status.APPLIED;
                changes.add(changed);
                if (changed) {
                    source.state = edit.after();
                    steps.add(new PropertyEdit(i, source, values.keySet().iterator().next(), before, source.state));
                }
            }
        }
        var created = new HashMap<Integer, Integer>();
        var targets = new ArrayList<Integer>();
        if (!dryRun && !steps.isEmpty()) {
            if (history.getMutationRevision() != revision || !history.isIdle() || !context.isActive()) {
                throw new Invalid(-1, "STALE_REVISION");
            }
            var command = new AtomicCommand(label, steps, (committed, undo, first) ->
                    finish(originals, copies, committed, undo, first));
            history.execute(command);
            if (command.failure() != null) {
                throw command.failure();
            }
            if (history.undoHead() != command || history.getMutationRevision() != revision + 1) {
                throw new Invalid(-1, "OUTCOME_UNKNOWN");
            }
            targets.addAll(originals.keySet());
            copies.forEach((index, slot) -> created.put(index, slot.stable));
            targets.addAll(created.values());
        }
        return new Result(List.copyOf(changes), originals.size() + copies.size(), copies.size(), budget.used,
                Map.copyOf(created), List.copyOf(targets));
    }

    private Slot original(int i, int stable) {
        int entity = registry.findByStableId(stable);
        if (stable <= 0 || entity < 0 || registry.getStableId(entity) != stable) {
            throw new Invalid(i, "INVALID_REFERENCE");
        }
        var meta = world.getMapper(EntityMetaComponent.class).getSafe(entity, null);
        var index = world.getMapper(EntityIndexComponent.class).getSafe(entity, null);
        var state = context.entityProperties().target(entity).snapshot();
        if (meta == null || (meta.kind != EntityKind.SPRITE && meta.kind != EntityKind.ANIMATION)
                || state == null || state.name() == null || index == null
                || world.getMapper(GameObjectComponent.class).has(entity)
                || world.getMapper(GameObjectMemberComponent.class).has(entity)
                || world.getMapper(PhysicsJointComponent.class).has(entity)
                || world.getMapper(PhysicsBodyComponent.class).has(entity)
                || world.getMapper(PhysicsShapesComponent.class).has(entity)
                || world.getMapper(SpatialRepresentationComponent.class).has(entity)
                || world.getMapper(RenderRepeatComponent.class).has(entity)
                || world.getMapper(PointLightComponent.class).has(entity)
                || world.getMapper(ConeLightComponent.class).has(entity)
                || world.getMapper(TiledLayerComponent.class).has(entity)
                || TiledEntityRole.of(world, entity) != TiledEntityRole.NONE) {
            throw new Invalid(i, "UNSUPPORTED_TARGET");
        }
        int layer = context.layerService().getEffectiveLayerEntity(entity);
        if (layer < 0 || !context.layerService().isLayerEntity(layer) || registry.getStableId(layer) <= 0
                || registry.findByStableId(registry.getStableId(layer)) != layer
                || context.layerService().getLayerEntity(index.layerIndex) != layer
                || world.getMapper(LayerComponent.class).get(layer).layerIndex != index.layerIndex) {
            throw new Invalid(i, "INCOMPATIBLE_LAYER");
        }
        var flags = world.getMapper(LayerMetaComponent.class).getSafe(layer, null);
        if (flags != null && flags.locked) {
            throw new Invalid(i, "LAYER_LOCKED");
        }
        if (state.name().length() > MAX_NAME) {
            throw new Invalid(i, "NAME_LIMIT");
        }
        var source = new Slot(stable, index.layerIndex, registry.getStableId(layer), index.zIndex, state);
        source.stable = stable;
        source.history = ids.historyIdOfEntity(entity);
        return source;
    }

    private final class Slot {
        final int template;
        final int layer;
        final int layerStable;
        final int z;
        Projection state;
        int stable = -1;
        long history = -1;
        boolean boundHere;
        // Only valid inside a transition. Never used to resolve a historical target.
        int detached = -1;

        Slot(int template, int layer, int layerStable, int z, Projection state) {
            this.template = template;
            this.layer = layer;
            this.layerStable = layerStable;
            this.z = z;
            this.state = state;
        }

        int resolve() {
            return stable > 0 ? registry.findByStableId(stable) : -1;
        }

        boolean matches(Projection value) {
            int id = resolve();
            if (id < 0 || registry.getStableId(id) != stable || ids.historyIdOfEntity(id) != history
                    || (history > 0 && ids.entityOfHistoryId(history) != id)) {
                return false;
            }
            var index = world.getMapper(EntityIndexComponent.class).getSafe(id, null);
            return index != null && index.layerIndex == layer && index.zIndex == z
                    && registry.findByStableId(layerStable) == context.layerService().getLayerEntity(layer)
                    && value.sameAs(context.entityProperties().target(id).snapshot());
        }
    }

    private final class PropertyEdit implements AtomicCommand.Step {
        private final int index;
        private final Slot slot;
        private final Key<?> key;
        private final Projection before;
        private final Projection after;
        private Command command;

        PropertyEdit(int index, Slot slot, Key<?> key, Projection before, Projection after) {
            this.index = index;
            this.slot = slot;
            this.key = key;
            this.before = before;
            this.after = after;
        }

        public int index() {
            return index;
        }

        public boolean matches(boolean applied) {
            return slot.matches(applied ? after : before);
        }

        public Command command() {
            if (command == null) {
                int id = slot.resolve();
                if (slot.history <= 0) {
                    slot.history = ids.ensureForEntity(id);
                    slot.boundHere = true;
                }
                command = context.entityProperties().target(id).projectedCommand(key, before, after);
            }
            return command;
        }
    }

    private final class Creation implements AtomicCommand.Step, Command {
        private final int index;
        private final Slot slot;
        private final Projection initial;
        private EntityGraph graph;
        private EntityGraphInstantiationService.PreparedCreation creation;

        Creation(int index, Slot slot, EntityGraph graph, Projection initial) {
            this.index = index;
            this.slot = slot;
            this.graph = graph;
            this.initial = initial;
        }

        public int index() {
            return index;
        }

        public String label() {
            return "Duplicate sprite";
        }

        public boolean matches(boolean applied) {
            return applied ? slot.matches(initial)
                    : slot.resolve() < 0 && ids.entityOfHistoryId(slot.history) < 0;
        }

        public Command command() {
            return this;
        }

        public void redo() {
            if (slot.detached >= 0) {
                ids.bind(slot.detached, slot.history);
                registry.indexEntityImmediately(slot.detached);
                slot.detached = -1;
                return;
            }
            if (creation == null) {
                creation = graphs.prepareDuplicate(graph, slot.layer, 0, 0);
                graph = null;
            }
            // The approved graph contains exactly one root and no joints. Its native
            // creator binds both identities and discards a partially initialized entity.
            creation.command().redo();
            int id = creation.result().createdRootIds().first();
            if (slot.stable <= 0) {
                slot.stable = registry.getStableId(id);
                slot.history = ids.historyIdOfEntity(id);
            }
        }

        public void undo() {
            // Unpublish both indexes immediately. Retain the exact incarnation until commit
            // so an interrupted undo can restore it without changing selection or visuals.
            slot.detached = slot.resolve();
            IdentityRegistry.unindexEntityImmediately(world, slot.detached);
            ids.unbindEntity(slot.detached);
        }
    }

    private void finish(Map<Integer, Slot> originals, Map<Integer, Slot> copies,
                        boolean committed, boolean undo, boolean first) {
        if (!committed && first) {
            for (var slot : originals.values()) {
                if (slot.boundHere) {
                    ids.unbindHistoryId(slot.history);
                }
            }
        }
        if (copies.isEmpty()) {
            return;
        }
        var removed = new IntSet();
        for (var slot : copies.values()) {
            if (slot.detached >= 0) {
                removed.add(slot.detached);
                world.delete(slot.detached);
                slot.detached = -1;
            }
        }
        if (committed) {
            var visuals = context.queueGraphVisuals();
            if (undo) {
                context.selectionService().reconcileActiveSelection(removed);
            } else {
                for (var slot : copies.values()) {
                    int id = slot.resolve();
                    if (world.getMapper(AssetRefComponent.class).has(id)) {
                        visuals.add(id);
                    }
                }
            }
        }
    }
}
