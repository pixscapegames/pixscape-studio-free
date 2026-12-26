package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.utils.Array;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.physics.PreparedPhysicsBodyCandidate;
import games.pixscape.runtime.spatial.SpatialBlockData;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.spatial.SpatialBlockSelectionService;

/**
 * Atomic full-layer authored-wall snapshot command for deletion and structure splits.
 */
public final class DeleteSpatialBlockCommand implements Command, HistoryManager.SupportsNoop, OutcomeAwareCommand {
    private final World world;
    private final HistoryIdRegistry historyIds;
    private final SpatialBlockSelectionService selection;
    private final long layerHistoryId;
    private final SpatialVolumeChange change;
    private final Float scale;
    private final Array<PhysicsShapeData> physicsBefore;
    private final Array<PhysicsShapeData> physicsAfter;
    private final boolean removesLinkedCollision;
    private DeleteEntitiesCommand jointDeletion;
    private boolean jointsDeleted;

    public DeleteSpatialBlockCommand(World world, HistoryIdRegistry historyIds,
                                     SpatialBlockSelectionService selection,
                                     int layerEntityId, int blockId) {
        this(world, historyIds, selection, layerEntityId, SpatialVolumeChange.delete(world, layerEntityId, blockId),
                null, true);
    }

    /** Approved volume edits can never opt into removing a body or its joints. */
    public DeleteSpatialBlockCommand(World world, HistoryIdRegistry historyIds, int layerEntityId,
                                     SpatialVolumeChange change, float scale) {
        this(world, historyIds, null, layerEntityId, change, scale, false);
    }

    private DeleteSpatialBlockCommand(World world, HistoryIdRegistry historyIds, SpatialBlockSelectionService selection,
                                      int layer, SpatialVolumeChange change, Float scale, boolean manual) {
        this.world = world;
        this.historyIds = historyIds;
        this.selection = selection;
        this.change = change;
        this.scale = scale;
        layerHistoryId = historyIds != null && change.changed() ? historyIds.ensureForEntity(layer) : -1L;
        var shapes = world == null ? null : world.getMapper(PhysicsShapesComponent.class).getSafe(layer, null);
        int linkedIndex = manual ? SpatialBlockCommandSupport.indexOfLinkedPhysicsShape(shapes, change.target()) : -1;
        removesLinkedCollision = linkedIndex >= 0;
        physicsBefore = removesLinkedCollision ? SpatialBlockCommandSupport.copyPhysicsShapes(shapes) : null;
        physicsAfter = removesLinkedCollision ? copyShapes(physicsBefore) : null;
        if (removesLinkedCollision) {
            physicsAfter.removeIndex(linkedIndex);
        }
    }

    @Override
    public String label() {
        return "Delete selected volume";
    }

    @Override
    public boolean isNoop() {
        return layerHistoryId <= 0 || !change.changed();
    }

    @Override
    public void redo() {
        redoOutcome();
    }

    @Override
    public CommandOutcome executeOutcome() {
        return apply(true);
    }

    @Override
    public CommandOutcome redoOutcome() {
        return apply(true);
    }

    @Override
    public void undo() {
        undoOutcome();
    }

    @Override
    public CommandOutcome undoOutcome() {
        return apply(false);
    }

    private CommandOutcome apply(boolean forward) {
        if (!change.changed()) {
            return change.outcome();
        }
        if (historyIds == null || layerHistoryId <= 0 || world == null) {
            return CommandOutcome.REJECTED;
        }
        int layer = historyIds.entityOfHistoryId(layerHistoryId);
        if (layer < 0 || !world.getEntityManager().isActive(layer)) {
            return CommandOutcome.REJECTED;
        }
        if (!removesLinkedCollision) {
            var shapes = world.getMapper(PhysicsShapesComponent.class).getSafe(layer, null);
            if (SpatialBlockCommandSupport.indexOfLinkedPhysicsShape(shapes, change.target()) >= 0) {
                return CommandOutcome.REJECTED;
            }
            return change.apply(world, layer, forward, scale, this, () -> select(layer, forward), null);
        }
        if (!change.matches(world, layer, !forward) || !matchesPhysics(layer, forward ? physicsBefore : physicsAfter)) {
            return CommandOutcome.REJECTED;
        }
        var snapshot = change.snapshot(forward);
        var outcome = applySnapshot(layer, snapshot.blocks, snapshot.links, forward ? physicsAfter : physicsBefore);
        if (outcome == CommandOutcome.APPLIED) {
            select(layer, forward);
            SpatialBlockCommandSupport.markChanged(world, layer, this);
        }
        return outcome;
    }

    private void select(int layer, boolean forward) {
        if (selection == null) {
            return;
        }
        if (!forward) {
            selection.selectBlock(layer, change.target());
        } else if (selection.getSelectedBlockId() == change.target()) {
            selection.enterMap(layer);
        }
    }

    private boolean matchesPhysics(int layer, Array<PhysicsShapeData> expected) {
        var shapes = world.getMapper(PhysicsShapesComponent.class).getSafe(layer, null);
        if (shapes == null || shapes.shapes == null) {
            return expected.isEmpty();
        }
        if (shapes.shapes.size != expected.size) {
            return false;
        }
        for (int i = 0; i < expected.size; i++) {
            if (!expected.get(i).contentEquals(shapes.shapes.get(i))) {
                return false;
            }
        }
        return true;
    }

    private CommandOutcome applySnapshot(
            int layerEntityId,
            Array<SpatialBlockData> blockSnapshot,
            Array<games.pixscape.runtime.spatial.SpatialBlockLink> links,
            Array<PhysicsShapeData> shapeSnapshot) {
        if (SpatialBlockCommandSupport.validateBlocks(
                world, layerEntityId, blockSnapshot, links) != CommandOutcome.APPLIED) {
            return CommandOutcome.REJECTED;
        }
        Array<SpatialBlockData> replacement = copyBlocks(blockSnapshot);
        Array<PhysicsShapeData> candidateShapes = copyShapes(shapeSnapshot);
        PreparedPhysicsBodyCandidate prepared;
        try {
            prepared = SpatialBlockCommandSupport.preparePhysicsCandidateAgainstBlocks(
                    world, layerEntityId, replacement, candidateShapes);
        } catch (RuntimeException failure) {
            if (Gdx.app != null) {
                Gdx.app.error("DeleteSpatialBlockCommand",
                        "Rejected atomic block and physics mutation for layer "
                                + layerEntityId + ".", failure);
            }
            return CommandOutcome.REJECTED;
        }

        if (candidateShapes.size == 0) {
            if (jointDeletion == null) {
                jointDeletion = SpatialBlockCommandSupport.captureJointsForBodyRemoval(
                        world, historyIds, layerEntityId);
            }
            jointDeletion.redo();
            jointsDeleted = true;
        }
        SpatialBlocksComponent component =
                SpatialBlockCommandSupport.getOrCreate(world, layerEntityId);
        component.blocks = replacement;
        component.links = games.pixscape.runtime.spatial.SpatialBlockLinks.copy(links);
        component.revision++;
        SpatialBlockCommandSupport.publishStaticTiledPhysicsCandidate(
                world, layerEntityId, candidateShapes, prepared);
        if (candidateShapes.size > 0 && jointsDeleted) {
            jointDeletion.undo();
            jointsDeleted = false;
        }
        games.pixscape.studio.event.EventFlow.i().publish(
                new games.pixscape.studio.event.EventFlow.PhysicsBodyStructureChanged(
                        layerEntityId,
                        games.pixscape.studio.event.EventFlow.tag(this)));
        return CommandOutcome.APPLIED;
    }

    private static Array<SpatialBlockData> copyBlocks(Array<SpatialBlockData> source) {
        Array<SpatialBlockData> copy = new Array<>(SpatialBlockData[]::new);
        if (source != null) {
            for (int i = 0; i < source.size; i++) copy.add(source.get(i).copy());
        }
        return copy;
    }

    private static Array<PhysicsShapeData> copyShapes(Array<PhysicsShapeData> source) {
        Array<PhysicsShapeData> copy = new Array<>(
                true, source != null ? source.size : 0, PhysicsShapeData.class);
        if (source != null) {
            for (int i = 0; i < source.size; i++) {
                PhysicsShapeData shape = source.get(i);
                copy.add(shape != null ? shape.copy() : null);
            }
        }
        return copy;
    }
}
