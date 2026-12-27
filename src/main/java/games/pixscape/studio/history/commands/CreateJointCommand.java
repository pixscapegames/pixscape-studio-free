package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsDistanceJointComponent;
import games.pixscape.runtime.component.physics.PhysicsRevoluteJointComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.component.physics.PhysicsPrismaticJointComponent;
import games.pixscape.runtime.component.physics.PhysicsWheelJointComponent;
import games.pixscape.runtime.component.physics.PhysicsWeldJointComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.service.physics.ResolvedPhysicsPose;

/**
 * History command for creating a physics joint with stable identity through HistoryIdRegistry.
 */
public final class CreateJointCommand implements Command, OutcomeAwareCommand {
    private static final boolean DEBUG_WHEEL_CREATE = Boolean.getBoolean("pixscape.debug.wheelJointCreate");

    private final World world;
    private final PhysicsService physicsService;
    private final HistoryIdRegistry historyIds;
    private final int jointType;
    private final long aHistoryId;
    private final long bHistoryId;
    private final float worldX;
    private final float worldY;

    private long historyId = -1L;

    public CreateJointCommand(World world,
                              PhysicsService physicsService,
                              HistoryIdRegistry historyIds,
                              int jointType,
                              int aEntityId,
                              int bEntityId,
                              float worldX,
                              float worldY) {
        this.world = world;
        this.physicsService = physicsService;
        this.historyIds = historyIds;
        this.jointType = jointType;
        this.aHistoryId = historyIds.ensureForEntity(aEntityId);
        this.bHistoryId = historyIds.ensureForEntity(bEntityId);
        this.worldX = worldX;
        this.worldY = worldY;
    }

    @Override
    public String label() {
        return "Create Joint";
    }

    @Override
    public CommandOutcome executeOutcome() {
        return redoOutcome();
    }

    @Override
    public CommandOutcome redoOutcome() {
        if (resolveBody(aHistoryId) < 0 || resolveBody(bHistoryId) < 0
                || aHistoryId == bHistoryId || historyIds.entityOfHistoryId(historyId) >= 0) {
            return CommandOutcome.REJECTED;
        }
        int created = createJoint();
        if (created < 0) {
            return CommandOutcome.REJECTED;
        }
        try {
            if (historyId <= 0L) {
                historyId = historyIds.ensureForEntity(created);
            } else {
                historyIds.bind(created, historyId);
            }
            if (getCreatedJointEntityId() != created) {
                throw new IllegalStateException("Inconsistent joint binding");
            }
        } catch (RuntimeException failure) {
            historyIds.unbindEntity(created);
            physicsService.deleteJoint(created);
            throw failure;
        }
        return CommandOutcome.APPLIED;
    }

    @Override
    public void redo() {
        if (redoOutcome() != CommandOutcome.APPLIED) {
            throw new IllegalStateException("Cannot create joint");
        }
    }

    @Override
    public CommandOutcome undoOutcome() {
        int current = getCreatedJointEntityId();
        if (current < 0 || hasDependents(world, current)) {
            return CommandOutcome.REJECTED;
        }
        IdentityRegistry.unindexEntityImmediately(world, current);
        physicsService.deleteJoint(current);
        historyIds.unbindEntity(current);
        return CommandOutcome.APPLIED;
    }

    @Override
    public void undo() {
        if (undoOutcome() != CommandOutcome.APPLIED) {
            throw new IllegalStateException("Cannot safely undo joint creation");
        }
    }

    private int resolveBody(long key) {
        int id = historyIds.entityOfHistoryId(key);
        return id >= 0 && historyIds.historyIdOfEntity(id) == key && world.getEntityManager().isActive(id)
                && world.getMapper(PhysicsBodyComponent.class).has(id) ? id : -1;
    }

    public long historyId() {
        return historyId;
    }

    public int getCreatedJointEntityId() {
        int current = historyIds.entityOfHistoryId(historyId);
        if (current < 0 || historyIds.historyIdOfEntity(current) != historyId
                || !world.getEntityManager().isActive(current)) {
            return -1;
        }
        var joint = world.getMapper(PhysicsJointComponent.class).getSafe(current, null);
        return joint != null && joint.type == jointType
                && (jointType != PhysicsJointComponent.TYPE_DISTANCE
                    || world.getMapper(PhysicsDistanceJointComponent.class).has(current))
                && (jointType != PhysicsJointComponent.TYPE_REVOLUTE
                    || world.getMapper(PhysicsRevoluteJointComponent.class).has(current))
                && (jointType != PhysicsJointComponent.TYPE_PRISMATIC
                    || world.getMapper(PhysicsPrismaticJointComponent.class).has(current))
                && (jointType != PhysicsJointComponent.TYPE_WHEEL
                    || world.getMapper(PhysicsWheelJointComponent.class).has(current))
                && (jointType != PhysicsJointComponent.TYPE_WELD
                    || world.getMapper(PhysicsWeldJointComponent.class).has(current))
                && joint.aEid >= 0 && joint.bEid >= 0
                && joint.aEid == resolveBody(aHistoryId) && joint.bEid == resolveBody(bHistoryId) ? current : -1;
    }

    /** A creation inverse may remove only the created joint. Explicit deletion still owns its closure. */
    public static boolean hasDependents(World world, int id) {
        var closure = PhysicsService.collectJointsAffectedByEntityRemoval(world, IntArray.with(id), new IntArray());
        for (int i = 0; i < closure.size; i++) {
            if (closure.get(i) != id) {
                return true;
            }
        }
        return false;
    }

    private int createJoint() {
        int aEntityId = historyIds.entityOfHistoryId(aHistoryId);
        int bEntityId = historyIds.entityOfHistoryId(bHistoryId);
        int created = switch (jointType) {
            case PhysicsJointComponent.TYPE_DISTANCE -> physicsService.createDistanceJoint(aEntityId, bEntityId);
            case PhysicsJointComponent.TYPE_REVOLUTE ->
                    physicsService.createRevoluteJoint(aEntityId, bEntityId, worldX, worldY);
            case PhysicsJointComponent.TYPE_PRISMATIC ->
                    physicsService.createPrismaticJoint(aEntityId, bEntityId, worldX, worldY);
            case PhysicsJointComponent.TYPE_WHEEL ->
                    physicsService.createWheelJoint(aEntityId, bEntityId, worldX, worldY);
            case PhysicsJointComponent.TYPE_FRICTION ->
                    physicsService.createFrictionJoint(aEntityId, bEntityId, worldX, worldY);
            case PhysicsJointComponent.TYPE_MOTOR -> physicsService.createMotorJoint(aEntityId, bEntityId);
            case PhysicsJointComponent.TYPE_WELD ->
                    physicsService.createWeldJoint(aEntityId, bEntityId, worldX, worldY);
            case PhysicsJointComponent.TYPE_PULLEY -> createDefaultPulleyJoint(aEntityId, bEntityId);
            default -> -1;
        };
        if (DEBUG_WHEEL_CREATE && jointType == PhysicsJointComponent.TYPE_WHEEL) {
            debugWheelJointCreate(aEntityId, bEntityId, created);
        }
        return created;
    }

    private void debugWheelJointCreate(int requestedA, int requestedB, int createdJointEid) {
        if (!DEBUG_WHEEL_CREATE) return;
        PhysicsJointComponent joint = createdJointEid >= 0 ? world.getMapper(PhysicsJointComponent.class).getSafe(createdJointEid, null) : null;
        int resolvedA = joint == null ? -1 : joint.aEid;
        int resolvedB = joint == null ? -1 : joint.bEid;
        PhysicsBodyComponent bodyA = resolvedA >= 0 ? world.getMapper(PhysicsBodyComponent.class).getSafe(resolvedA, null) : null;
        PhysicsBodyComponent bodyB = resolvedB >= 0 ? world.getMapper(PhysicsBodyComponent.class).getSafe(resolvedB, null) : null;
        PhysicsShapesComponent fixturesA = resolvedA >= 0 ? world.getMapper(PhysicsShapesComponent.class).getSafe(resolvedA, null) : null;
        PhysicsShapesComponent fixturesB = resolvedB >= 0 ? world.getMapper(PhysicsShapesComponent.class).getSafe(resolvedB, null) : null;
        boolean activeA = resolvedA >= 0 && world.getEntityManager().isActive(resolvedA);
        boolean activeB = resolvedB >= 0 && world.getEntityManager().isActive(resolvedB);
        Gdx.app.log(
                "WheelJointCreate",
                "requestedPair=(" + requestedA + "," + requestedB + ")"
                        + " clickWorld=(" + worldX + "," + worldY + ")"
                        + " createdJointEid=" + createdJointEid
                        + " base=(" + resolvedA + "," + resolvedB + ")"
                        + " anchorsA=(" + (joint == null ? "null" : joint.anchorAx + "," + joint.anchorAy) + ")"
                        + " anchorsB=(" + (joint == null ? "null" : joint.anchorBx + "," + joint.anchorBy) + ")"
                        + " active=(" + activeA + "," + activeB + ")"
                        + " hasBody=(" + (bodyA != null) + "," + (bodyB != null) + ")"
                        + " hasShapes=(" + (fixturesA != null) + "," + (fixturesB != null) + ")"
        );
    }

    private int createDefaultPulleyJoint(int aEntityId, int bEntityId) {
        if (aEntityId < 0 || bEntityId < 0 || aEntityId == bEntityId) return -1;

        ResolvedPhysicsPose poses = new ResolvedPhysicsPose(world);
        ResolvedPhysicsPose.Pose poseA = new ResolvedPhysicsPose.Pose();
        ResolvedPhysicsPose.Pose poseB = new ResolvedPhysicsPose.Pose();
        if (!poses.resolve(aEntityId, poseA) || !poses.resolve(bEntityId, poseB)) return -1;

        float anchorAWuX = poseA.x;
        float anchorAWuY = poseA.y;
        float anchorBWuX = poseB.x;
        float anchorBWuY = poseB.y;

        float span = Math.abs(anchorBWuX - anchorAWuX);
        float supportOffsetY = Math.max(120f, span * 0.20f);
        float supportY = Math.max(worldY, Math.max(anchorAWuY, anchorBWuY) + supportOffsetY);

        return physicsService.createPulleyJoint(
                aEntityId, bEntityId,
                anchorAWuX, anchorAWuY,
                anchorBWuX, anchorBWuY,
                anchorAWuX, supportY,
                anchorBWuX, supportY,
                1f
        );
    }
}
