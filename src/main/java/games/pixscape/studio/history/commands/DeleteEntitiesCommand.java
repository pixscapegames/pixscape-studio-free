package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntSet;
import com.badlogic.gdx.utils.LongArray;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.system.Box2dSyncSystem;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.initializer.GenericEntityInitializer;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * Delete entities with stable undo/redo.
 * <p>
 * - During construction: for each entityId, capture a GenericEntityInitializer + its historyId.
 * - redo() : deletes entities (resolved through HistoryIdRegistry).
 * - undo() : recreates entities with the same historyId and captured initializer.
 * <p>
 * NOTE IMPORTANT:
 * - No fallback scan: resolution goes through the in-memory registry.
 */
public final class DeleteEntitiesCommand implements Command {
    private final World world;
    private final HistoryIdRegistry historyIds;

    /**
     * historyId of each deleted entity, in the same order as inits.
     */
    private final LongArray historyIdsToDelete = new LongArray();

    /**
     * Initializers capturing full state of deleted entities.
     */
    private final List<GenericEntityInitializer> inits = new ArrayList<>();
    private final List<JointHistorySnapshot> jointSnapshots = new ArrayList<>();
    private final IntConsumer onRestoredEntity;

    public DeleteEntitiesCommand(World world, HistoryIdRegistry historyIds, IntArray entityIdsToDelete) {
        this(world, historyIds, entityIdsToDelete, null);
    }

    public DeleteEntitiesCommand(World world, HistoryIdRegistry historyIds, IntArray entityIdsToDelete, IntConsumer onRestoredEntity) {

        this.world = world;
        this.historyIds = historyIds;
        this.onRestoredEntity = onRestoredEntity;

        var em = world.getEntityManager();
        for (int i = 0; i < entityIdsToDelete.size; i++) {
            int entityId = entityIdsToDelete.get(i);
            if (world.getMapper(GameObjectComponent.class).has(entityId)
                    || world.getMapper(GameObjectMemberComponent.class).has(entityId)) {
                throw new IllegalArgumentException(
                        "Game Object hierarchy requires a hierarchy-aware delete command.");
            }
        }

        IntArray expanded = expandWithDependentJoints(world, entityIdsToDelete);
        var mJoint = world.getMapper(PhysicsJointComponent.class);

        for (int i = 0; i < expanded.size; i++) {
            int e = expanded.get(i);
            if (!em.isActive(e)) continue;

            long id = historyIds.ensureForEntity(e);

            GenericEntityInitializer init = new GenericEntityInitializer(world);
            init.syncFrom(e); // snapshot complet (Transform, Dimensions, TR, Meta, etc.)

            inits.add(init);
            historyIdsToDelete.add(id);

            if (mJoint.has(e)) {
                jointSnapshots.add(JointHistorySnapshot.capture(world, historyIds, e));
            } else {
                jointSnapshots.add(null);
            }
        }
    }

    @Override
    public String label() {
        return "Delete Entities";
    }

    @Override
    public void redo() {
        var em = world.getEntityManager();
        Box2dSyncSystem physics = world.getSystem(Box2dSyncSystem.class);
        for (int i = 0; i < historyIdsToDelete.size; i++) {
            long historyId = historyIdsToDelete.get(i);
            int e = historyIds.entityOfHistoryId(historyId);
            if (e != -1 && em.isActive(e)) {
                if (physics != null) physics.jointDependencies().remove(e);
                IdentityRegistry.unindexEntityImmediately(world, e);
                world.delete(e);
            }
            historyIds.unbindHistoryId(historyId);
        }
    }

    @Override
    public void undo() {
        restore(false);
    }

    /** Removal lists gears first. Recreate their sources first, including on partial deletion rollback. */
    void restoreBodyJoints() {
        restore(true);
    }

    private void restore(boolean bodyJoints) {
        IntArray recreated = new IntArray(false, inits.size());
        recreated.setSize(inits.size());
        IdentityRegistry identities = IdentityRegistry.boundTo(world);

        for (int slot = 0; slot < inits.size(); slot++) {
            int i = bodyJoints ? inits.size() - 1 - slot : slot;
            GenericEntityInitializer init = inits.get(i);
            long historyId = historyIdsToDelete.get(i);

            if (bodyJoints && historyIds.entityOfHistoryId(historyId) >= 0) {
                recreated.set(i, -1);
                continue;
            }
            int e = world.create();

            try {
                init.init(e);
                if (identities != null) {
                    identities.indexEntityImmediately(e);
                }
                historyIds.bind(e, historyId);
            } catch (RuntimeException failure) {
                // No inverse can find a partially restored joint before its binding exists.
                historyIds.unbindEntity(e);
                IdentityRegistry.unindexEntityImmediately(world, e);
                world.delete(e);
                throw failure;
            }

            if (onRestoredEntity != null) {
                onRestoredEntity.accept(e);
            }
            recreated.set(i, e);
        }

        for (int slot = 0; slot < jointSnapshots.size(); slot++) {
            int i = bodyJoints ? jointSnapshots.size() - 1 - slot : slot;
            JointHistorySnapshot snap = jointSnapshots.get(i);
            if (snap == null || recreated.get(i) < 0) {
                continue;
            }

            int jointEid = recreated.get(i);
            snap.restore(world, historyIds, jointEid);
        }
        // Publish only after every body and gear source has its current references.
        Box2dSyncSystem physics = world.getSystem(Box2dSyncSystem.class);
        if (physics != null) {
            for (int i = 0; i < jointSnapshots.size(); i++) {
                if (jointSnapshots.get(i) != null && recreated.get(i) >= 0) {
                    physics.publishJointRelations(recreated.get(i));
                }
            }
        }
    }

    static IntArray expandWithDependentJoints(World world, IntArray requested) {
        IntSet selected = new IntSet();
        IntArray out = new IntArray(false, requested.size + 8);

        var em = world.getEntityManager();
        for (int i = 0; i < requested.size; i++) {
            int e = requested.get(i);
            if (e < 0 || !em.isActive(e)) continue;
            if (!selected.add(e)) continue;
            out.add(e);
        }

        IntArray affectedJoints =
                PhysicsService.collectJointsAffectedByEntityRemoval(
                        world, out, new IntArray(false, 8));
        for (int i = 0; i < affectedJoints.size; i++) {
            int jointEid = affectedJoints.get(i);
            if (selected.add(jointEid)) {
                out.add(jointEid);
            }
        }

        return out;
    }

}
