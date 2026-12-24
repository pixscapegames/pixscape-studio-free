package games.pixscape.studio.history.commands;

import com.artemis.World;
import games.pixscape.runtime.component.VisibilityComponent;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;

/** Authored object visibility only. Lights have separate Forward admission rules. */
public final class ChangeEntityVisibilityCommand implements Command, OutcomeAwareCommand {
    private final World world;
    private final HistoryIdRegistry ids;
    private final long historyId;
    private final boolean before;
    private final boolean after;

    public ChangeEntityVisibilityCommand(World world, HistoryIdRegistry ids, int entity, boolean before, boolean after) {
        this.world = world;
        this.ids = ids;
        this.historyId = ids.ensureForEntity(entity);
        this.before = before;
        this.after = after;
    }

    @Override
    public String label() {
        return "Edit Entity Visibility";
    }

    @Override
    public CommandOutcome executeOutcome() {
        return apply(after);
    }

    @Override
    public CommandOutcome redoOutcome() {
        return apply(after);
    }

    @Override
    public CommandOutcome undoOutcome() {
        return apply(before);
    }

    @Override
    public void redo() {
        redoOutcome();
    }

    @Override
    public void undo() {
        undoOutcome();
    }

    private CommandOutcome apply(boolean value) {
        int entity = ids.entityOfHistoryId(historyId);
        if (entity < 0 || !world.getEntityManager().isActive(entity)
                || ids.historyIdOfEntity(entity) != historyId
                || world.getMapper(LayerComponent.class).has(entity)
                || world.getMapper(PointLightComponent.class).has(entity)
                || world.getMapper(ConeLightComponent.class).has(entity)) {
            return CommandOutcome.REJECTED;
        }
        var visibility = world.getMapper(VisibilityComponent.class).getSafe(entity, null);
        if (visibility == null) {
            return CommandOutcome.REJECTED;
        }
        if (visibility.visible == value) {
            return CommandOutcome.NO_CHANGE;
        }
        // Composition evaluates visibility every frame, independently of geometry and materials.
        visibility.visible = value;
        EventFlow.i().publish(new EventFlow.EntityVisibilityChanged(entity, value, EventFlow.tag(this)));
        return CommandOutcome.APPLIED;
    }
}
