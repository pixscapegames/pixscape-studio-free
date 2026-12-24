package games.pixscape.studio.service.property;

import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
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
import games.pixscape.studio.history.commands.EditTransformCommand;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.AlignService;
import games.pixscape.studio.service.GroupTransform;
import games.pixscape.studio.service.EntityPlacementService;
import games.pixscape.studio.service.EntityPlacementService.Plan;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService;
import games.pixscape.studio.service.property.EntityPropertyService.Key;
import games.pixscape.studio.service.property.EntityPropertyService.Projection;
import games.pixscape.studio.service.property.EntityPropertyService.Status;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Synchronous, document-local planning and execution on the editor thread. */
public final class SceneBatch {
    public static final int MAX_OPERATIONS = 128;
    public static final int MAX_COPIES = 32;
    public static final int MAX_PLACEMENT_TARGETS = 64;
    public static final int MAX_TARGET_VISITS = 256;
    private static final int MAX_CONTENT = 2048;
    public static final int MAX_NAME = 256;
    public static final int MAX_LABEL = 80;

    public sealed interface Reference permits Existing, Created {}
    public record Existing(int stable) implements Reference {}
    public record Created(int operationIndex) implements Reference {}
    public sealed interface Operation permits Single, Group {}
    public sealed interface Group extends Operation permits Align, Transform {
        List<Reference> entities();

        String label();
    }
    public record Transform(List<Reference> entities, GroupTransform action) implements Group {
        public Transform {
            entities = List.copyOf(entities);
        }

        public String label() {
            return switch (action.mode()) {
                case TRANSLATE -> "Move Selection";
                case ROTATE -> "Rotate Selection";
                case SCALE -> "Scale Selection";
            };
        }
    }
    public sealed interface Single extends Operation permits Duplicate, Edit {
        Reference target();
    }
    public record Duplicate(Reference target, float dx, float dy) implements Single {}
    public record Edit(Reference target, Map<Key<?>, Object> values) implements Single {
        public Edit {
            values = Map.copyOf(values);
        }
    }

    public record Align(List<Reference> entities, Reference reference, AlignService.Operation mode,
                        Double gap) implements Group {
        public Align {
            entities = List.copyOf(entities);
        }

        public String label() {
            return mode.label();
        }
    }

    public record Result(List<Boolean> changes, int affected, int copies, int dataUnits,
                         Map<Integer, Integer> created, List<Integer> targets,
                         Map<Integer, Plan> placements, int visits) {}

    public static final class Invalid extends IllegalArgumentException {
        public final int index;

        public final Double missingSpace;

        Invalid(int index, String reason) {
            this(index, reason, null);
        }

        Invalid(int index, String reason, Double missingSpace) {
            super(reason);
            this.missingSpace = missingSpace;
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
        return run(revision, label, operations, dryRun, validateAssets, null);
    }

    /** The wider native hierarchy contract applies only to a single live placement. */
    public Result group(long revision, Group alignment, EntityPlacementService live) {
        if (live == null || !live.isBoundTo(world)) {
            throw new Invalid(-1, "BUSY");
        }
        return run(revision, alignment.label(), List.of(alignment), false, null, live);
    }

    private Result run(long revision, String label, List<Operation> operations, boolean dryRun,
                       Consumer<EntityGraph> validateAssets, EntityPlacementService live) {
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
        var placements = new HashMap<Integer, Plan>();
        int visits = 0;
        for (int i = 0; i < operations.size(); i++) {
            var operation = operations.get(i);
            visits += operation instanceof Group group ? group.entities().size() : 1;
            if (visits > MAX_TARGET_VISITS) {
                throw new Invalid(i, "PLACEMENT_LIMIT");
            }
            if (operation instanceof Group alignment) {
                var plan = place(i, alignment, live, originals, copies, steps);
                placements.put(i, plan);
                changes.add(!plan.moves().isEmpty());
                continue;
            }
            Slot source = resolve(i, ((Single) operation).target(), originals, copies, false);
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
                Map.copyOf(created), List.copyOf(targets), Map.copyOf(placements), visits);
    }

    private Slot resolve(int i, Reference ref, Map<Integer, Slot> originals, Map<Integer, Slot> copies,
                         boolean nativePlacement) {
        if (ref instanceof Existing existing) {
            return originals.computeIfAbsent(existing.stable, stable -> original(i, stable, nativePlacement));
        }
        if (ref instanceof Created created && copies.containsKey(created.operationIndex)) {
            return copies.get(created.operationIndex);
        }
        throw new Invalid(i, "INVALID_REFERENCE");
    }

    private Plan place(int i, Group group, EntityPlacementService live, Map<Integer, Slot> originals,
                       Map<Integer, Slot> copies, List<AtomicCommand.Step> steps) {
        var refs = group.entities();
        if (refs.size() < 2 || refs.size() > MAX_PLACEMENT_TARGETS) {
            throw new Invalid(i, "PLACEMENT_LIMIT");
        }
        if (new HashSet<>(refs).size() != refs.size()) {
            throw new Invalid(i, "DUPLICATE_TARGET");
        }
        int reference = 0;
        if (group instanceof Align align && align.reference != null) {
            reference = refs.indexOf(align.reference);
            if (reference < 0 || !align.mode.usesReference()) {
                throw new Invalid(i, "INVALID_PLACEMENT_REFERENCE");
            }
        }
        var slots = new ArrayList<Slot>(refs.size());
        var entities = new IntArray(refs.size());
        var projected = new ArrayList<EntityPlacementService.Projected>();
        for (var ref : refs) {
            Slot slot = resolve(i, ref, originals, copies, live != null);
            slots.add(slot);
            int id = registry.findByStableId(slot.template);
            if (live != null) {
                entities.add(id);
            } else {
                int order = ref instanceof Created copy ? copy.operationIndex : -1;
                projected.add(new EntityPlacementService.Projected(id, slot.state.pose(), order));
            }
        }
        Plan plan;
        EntityPropertyService.Field field = EntityPropertyService.Field.X;
        var service = live != null ? live : new EntityPlacementService(world, context.selectionService(), () -> null);
        try {
            if (group instanceof Transform transform) {
                var action = transform.action;
                plan = live != null ? service.transform(entities, action, MAX_CONTENT)
                        : service.transformProjected(projected, action);
                field = switch (action.mode()) {
                    case TRANSLATE -> EntityPropertyService.Field.X;
                    case ROTATE -> EntityPropertyService.Field.ROTATION;
                    case SCALE -> EntityPropertyService.Field.SCALE;
                };
            } else {
                var align = (Align) group;
                plan = live != null ? service.current(entities, reference, align.mode, MAX_CONTENT, align.gap)
                        : service.projected(projected, reference, align.mode, align.gap);
            }
        } catch (EntityPlacementService.Invalid invalid) {
            throw new Invalid(i, invalid.getMessage(), invalid.missingSpace);
        } catch (IllegalArgumentException invalid) {
            throw new Invalid(i, "INVALID_HIERARCHY");
        }
        for (var move : plan.moves()) {
            var slot = slots.get(move.index());
            var before = slot.state;
            slot.state = new Projection(move.after(), before.name(), before.visible());
            // The plan is already in local pivot coordinates. Do not apply Inspector origin offsets again.
            steps.add(new PropertyEdit(i, slot, field, before, slot.state));
        }
        return plan;
    }

    private Slot original(int i, int stable, boolean nativePlacement) {
        int entity = registry.findByStableId(stable);
        if (stable <= 0 || entity < 0 || registry.getStableId(entity) != stable) {
            throw new Invalid(i, "INVALID_REFERENCE");
        }
        var meta = world.getMapper(EntityMetaComponent.class).getSafe(entity, null);
        var index = world.getMapper(EntityIndexComponent.class).getSafe(entity, null);
        var state = context.entityProperties().target(entity).snapshot();
        if (state == null || state.name() == null || index == null
                || world.getMapper(PhysicsJointComponent.class).has(entity)
                || world.getMapper(TiledLayerComponent.class).has(entity)
                || TiledEntityRole.of(world, entity) != TiledEntityRole.NONE) {
            throw new Invalid(i, "UNSUPPORTED_TARGET");
        }
        if (!nativePlacement && (meta == null || (meta.kind != EntityKind.SPRITE && meta.kind != EntityKind.ANIMATION)
                || world.getMapper(GameObjectComponent.class).has(entity)
                || world.getMapper(GameObjectMemberComponent.class).has(entity)
                || world.getMapper(PhysicsBodyComponent.class).has(entity)
                || world.getMapper(PhysicsShapesComponent.class).has(entity)
                || world.getMapper(SpatialRepresentationComponent.class).has(entity)
                || world.getMapper(RenderRepeatComponent.class).has(entity)
                || world.getMapper(PointLightComponent.class).has(entity)
                || world.getMapper(ConeLightComponent.class).has(entity))) {
            throw new Invalid(i, "UNSUPPORTED_TARGET");
        }
        int layer = context.layerService().getEffectiveLayerEntity(entity);
        if (layer < 0 || !context.layerService().isLayerEntity(layer) || registry.getStableId(layer) <= 0
                || registry.findByStableId(registry.getStableId(layer)) != layer
                || !world.getMapper(GameObjectMemberComponent.class).has(entity)
                && (context.layerService().getLayerEntity(index.layerIndex) != layer
                || world.getMapper(LayerComponent.class).get(layer).layerIndex != index.layerIndex)) {
            throw new Invalid(i, "INCOMPATIBLE_LAYER");
        }
        var flags = world.getMapper(LayerMetaComponent.class).getSafe(layer, null);
        if (flags != null && flags.locked) {
            throw new Invalid(i, "LAYER_LOCKED");
        }
        if (!nativePlacement && state.name().length() > MAX_NAME) {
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
                    && registry.findByStableId(layerStable) == context.layerService().getEffectiveLayerEntity(id)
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
            return slot.matches(applied ? after : before)
                    && (!(command instanceof EditTransformCommand edit) || edit.repeatMatches(applied));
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
