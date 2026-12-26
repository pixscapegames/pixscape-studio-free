package games.pixscape.studio.history.commands;

import com.artemis.World;
import games.pixscape.runtime.spatial.SpatialBlockData;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.spatial.SpatialBlockSelectionService;

/**
 * Atomic full-layer authored-wall snapshot command for creation and structure merges.
 */
public final class AddSpatialBlockCommand implements Command, HistoryManager.SupportsNoop, OutcomeAwareCommand {
    private final World world;
    private final HistoryIdRegistry historyIds;
    private final SpatialBlockSelectionService selection;
    private final long layerHistoryId;
    private final SpatialVolumeChange change;
    private final Float scale;
    private boolean identityAllocated;

    public AddSpatialBlockCommand(World world, HistoryIdRegistry historyIds,
                                   SpatialBlockSelectionService selection, int layerEntityId,
                                   SpatialBlockData replacement) {
        this(world, historyIds, selection, layerEntityId,
                SpatialVolumeChange.add(world, layerEntityId, replacement), null);
    }

    public AddSpatialBlockCommand(World world, HistoryIdRegistry historyIds,
                                   SpatialBlockSelectionService selection, int layerEntityId,
                                   SpatialVolumeChange change, Float scale) {
        this.world = world;
        this.historyIds = historyIds;
        this.selection = selection;
        this.change = change;
        this.scale = scale;
        layerHistoryId = historyIds != null && change.changed() ? historyIds.ensureForEntity(layerEntityId) : -1L;
    }

    @Override
    public String label() {
        return "Add volume";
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
    public void undo() {
        undoOutcome();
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
    public CommandOutcome undoOutcome() {
        return apply(false);
    }

    private CommandOutcome apply(boolean forward) {
        if (world == null || historyIds == null || layerHistoryId <= 0) {
            return change.changed() ? CommandOutcome.REJECTED : change.outcome();
        }
        int layer = historyIds.entityOfHistoryId(layerHistoryId);
        if (layer < 0 || !world.getEntityManager().isActive(layer)) {
            return CommandOutcome.REJECTED;
        }
        boolean reserve = forward && !identityAllocated;
        if (reserve) {
            var current = SpatialBlockCommandSupport.get(world, layer);
            int next = current == null ? 1 : current.peekNextSpatialBlockId();
            if (next != change.target()) {
                throw new IllegalStateException("Volume allocation changed after command preparation: expected "
                        + change.target() + ", current " + next + ".");
            }
        }
        var outcome = change.apply(world, layer, forward, scale, this, selection == null ? null : () -> {
            if (forward) {
                selection.selectBlock(layer, change.target());
            } else {
                selection.enterMap(layer);
            }
        }, reserve ? component -> {
            if (component.allocateNextSpatialBlockId() != change.target()) {
                throw new IllegalStateException("Volume allocation changed during publication.");
            }
        } : null);
        if (outcome == CommandOutcome.APPLIED) {
            identityAllocated = true;
        }
        return outcome;
    }

    public int getBlockId() {
        return change.target();
    }
}
