package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.badlogic.gdx.utils.IntMap;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.hierarchy.GameObjectHierarchyMutation;
import games.pixscape.runtime.hierarchy.GameObjectTransformMath;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.service.SpatialRepresentationAuthoring;
import games.pixscape.runtime.spatial.ActorSpatialRectangles;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.initializer.GenericEntityInitializer;
import games.pixscape.studio.history.initializer.GenericEntitySnapshotData;
import games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphEntry;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationResult;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** A private graph, expressed in the destination parent's frame. No reservations until approval. */
public final class SpatialInsertion {
    public record Intent(List<String> visuals, boolean legacy, Supplier<EntityGraphInstantiationResult> accept) {
    }

    /** Detached evidence for confirmation. No world, initializer or deferred action. */
    public record Evidence(int parent, int layerStable, Map<Integer, Long> bindings,
                           Map<Integer, SpatialLightingTransaction.Node> ancestors,
                           Map<Integer, SpatialLightingTransaction.Representation> representations,
                           List<Integer> initialized, List<Integer> converted,
                           ItemMovePreparation.Pose local, boolean inherited) {}

    private final List<Integer> converted = new ArrayList<>();
    private final List<Integer> initialized = new ArrayList<>();
    private final Map<Integer, SpatialLightingTransaction.Representation> representations = new HashMap<>();
    private ItemMovePreparation.Pose root;
    private final boolean inherits;
    private final World world;
    private final HistoryManager history;
    private final IdentityRegistry ids;
    private final EditorDocumentType type;
    private final int parent;
    private final int layer;
    private final int layerStable;
    private final int lights;
    private final boolean legacy;
    private final long revision;
    private final List<String> visuals = new ArrayList<>();
    private final Map<Integer, Long> bindings = new HashMap<>();
    private final Map<Integer, SpatialLightingTransaction.Node> before;
    private final List<GenericEntitySnapshotData> animated = new ArrayList<>();
    private final IntMap<EntityGraphEntry> copies = new IntMap<>();
    private final EntityGraph graph;
    private final boolean spatial;

    public SpatialInsertion(World world, HistoryManager history, EditorDocumentType type, int destination,
                            EntityGraph source, float dx, float dy, int lights) {
        this.world = world;
        this.history = history;
        this.type = type;
        this.lights = lights;
        ids = IdentityRegistry.boundTo(world);
        revision = history.getMutationRevision();
        legacy = history.requiresLegacyCreation(lights);
        parent = ids.getStableId(destination);
        layer = CurrentGameObjectRelations.layerIndex(world, destination);
        layerStable = SpatialActorAdmission.insertionLayer(world, layer, type);
        SpatialActorAdmission.requireGraphDestination(world, source, layer, type);
        int inherited = SpatialActorAdmission.authoredOwner(world, destination);
        inherits = inherited >= 0;
        spatial = inherits || source.entries().stream().anyMatch(e -> e.initializer().hasFootprint());
        before = destinationState();
        for (int id : before.keySet()) {
            bindings.put(id, history.historyIds().historyIdOfEntity(ids.findByStableId(id)));
        }
        var parentWorld = GameObjectHierarchyMutation.captureWorldPose(world, destination);
        var owners = SpatialActorAdmission.graphOwners(source, inherited);
        List<EntityGraphEntry> entries = new ArrayList<>();
        boolean unitAncestors = before.values().stream()
                .allMatch(node -> GameObjectTransformMath.isUnitParentScale(node.pose().component()));
        for (var entry : source.entries()) {
            int id = entry.sourceEntityId();
            int owner = owners.get(id, -1);
            var copy = entry.initializerFor(world);
            var data = copy.toSnapshotData(id);
            if (data.hasJoint) {
                entries.add(entry);
                continue;
            }
            if (!data.hasTransform || !data.hasEntityIndex || !copy.supportsObjectInsertion()) {
                throw new IllegalArgumentException("Object #" + id + " cannot be attached to a Game Object.");
            }
            if (data.hasPhysicsBody && !unitAncestors) {
                throw new IllegalArgumentException("Physics requires every ancestor scale to be (1,1).");
            }
            if (data.surfaceLighting != null && data.surfaceLighting.description != null && data.hasTextureRegion) {
                data.surfaceLighting.description.validate();
            }
            if (data.spatialFootprint != null) data.spatialFootprint.validate();
            if (data.actorSpatialRectangles != null) data.actorSpatialRectangles.validate();
            var pose = new ItemMovePreparation.Pose(data.x, data.y, data.originX, data.originY,
                    data.rotationRad, data.scaleX, data.scaleY).component();
            ItemMovePreparation.Pose.read(pose);
            TransformComponent local = null;
            if (entry.parentSourceEntityId() == -1) {
                pose.x += dx;
                pose.y += dy;
                pose.refreshCaches();
                local = GameObjectTransformMath.worldToLocal(parentWorld, pose, entry.gameObjectRoot(),
                        new TransformComponent());
                root = ItemMovePreparation.Pose.read(local);
            }
            boolean convert = copy.lightingIncompatibility(owner) != null;
            var representation = owner >= 0 ? rectangles(data) : null;
            if (representation != null) {
                var value = SpatialLightingTransaction.Representation.snapshot(representation);
                representations.put(id, value);
                if (!value.equals(SpatialLightingTransaction.Representation.snapshot(data.actorSpatialRectangles))) {
                    initialized.add(id);
                }
            }
            copy.prepareObjectInsertion(local, convert, representation);
            if (representation != null && data.hasAnimation) animated.add(copy.toSnapshotData(id));
            if (copy.lightingIncompatibility(owner) != null) {
                throw new IllegalArgumentException("Incompatible lighting on object #" + id + ".");
            }
            if (convert) {
                converted.add(id);
                String name = data.identityName;
                visuals.add((name == null || name.isBlank() ? "Visual" : name) + " (#" + id + ")");
            }
            var value = new EntityGraphEntry(id, entry.parentSourceEntityId(), entry.gameObjectRoot(),
                    entry.gameObjectSourceAssetId(), copy, entry.customProperties());
            entries.add(value);
            copies.put(id, value);
        }
        graph = new EntityGraph(entries);
    }

    // Same missing-key initialization as SpatialRepresentationAuthoring, on detached data only.
    private ActorSpatialRectangles rectangles(GenericEntitySnapshotData data) {
        if (!data.hasTextureRegion) return null;
        var result = data.actorSpatialRectangles == null ? new ActorSpatialRectangles() : data.actorSpatialRectangles.copy();
        SpatialRepresentationAuthoring.initialize(result, data.hasAssetRef ? data.assetRefAssetId : 0,
                data.hasAnimation ? data.animationCurrentClip : null);
        return result;
    }

    private Map<Integer, SpatialLightingTransaction.Node> destinationState() {
        if (parent <= 0 || IdentityRegistry.boundTo(world) != ids) throw stale();
        var result = new HashMap<Integer, SpatialLightingTransaction.Node>();
        int stable = parent;
        while (stable > 0) {
            int entity = ids.findByStableId(stable);
            long binding = bindings.getOrDefault(stable, -1L);
            if (entity < 0 || !world.getEntityManager().isActive(entity) || ids.getStableId(entity) != stable
                    || !world.getMapper(GameObjectComponent.class).has(entity)
                    || binding > 0 && history.historyIds().entityOfHistoryId(binding) != entity) throw stale();
            GameObjectHierarchyCommandSupport.requireSupportedMember(world, entity);
            TiledEntityRole.requireObjectParent(world, entity);
            var node = SpatialLightingTransaction.read(world, entity);
            GameObjectTransformMath.requirePositiveUniformParentScale(node.pose().component());
            if (result.put(stable, node) != null) throw stale();
            stable = node.parent();
        }
        if (CurrentGameObjectRelations.layerIndex(world, ids.findByStableId(parent)) != layer) throw stale();
        if (layerStable != SpatialActorAdmission.insertionLayer(world, layer, type)) throw stale();
        if (spatial && type != EditorDocumentType.GAME_OBJECT) SpatialActorAdmission.requireLayer(world, layer);
        return result;
    }

    private static IllegalArgumentException stale() {
        return new IllegalArgumentException("The Game Object destination is unavailable or has changed.");
    }

    public Evidence evidence() {
        return new Evidence(parent, layerStable, Map.copyOf(bindings), Map.copyOf(before),
                Map.copyOf(representations), List.copyOf(initialized), List.copyOf(converted), root, inherits);
    }

    public int parentStableId() {
        return parent;
    }

    public int layer() {
        return layer;
    }

    public EntityGraph graph() {
        return graph;
    }

    public GenericEntityInitializer initializer(int source) {
        return copies.get(source).initializerFor(world);
    }

    public Intent intent(Supplier<EntityGraphInstantiationResult> create) {
        return new Intent(List.copyOf(visuals), legacy, () -> {
            if (revision != history.getMutationRevision() || legacy != history.requiresLegacyCreation(lights)
                    || !before.equals(destinationState())) throw stale();
            requireAnimationDefinitions();
            return create.get();
        });
    }

    private void requireAnimationDefinitions() {
        for (var data : animated) {
            var approved = SpatialLightingTransaction.Representation.snapshot(data.actorSpatialRectangles);
            if (!approved.equals(SpatialLightingTransaction.Representation.snapshot(rectangles(data)))) {
                throw new IllegalArgumentException("The animation clips have changed.");
            }
        }
    }

    public void execute(CompositeCommand creation, List<Command> children) {
        for (int key : before.keySet()) {
            bindings.put(key, history.historyIds().ensureForEntity(ids.findByStableId(key)));
        }
        Command delegate = legacy ? history.withLegacySwitch(creation) : creation;
        long previous = history.getMutationRevision();
        history.execute(new Guarded(delegate, children));
        if (previous == history.getMutationRevision()) throw stale();
    }

    private record Created(int stable, SpatialLightingTransaction.Node state) {
    }

    private final class Guarded implements Command, OutcomeAwareCommand {
        private final Command delegate;
        private final List<CreateEntityCommand> creations;
        private Map<Integer, SpatialLightingTransaction.Node> after;
        private List<Created> accepted;

        Guarded(Command delegate, List<Command> children) {
            this.delegate = delegate;
            creations = children.stream().filter(CreateEntityCommand.class::isInstance)
                    .map(CreateEntityCommand.class::cast).toList();
        }

        public String label() {
            return delegate.label();
        }

        public int additionalActiveLights() {
            return delegate.additionalActiveLights();
        }

        public boolean selectsLegacyBeforeLights() {
            return legacy;
        }

        public CommandOutcome executeOutcome() {
            return redoOutcome();
        }

        public CommandOutcome redoOutcome() {
            return apply(false);
        }

        public CommandOutcome undoOutcome() {
            return apply(true);
        }

        private List<Created> createdState() {
            List<Created> result = new ArrayList<>();
            for (var creation : creations) {
                int entity = creation.liveBinding();
                if (entity < 0) throw stale();
                boolean indexed = world.getMapper(games.pixscape.runtime.component.EntityIndexComponent.class).has(entity);
                result.add(new Created(ids.getStableId(entity),
                        indexed ? SpatialLightingTransaction.read(world, entity) : null));
            }
            return result;
        }

        private CommandOutcome apply(boolean undo) {
            try {
                if (!(undo ? after : before).equals(destinationState())) return CommandOutcome.REJECTED;
                if (undo) {
                    if (!accepted.equals(createdState())) return CommandOutcome.REJECTED;
                } else {
                    requireAnimationDefinitions();
                    for (var creation : creations) {
                        if (creation.liveBinding() >= 0) return CommandOutcome.REJECTED;
                    }
                    if (accepted != null) {
                        for (var node : accepted) {
                            if (node.stable > 0 && ids.findByStableId(node.stable) >= 0) return CommandOutcome.REJECTED;
                        }
                    }
                }
            } catch (IllegalArgumentException | IllegalStateException invalid) {
                return CommandOutcome.REJECTED;
            }
            return EventFlow.i().publishApplied(() -> {
                if (undo) delegate.undo();
                else {
                    delegate.redo();
                    try {
                        var result = createdState();
                        if (accepted != null && !accepted.equals(result)) throw stale();
                        after = destinationState();
                        accepted = result;
                    } catch (RuntimeException | Error failure) {
                        delegate.undo();
                        throw failure;
                    }
                }
                return CommandOutcome.APPLIED;
            }, CommandOutcome.APPLIED);
        }

        public void redo() {
            if (redoOutcome() != CommandOutcome.APPLIED) throw stale();
        }

        public void undo() {
            if (undoOutcome() != CommandOutcome.APPLIED) throw stale();
        }
    }
}
