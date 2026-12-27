package games.pixscape.studio.history.commands;

import games.pixscape.runtime.tiled.TiledEntityRole;

import games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations;
import com.artemis.World;
import games.pixscape.studio.history.commands.ItemMovePreparation.Pose;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.hierarchy.GameObjectTransformMath;
import games.pixscape.runtime.render.GeometryDirty;
import games.pixscape.runtime.render.SortKey64;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.initializer.GenericEntityInitializer;
import games.pixscape.studio.history.initializer.Initializer;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

import java.util.function.Consumer;

/**
 * Creates one supported entity directly as a Game Object child in one history operation.
 */
public final class CreateGameObjectChildCommand implements Command {
    private final World world;
    private final HistoryIdRegistry historyIds;
    private final IdentityRegistry identities;
    private final long parentHistoryId;
    private final int parentStableId;
    private final String childLabel;
    private final TransformComponent parentBefore;
    private final TransformComponent parentAfter;
    private final boolean promoteParent;
    private final ChildInitializer childInitializer;
    private final CreateEntityCommand createCommand;

    public CreateGameObjectChildCommand(
            World world,
            HistoryIdRegistry historyIds,
            IdentityRegistry identities,
            int parentEntityId,
            Initializer initializer,
            Consumer<Integer> onCreated) {
        if (world == null || historyIds == null || identities == null || initializer == null) {
            throw new IllegalArgumentException(
                    "World, identity registries and child initializer are required.");
        }
        requireParent(world, parentEntityId);
        if (initializer instanceof GenericEntityInitializer candidate) {
            SpatialActorAdmission.requireChildLighting(world, parentEntityId, candidate);
        }
        if (initializer instanceof games.pixscape.studio.history.initializer.TiledMapInitializer
                || initializer instanceof GenericEntityInitializer generic
                && generic.isTiledStructure()) {
            throw new IllegalArgumentException("Tiled structures require dedicated creation and restoration operations.");
        }
        this.world = world;
        this.historyIds = historyIds;
        this.identities = identities;
        var destination = prepare(world, identities, parentEntityId);
        this.parentHistoryId = historyIds.ensureForEntity(parentEntityId);
        this.parentStableId = identities.getStableId(parentEntityId);
        this.parentBefore = destination.before.component();
        this.promoteParent = destination.promote;
        this.parentAfter = destination.after.component();
        String label = initializer.label();
        this.childLabel = label != null && !label.isBlank() ? label : "Entity";
        this.childInitializer = new ChildInitializer(initializer, parentStableId, destination.layer, destination.z);
        this.createCommand = new CreateEntityCommand(
                world, historyIds, childInitializer, onCreated);
    }

    @Override
    public String label() {
        return "Create " + childLabel + " in Game Object";
    }

    @Override
    public int additionalActiveLights() {
        return createCommand.additionalActiveLights();
    }

    @Override
    public void redo() {
        int parent = resolveParent();
        var destination = prepare(world, identities, parent);
        if (destination.promote != promoteParent || destination.layer != childInitializer.effectiveLayer
                || destination.z != childInitializer.localZ
                || promoteParent && !destination.before.closeTo(Pose.read(parentBefore))) {
            throw new IllegalStateException("Game Object destination changed.");
        }
        if (childInitializer.delegate instanceof GenericEntityInitializer candidate) {
            SpatialActorAdmission.requireChildLighting(world, parent, candidate);
        }
        childInitializer.setCurrentParent(parent);
        EventFlow.i().publishApplied(() -> {
            try {
                promote(parent, true);
                createCommand.redo();
                return CommandOutcome.APPLIED;
            } catch (RuntimeException | Error failure) {
                promote(parent, false);
                throw failure;
            }
        }, CommandOutcome.APPLIED);
    }

    private int resolveParent() {
        int parent = historyIds.entityOfHistoryId(parentHistoryId);
        requireParent(world, parent);
        if (identities.findByStableId(parentStableId) != parent || identities.getStableId(parent) != parentStableId) {
            throw new IllegalStateException("Game Object parent stable identity changed.");
        }
        return parent;
    }

    private void promote(int parent, boolean enable) {
        if (promoteParent) {
            var groups = world.getMapper(GameObjectComponent.class);
            if (enable) {
                groups.create(parent);
            } else {
                groups.remove(parent);
            }
            applyTransform(parent, enable ? parentAfter : parentBefore);
        }
    }

    @Override
    public void undo() {
        int parent = resolveParent();
        int child = createCommand.liveBinding();
        if (childInitializer.delegate instanceof games.pixscape.studio.history.initializer.GameObjectRootInitializer) {
            GameObjectHierarchyCommandSupport.requireUnreferenced(world, identities, childInitializer.key);
        }
        var children = CurrentGameObjectRelations.collectCurrentChildrenByParentStableId(world, identities);
        var siblings = children.get(parentStableId);
        if (child < 0 || identities.getStableId(child) != childInitializer.key
                || identities.findByStableId(childInitializer.key) != child
                || !world.getMapper(GameObjectComponent.class).has(parent)
                || siblings == null || !siblings.contains(child) || promoteParent && siblings.size != 1
                || children.containsKey(childInitializer.key)) {
            throw new IllegalStateException("Game Object child or parent changed.");
        }
        EventFlow.i().publishApplied(() -> {
            try {
                promote(parent, false);
                createCommand.undo();
                return CommandOutcome.APPLIED;
            } catch (RuntimeException | Error failure) {
                promote(parent, true);
                throw failure;
            }
        }, CommandOutcome.APPLIED);
    }

    public int getCreatedEntityId() {
        return createCommand.getCreatedEntityId();
    }

    /** Read-only UI preflight; the command repeats validation before mutation. */
    public static String parentRejection(World world, int parentEntityId) {
        try {
            requireParent(world, parentEntityId);
            return null;
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            return rejected.getMessage();
        }
    }

    private static void requireParent(World world, int parentEntityId) {
        GameObjectHierarchyCommandSupport.requireActive(world, parentEntityId, "parent");
        TiledEntityRole.requireObjectParent(world, parentEntityId);
        GameObjectHierarchyCommandSupport.requireCore(world, parentEntityId, "parent");
        GameObjectTransformMath.requirePositiveUniformParentScale(
                world.getMapper(TransformComponent.class).get(parentEntityId));
        GameObjectHierarchyCommandSupport.requireSupportedMember(world, parentEntityId);
        if (world.getMapper(games.pixscape.runtime.component.physics.PhysicsBodyComponent.class).has(parentEntityId)) {
            GameObjectTransformMath.requireUnitParentScale(world.getMapper(TransformComponent.class).get(parentEntityId), "Physics");
        }

    }

    record Destination(int layer, int z, boolean promote, Pose before, Pose after) {}

    static Destination prepare(World world, IdentityRegistry identities, int parent) {
        requireParent(world, parent);
        int root = GameObjectHierarchyCommandSupport.topLevelRoot(world, identities, parent);
        int layer = world.getMapper(EntityIndexComponent.class).get(root).layerIndex;
        int z = nextLocalZ(world, identities, identities.getStableId(parent));
        var before = Pose.read(world.getMapper(TransformComponent.class).get(parent));
        boolean promote = !world.getMapper(GameObjectComponent.class).has(parent);
        var after = promote ? Pose.read(GameObjectHierarchyCommandSupport.promotedParentLocal(
                world, identities, parent)) : before;
        return new Destination(layer, z, promote, before, after);
    }

    private static int nextLocalZ(World world, IdentityRegistry identities, int parentStableId) {
        var members = CurrentGameObjectRelations.collectCurrentChildrenByParentStableId(world, identities)
                .get(parentStableId);
        if (members == null) {
            return 0;
        }
        int max = SortKey64.MIN_Z;
        boolean found = false;
        for (int i = 0; i < members.size; i++) {
            int entityId = members.get(i);
            max = Math.max(max, world.getMapper(EntityIndexComponent.class).get(entityId).zIndex);
            found = true;
        }
        if (found && max >= SortKey64.MAX_Z) {
            throw new IllegalArgumentException("Game Object local z range is exhausted.");
        }
        return found ? max + 1 : 0;
    }

    private void applyTransform(int entityId, TransformComponent snapshot) {
        GameObjectHierarchyCommandSupport.apply(
                world.getMapper(TransformComponent.class).get(entityId), snapshot);
        DirtyTrackerSystem dirty = world.getSystem(DirtyTrackerSystem.class);
        if (dirty != null) {
            dirty.geometry(entityId, GeometryDirty.ALL);
        }
    }

    private final class ChildInitializer implements Initializer {
        private final Initializer delegate;
        private int parentStableId;
        private int effectiveLayer;
        private int localZ;
        private int currentParent = -1;
        private int key;
        private boolean captured;

        private ChildInitializer(
                Initializer delegate,
                int parentStableId,
                int effectiveLayer,
                int localZ) {
            this.delegate = delegate;
            this.parentStableId = parentStableId;
            this.effectiveLayer = effectiveLayer;
            this.localZ = localZ;
        }

        private void setCurrentParent(int currentParent) {
            this.currentParent = currentParent;
        }

        @Override
        public void syncFrom(int sourceEid) {
            GameObjectMemberComponent member = world.getMapper(GameObjectMemberComponent.class)
                    .getSafe(sourceEid, null);
            if (member == null || member.parentStableId != parentStableId) {
                throw new IllegalStateException(
                        "Game Object child membership changed before creation undo.");
            }
            EntityIndexComponent index = world.getMapper(EntityIndexComponent.class)
                    .get(sourceEid);
            parentStableId = member.parentStableId;
            effectiveLayer = index.layerIndex;
            localZ = index.zIndex;
            delegate.syncFrom(sourceEid);
            captured = true;
        }

        @Override
        public int activeLightCount() {
            return delegate.activeLightCount();
        }

        @Override
        public void init(int targetEid) {
            delegate.init(targetEid);
            TiledEntityRole.requireGenericMember(world, targetEid);
            GameObjectHierarchyCommandSupport.requireCore(world, targetEid, "child");
            GameObjectHierarchyCommandSupport.requireSupportedMember(world, targetEid);
            if (world.getMapper(GameObjectComponent.class).has(targetEid)) {
                GameObjectTransformMath.requirePositiveUniformParentScale(
                        world.getMapper(TransformComponent.class).get(targetEid));
            }

            TransformComponent transform = world.getMapper(TransformComponent.class).get(targetEid);
            if (!captured) {
                transform.x = 0f;
                transform.y = 0f;
                transform.rotationRad = 0f;
                transform.refreshCaches();
            }
            if (world.getMapper(games.pixscape.runtime.component.physics.PhysicsBodyComponent.class).has(targetEid)) {
                GameObjectTransformMath.requireUnitParentScale(world.getMapper(TransformComponent.class).get(currentParent), "Physics");
                GameObjectHierarchyCommandSupport.requirePhysicsAncestry(world, identities, currentParent);
            }
            EntityIndexComponent index = world.getMapper(EntityIndexComponent.class).get(targetEid);
            index.layerIndex = effectiveLayer;
            index.zIndex = localZ;
            world.getMapper(GameObjectMemberComponent.class)
                    .create(targetEid).parentStableId = parentStableId;
            identities.indexEntityImmediately(targetEid);
            key = identities.getStableId(targetEid);
            if (!captured && SpatialRepresentationInitialization.hasFootprintOwner(world, currentParent)) {
                var representations = new SpatialRepresentationInitialization(world, historyIds);
                representations.prepareEntity(targetEid);
                representations.apply(false);
            }
        }

        @Override
        public String label() {
            return delegate.label();
        }
    }
}
