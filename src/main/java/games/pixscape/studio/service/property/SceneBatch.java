package games.pixscape.studio.service.property;

import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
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
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.event.Notifications;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.GraphCreation;
import games.pixscape.studio.history.commands.EditTransformCommand;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.AlignService;
import games.pixscape.studio.service.GroupTransform;
import games.pixscape.studio.service.EntityPlacementService;
import games.pixscape.studio.service.EntityPlacementService.Plan;
import games.pixscape.studio.service.entitygraph.DuplicationLimits;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphEntry;
import games.pixscape.studio.service.entitygraph.SelectionDuplication;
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
    public static final int MAX_COPIES = DuplicationLimits.MAX_COPIES;
    public static final int MAX_PLACEMENT_TARGETS = 64;
    public static final int MAX_TARGET_VISITS = DuplicationLimits.MAX_TARGET_VISITS;
    public static final int MAX_CONTENT = DuplicationLimits.MAX_CONTENT;
    public static final int MAX_NAME = 256;
    public static final int MAX_LABEL = 80;

    public sealed interface Reference permits Existing, Created {}
    public record Existing(int stable) implements Reference {}
    public record Created(int operationIndex, int outputIndex) implements Reference {}
    public sealed interface Operation permits Duplicate, Edit, Group, LayerAction, Transfer {}
    public record Transfer(Reference target, LayerProjection.Ref destination) implements Operation {}
    public record LayerAction(LayerProjection.Action action) implements Operation {}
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
    public record Duplicate(List<Reference> entities, float dx, float dy) implements Operation {
        public Duplicate {
            entities = List.copyOf(entities);
        }

        public Duplicate(Reference target, float dx, float dy) {
            this(List.of(target), dx, dy);
        }
    }

    public record Edit(Reference target, Map<Key<?>, Object> values) implements Operation {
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
                         Map<Created, Integer> created, List<Integer> targets,
                         Map<Integer, Plan> placements, int visits, Map<Integer, LayerProjection.Change> layers,
                         Map<Integer, BatchOrder.Transfer> transfers, LayerProjection.Proof layerProof,
                         Map<Integer, FinalState> finalStates, int representative) {}

    public record FinalState(long history, int layerStable, int z, Projection state) {
        public boolean matches(SceneEditorContext context, int stable) {
            var registry = context.identityRegistry();
            int id = registry.findByStableId(stable);
            if (id < 0 || context.historyManager().historyIds().historyIdOfEntity(id) != history
                    || registry.findByStableId(layerStable) != context.layerService().getEffectiveLayerEntity(id)) {
                return false;
            }
            var index = context.world().getMapper(EntityIndexComponent.class).getSafe(id, null);
            return index != null && index.zIndex == z && state.sameAs(context.entityProperties().target(id).snapshot());
        }
    }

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

    private final SceneEditorDocument document;

    public SceneBatch(SceneEditorContext context) {
        this(context, null);
    }

    public SceneBatch(SceneEditorContext context, SceneEditorDocument document) {
        this.document = document;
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
        var copies = new LinkedHashMap<Created, Slot>();
        var creations = new ArrayList<GraphCreation>();
        var templates = new HashMap<Integer, SpriteTemplate>();
        var steps = new ArrayList<AtomicCommand.Step>();
        var changes = new ArrayList<Boolean>();
        var budget = new SpriteTemplate.Budget();
        var placements = new HashMap<Integer, Plan>();
        var layerChanges = new HashMap<Integer, LayerProjection.Change>();
        var transfers = new HashMap<Integer, BatchOrder.Transfer>();
        LayerProjection projection = null;
        BatchOrder order = null;
        for (int i = 0; i < operations.size(); i++) {
            if (operations.get(i) instanceof LayerAction || operations.get(i) instanceof Transfer) {
                if (document == null || document.context() != context) {
                    throw new Invalid(i, "BUSY");
                }
                try {
                    projection = new LayerProjection(context, steps, id -> {
                        for (var graph : creations) {
                            if (graph.detached(id)) {
                                return true;
                            }
                        }
                        return false;
                    });
                    order = new BatchOrder(document, projection);
                } catch (LayerProjection.Invalid refused) {
                    throw new Invalid(i, refused.getMessage());
                }
                break;
            }
        }
        int visits = 0;
        for (int i = 0; i < operations.size(); i++) {
            var operation = operations.get(i);
            visits += operation instanceof Group group ? group.entities().size()
                    : operation instanceof Duplicate duplicate ? duplicate.entities.size() : 1;
            if (visits > MAX_TARGET_VISITS) {
                throw new Invalid(i, "PLACEMENT_LIMIT");
            }
            try {
                if (operation instanceof LayerAction op) {
                    var action = op.action;
                    if (action instanceof LayerProjection.Create create) {
                        budget.charge(256 + create.name().length());
                    } else if (action instanceof LayerProjection.Edit edit) {
                        var patch = edit.patch();
                        budget.charge((patch.name() == null ? 0 : patch.name().length())
                                + (patch.description() == null ? 0 : patch.description().length()));
                    }
                    var change = projection.plan(i, action);
                    layerChanges.put(i, change);
                    changes.add(change.changed());
                    continue;
                }
                if (operation instanceof Transfer move) {
                    var slot = resolve(i, move.target(), originals, copies, order, false);
                    var transfer = order.plan(i, slot.item, move.destination(), slot.template, slot.state, steps);
                    changes.add(transfer.changed());
                    transfers.put(i, transfer);
                    if (transfer.changed()) {
                        slot.changed = true;
                    }
                    continue;
                }
                if (operation instanceof Group alignment) {
                    var plan = place(i, alignment, live, originals, copies, order, steps);
                    placements.put(i, plan);
                    changes.add(!plan.moves().isEmpty());
                    continue;
                }
                if (operation instanceof Duplicate duplicate) {
                    var creation = duplicate(i, duplicate, originals, copies, order, projection, templates, budget, validateAssets);
                    steps.addAll(creation.steps());
                    creations.add(creation);
                    changes.add(true);
                } else {
                    Slot source = resolve(i, ((Edit) operation).target(), originals, copies, order, false);
                    int base = registry.findByStableId(source.template);
                    var before = source.state;
                    var values = ((Edit) operation).values;
                    if (values.get(EntityPropertyService.NAME) instanceof String name) {
                        if (name.length() > MAX_NAME) {
                            throw new Invalid(i, "NAME_LIMIT");
                        }
                        budget.charge(name.length());
                    }
                    var edit = context.entityProperties().target(base).project(before, values);
                    if (edit.result().status() == Status.REFUSED) {
                        throw new Invalid(i, edit.result().reason().name());
                    }
                    boolean changed = edit.result().status() == Status.APPLIED;
                    changes.add(changed);
                    if (changed) {
                        source.changed = true;
                        source.state = edit.after();
                        steps.add(new PropertyEdit(i, source, values.keySet().iterator().next(), before, source.state));
                    }
                }
            } catch (SpriteTemplateFailure refused) {
                throw new Invalid(i, refused.getMessage());
            } catch (LayerProjection.Invalid refused) {
                throw new Invalid(i, refused.getMessage());
            }
        }
        var created = new LinkedHashMap<Created, Integer>();
        var targets = new ArrayList<Integer>();
        LayerProjection.Proof layerProof = null;
        var states = new HashMap<Integer, FinalState>();
        int representative = -1;
        if (!dryRun && !steps.isEmpty()) {
            if (history.getMutationRevision() != revision || !history.isIdle() || !context.isActive()) {
                throw new Invalid(-1, "STALE_REVISION");
            }
            var layers = projection;
            int cursor = history.getCursor();
            var command = new AtomicCommand(label, steps, new AtomicCommand.Completion() {
                @Override
                public void settle(boolean undo) {
                    for (var creation : creations) {
                        creation.settle(undo);
                    }
                    if (layers != null) {
                        layers.finish(true, undo);
                    }
                }

                @Override
                public void finish(boolean committed, boolean undo, boolean first) {
                    var notifications = new Notifications();
                    if (!committed && first) {
                        for (var slot : originals.values()) {
                            if (slot.boundHere) {
                                ids.unbindHistoryId(slot.history);
                            }
                        }
                    }
                    for (var creation : creations) {
                        notifications.run(() -> creation.finish(committed, undo, first));
                    }
                    if (layers != null) {
                        if (!committed) {
                            layers.finish(false, undo);
                        } else if (undo) {
                            layers.expireCreatedLayers(notifications);
                            expireCopies(creations, notifications);
                        }
                    }
                    notifications.check();
                }

                @Override
                public void afterRejection() {
                    if (layers != null) {
                        layers.afterRejection();
                    }
                }
            });
            try {
                history.execute(command);
            } catch (AtomicCommand.Failure failed) {
                throw failed;
            } catch (IllegalStateException failed) {
                var invalid = new Invalid(-1, "OUTCOME_UNKNOWN");
                invalid.initCause(failed);
                throw invalid;
            } finally {
                if (layers == null && !creations.isEmpty() && history.undoHead() == command) {
                    history.onRedoDiscard(() -> {
                        var notifications = new Notifications();
                        expireCopies(creations, notifications);
                        notifications.check();
                    });
                }
            }
            if (command.failure() != null) {
                throw command.failure();
            }
            layerProof = layers == null ? null : layers.proof(order.neighbours());
            if (history.undoHead() != command || history.getMutationRevision() != revision + 1
                    || history.getCursor() != cursor + 1 || layerProof != null && !layerProof.matches(context, true)) {
                throw new Invalid(-1, "OUTCOME_UNKNOWN");
            }
            targets.addAll(originals.keySet());
            copies.forEach((index, slot) -> created.put(index, slot.stable));
            targets.addAll(created.values());
            if (layers != null) {
                var slots = new ArrayList<>(originals.values());
                slots.addAll(copies.values());
                for (var slot : slots) {
                    var value = new FinalState(slot.history, slot.item.layer.identity.stable(), slot.item.z, slot.state);
                    if (!value.matches(context, slot.stable)) {
                        throw new Invalid(-1, "OUTCOME_UNKNOWN");
                    }
                    states.put(slot.stable, value);
                    if (representative < 0 && (slot.changed || slot.order >= 0)) {
                        representative = slot.stable;
                    }
                }
            } else {
                representative = targets.getFirst();
            }
        }
        return new Result(List.copyOf(changes), originals.size() + copies.size(), copies.size(), budget.used,
                Map.copyOf(created), List.copyOf(targets), Map.copyOf(placements), visits, Map.copyOf(layerChanges),
                Map.copyOf(transfers), layerProof, Map.copyOf(states), representative);
    }

    private GraphCreation duplicate(int i, Duplicate duplicate, Map<Integer, Slot> originals,
                                    Map<Created, Slot> copies, BatchOrder roots, LayerProjection layers,
                                    Map<Integer, SpriteTemplate> templates,
                                    SpriteTemplate.Budget budget, Consumer<EntityGraph> validateAssets) {
        var refs = duplicate.entities;
        if (refs.isEmpty() || refs.size() > MAX_COPIES - copies.size()) {
            throw new Invalid(i, "COPY_LIMIT");
        }
        var keys = new HashMap<Reference, Integer>();
        var sources = new ArrayList<Slot>();
        var order = new ArrayList<SelectionDuplication.Order>();
        for (var ref : refs) {
            int key = sources.size() + 1;
            if (keys.put(ref, key) != null) {
                throw new Invalid(i, "DUPLICATE_TARGET");
            }
            var slot = resolve(i, ref, originals, copies, roots, false);
            int base = registry.findByStableId(slot.template);
            long tie = slot.order < 0 ? base : (long) Integer.MAX_VALUE + slot.order;
            order.add(new SelectionDuplication.Order(key, slot.layer(), -1, slot.z(), tie));
            sources.add(slot);
        }
        try {
            var destinations = SelectionDuplication.destinations(order);
            var entries = new ArrayList<EntityGraphEntry>();
            var outputs = new ArrayList<Slot>();
            var initial = new ArrayList<Expected>();
            for (var source : sources) {
                int key = entries.size() + 1;
                var before = source.state;
                var pose = before.pose();
                float x = pose.x() + duplicate.dx;
                float y = pose.y() + duplicate.dy;
                if (!Float.isFinite(x) || !Float.isFinite(y)) {
                    throw new Invalid(i, "INVALID_COORDINATES");
                }
                var after = new Projection(pose.withX(x).withY(y), before.name(), before.visible());
                var template = templates.computeIfAbsent(source.template, stable ->
                        SpriteTemplate.capture(world, registry.findByStableId(stable), validateAssets));
                budget.charge(template.units() + after.name().length());
                var copy = new Slot(source.template, source.layer(), source.layerStable, destinations.get(key).z(), after);
                copy.order = copies.size();
                if (roots != null) {
                    copy.item = roots.copy(source.item, () -> copy.stable, copy.order, copy.z);
                }
                var properties = PropertyReferenceMapper.remap(template.entry().customProperties(), stable -> {
                    if (stable == -1) {
                        return -1;
                    }
                    // A copied source points to the exact sibling produced by its earlier operation.
                    var target = source.links.getOrDefault(stable, new Existing(stable));
                    Integer local = keys.get(target);
                    if (local == null) {
                        throw new Invalid(i, "DUPLICATE_REJECTED");
                    }
                    copy.links.put(stable, new Created(i, local - 1));
                    return local;
                });
                entries.add(template.project(world, key, after, properties));
                copies.put(new Created(i, key - 1), copy);
                outputs.add(copy);
                initial.add(copy.expected(after));
            }
            var graph = new EntityGraph(entries);
            if (layers == null) {
                graphs.validateDuplicate(graph, destinations);
            } else {
                graphs.validateDuplicate(graph, destinations, layers::originalIndex);
            }
            return new GraphCreation(context, i, graph.size(),
                    () -> graphs.prepareDuplicate(graph, destinations, 0, 0), result -> {
                for (int output = 0; output < outputs.size(); output++) {
                    var copy = outputs.get(output);
                    int id = result.sourceToCreated().get(output + 1, -1);
                    if (copy.stable <= 0) {
                        copy.stable = registry.getStableId(id);
                        copy.history = ids.historyIdOfEntity(id);
                    }
                    if (!copy.matches(initial.get(output))) {
                        throw new IllegalStateException("Unexpected duplicate state.");
                    }
                }
            });
        } catch (Invalid | LayerProjection.Invalid invalid) {
            throw invalid;
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            throw new Invalid(i, "DUPLICATE_REJECTED");
        }
    }

    private Slot resolve(int i, Reference ref, Map<Integer, Slot> originals, Map<Created, Slot> copies,
                         BatchOrder roots, boolean nativePlacement) {
        Slot slot;
        if (ref instanceof Existing existing) {
            slot = originals.computeIfAbsent(existing.stable, stable -> original(i, stable, roots, nativePlacement));
        } else if (ref instanceof Created created && copies.containsKey(created)) {
            slot = copies.get(created);
        } else {
            throw new Invalid(i, "INVALID_REFERENCE");
        }
        if (roots != null) {
            slot.item.layer.writable();
        }
        return slot;
    }

    private Plan place(int i, Group group, EntityPlacementService live, Map<Integer, Slot> originals,
                       Map<Created, Slot> copies, BatchOrder roots, List<AtomicCommand.Step> steps) {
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
            Slot slot = resolve(i, ref, originals, copies, roots, live != null);
            slots.add(slot);
            int id = registry.findByStableId(slot.template);
            if (live != null) {
                entities.add(id);
            } else {
                projected.add(new EntityPlacementService.Projected(id, slot.state.pose(), slot.order));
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
            slot.changed = true;
            slot.state = new Projection(move.after(), before.name(), before.visible());
            // The plan is already in local pivot coordinates. Do not apply Inspector origin offsets again.
            steps.add(new PropertyEdit(i, slot, field, before, slot.state));
        }
        return plan;
    }

    private Slot original(int i, int stable, BatchOrder roots, boolean nativePlacement) {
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
        if (roots == null && flags != null && flags.locked) {
            throw new Invalid(i, "LAYER_LOCKED");
        }
        if (!nativePlacement && state.name().length() > MAX_NAME) {
            throw new Invalid(i, "NAME_LIMIT");
        }
        var source = new Slot(stable, index.layerIndex, registry.getStableId(layer), index.zIndex, state);
        source.item = roots == null ? null : roots.original(stable);
        source.stable = stable;
        source.history = ids.historyIdOfEntity(entity);
        return source;
    }

    private record Expected(Projection state, int layer, int z, LayerProjection.Entry owner) {}

    private final class Slot {
        BatchOrder.Item item;
        boolean changed;
        final int template;
        final int layer;
        final int layerStable;
        final int z;
        Projection state;
        int stable = -1;
        long history = -1;
        boolean boundHere;
        int order = -1;
        final Map<Integer, Reference> links = new HashMap<>();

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

        int layer() {
            return item == null ? layer : item.layer.index;
        }

        int z() {
            return item == null ? z : item.z;
        }

        Expected expected(Projection value) {
            return new Expected(value, layer(), z(), item == null ? null : item.layer);
        }

        boolean matches(Expected value) {
            int id = resolve();
            if (id < 0 || registry.getStableId(id) != stable || ids.historyIdOfEntity(id) != history
                    || (history > 0 && ids.entityOfHistoryId(history) != id)) {
                return false;
            }
            var index = world.getMapper(EntityIndexComponent.class).getSafe(id, null);
            int owner = value.owner == null ? layerStable : value.owner.identity.stable();
            return index != null && index.layerIndex == value.layer && index.zIndex == value.z
                    && registry.findByStableId(owner) == context.layerService().getEffectiveLayerEntity(id)
                    && value.state.sameAs(context.entityProperties().target(id).snapshot());
        }
    }

    private final class PropertyEdit implements AtomicCommand.Step {
        private final int index;
        private final Slot slot;
        private final Key<?> key;
        private final Expected before;
        private final Expected after;
        private Command command;

        PropertyEdit(int index, Slot slot, Key<?> key, Projection before, Projection after) {
            this.index = index;
            this.slot = slot;
            this.key = key;
            this.before = slot.expected(before);
            this.after = slot.expected(after);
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
                command = context.entityProperties().target(id).projectedCommand(key, before.state, after.state);
            }
            return command;
        }
    }

    private static void expireCopies(List<GraphCreation> creations, Notifications notifications) {
        for (var creation : creations) {
            notifications.run(creation::expireCopies);
        }
    }
}
