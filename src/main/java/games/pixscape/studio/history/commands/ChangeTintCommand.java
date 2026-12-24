package games.pixscape.studio.history.commands;

import com.artemis.World;
import games.pixscape.runtime.component.TintComponent;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;

public final class ChangeTintCommand implements Command {
    private final World world;
    private final HistoryIdRegistry ids;
    private final long target;
    private final int before;
    private final int after;

    public ChangeTintCommand(World world, HistoryIdRegistry ids, int entity, int after) {
        this.world = world;
        this.ids = ids;
        target = ids.ensureForEntity(entity);
        before = world.getMapper(TintComponent.class).get(entity).rgba;
        this.after = after;
    }

    @Override
    public String label() {
        return "Change material tint";
    }

    @Override
    public void redo() {
        apply(after);
    }

    @Override
    public void undo() {
        apply(before);
    }

    private void apply(int value) {
        int entity = ids.entityOfHistoryId(target);
        if (entity < 0 || !world.getEntityManager().isActive(entity) || ids.historyIdOfEntity(entity) != target) {
            return;
        }
        var tint = world.getMapper(TintComponent.class).getSafe(entity, null);
        if (tint == null) {
            return;
        }
        tint.rgba = value;
        var dirty = world.getSystem(DirtyTrackerSystem.class);
        if (dirty != null) {
            dirty.color(entity);
        }
        EventFlow.i().publish(new EventFlow.MaterialChanged(world, entity));
    }
}
