package games.pixscape.studio.history.commands;

import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.hierarchy.GameObjectHierarchyMutation;
import games.pixscape.runtime.render.GeometryDirty;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.event.EventFlow;

/**
 * Applies a fully validated Items move in place; no intermediate detach or entity recreation.
 */
public final class MoveItemsCommand implements Command, OutcomeAwareCommand {
    private final ItemMovePreparation.Prepared move;
    private boolean executed;
    private final SpatialRepresentationInitialization representations;

    MoveItemsCommand(ItemMovePreparation.Prepared move) {
        this.move = move;
        representations = new SpatialRepresentationInitialization(move.world, move.owner.context().historyManager().historyIds());
        var identities = move.owner.context().identityRegistry();
        int parent = identities.findByStableId(move.destination.parentStableId());
        if (SpatialRepresentationInitialization.hasFootprintOwner(move.world, parent)) {
            var roots = new com.badlogic.gdx.utils.IntArray();
            for (int stableId : move.sources) {
                roots.add(identities.findByStableId(stableId));
            }
            representations.prepareSubtrees(roots);
        }
    }

    @Override
    public String label() {
        return "Move Items";
    }

    @Override
    public CommandOutcome executeOutcome() {
        if (!move.validateExecution()) {
            return CommandOutcome.REJECTED;
        }
        CommandOutcome outcome = applyValidated(false);
        executed = outcome == CommandOutcome.APPLIED;
        return outcome;
    }

    @Override
    public CommandOutcome redoOutcome() {
        return executed ? apply(false) : executeOutcome();
    }

    @Override
    public CommandOutcome undoOutcome() {
        return executed ? apply(true) : CommandOutcome.REJECTED;
    }

    @Override
    public void redo() {
        if (redoOutcome() == CommandOutcome.REJECTED)
            throw new IllegalStateException("Items move is stale or incompatible.");
    }

    @Override
    public void undo() {
        if (undoOutcome() == CommandOutcome.REJECTED)
            throw new IllegalStateException("Items move undo is stale or incompatible.");
    }

    private CommandOutcome apply(boolean undo) {
        if (!move.validate(undo)) return CommandOutcome.REJECTED;
        return applyValidated(undo);
    }

    private CommandOutcome applyValidated(boolean undo) {
        if (move.isNoop()) return CommandOutcome.NO_CHANGE;
        var world = move.world;
        var ids = move.owner.context().identityRegistry();
        var dirty = world.getSystem(DirtyTrackerSystem.class);
        try {
            representations.apply(undo);
            writeChanges(undo);
            for (var change : move.changes) {
                int entity = ids.findByStableId(change.before().stableId());
                if (dirty != null) {
                    dirty.geometry(entity, GeometryDirty.ALL);
                    dirty.layer(entity);
                    dirty.order(entity);
                }
                if (change.before().storedLayer() != change.after().storedLayer()) {
                    var tiles = world.getMapper(TiledLayerComponent.class).getSafe(entity, null);
                    if (tiles != null && tiles.data != null) {
                        tiles.data.markAllChunksContentDirty();
                    }
                }
                GameObjectHierarchyCommandSupport.notifyTransformChanged(entity,
                        change.before().pose().component(), change.after().pose().component(), EventFlow.tag(this));
            }
            // Readers see the complete result. Source and destination layers both need a tree rebuild.
            for (int layer : move.affectedLayerIndices())
                EventFlow.i().publish(new EventFlow.EntityZOrderChanged(layer, EventFlow.tag(this)));
        } catch (RuntimeException | Error failure) {
            writeChanges(!undo);
            representations.apply(!undo);
            throw failure;
        }
        return CommandOutcome.APPLIED;
    }

    /** Only batch root transfers have this narrower recovery path. No reparenting or pose writes. */
    public boolean restoreTransfer(boolean applied) {
        if (move.validate(applied)) {
            return true;
        }
        if (!move.validate(!applied)) {
            return false;
        }
        for (var change : move.changes) {
            var from = change.before();
            var to = change.after();
            if (from.parentStableId() != 0 || to.parentStableId() != 0
                    || !from.pose().equals(to.pose()) || from.composition() != to.composition()) {
                return false;
            }
        }
        var registry = move.owner.context().identityRegistry();
        var indexes = move.world.getMapper(EntityIndexComponent.class);
        var dirty = move.world.getSystem(DirtyTrackerSystem.class);
        for (var change : move.changes) {
            var target = applied ? change.after() : change.before();
            int id = registry.findByStableId(target.stableId());
            var index = indexes.get(id);
            index.layerIndex = target.storedLayer();
            index.zIndex = target.z();
            if (dirty != null) {
                dirty.layer(id);
                dirty.order(id);
            }
        }
        return move.validate(applied);
    }

    private void writeChanges(boolean undo) {
        var world = move.world;
        var ids = move.owner.context().identityRegistry();
        var indexes = world.getMapper(EntityIndexComponent.class);
        // All targets and complete before/after states were checked above. No callbacks during writes.
        for (var change : move.changes) {
            var target = undo ? change.before() : change.after();
            int entity = ids.findByStableId(target.stableId());
            if (target.composition()) {
                world.getMapper(GameObjectComponent.class).create(entity);
            } else {
                world.getMapper(GameObjectComponent.class).remove(entity);
            }
            GameObjectHierarchyMutation.applyPreparedLocalPose(
                    world, entity, target.parentStableId(), target.pose().component());
            var index = indexes.get(entity);
            index.layerIndex = target.storedLayer();
            index.zIndex = target.z();
        }
    }
}
