package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

import java.util.ArrayList;
import java.util.List;

/** A command-owned before image. Repair writes it directly, even after a partial first pass. */
final class SpatialRemoval {
    private record Entry(long history, SpatialFootprintComponent value) {}

    private static final class RepairFailure extends IllegalStateException implements RecoveryStatus {
        RepairFailure(Throwable original, Throwable repair) {
            super("Could not verify spatial rollback.", original);
            addSuppressed(repair);
        }

        @Override
        public boolean applied() {
            return false;
        }

        @Override
        public boolean recoveryFailed() {
            return true;
        }
    }

    private final World world;
    private final HistoryIdRegistry ids;
    private final List<Entry> entries = new ArrayList<>();

    private final List<Long> fresh = new ArrayList<>();

    SpatialRemoval(World world, HistoryIdRegistry ids, IntArray entities) {
        this.world = world;
        this.ids = ids;
        var shapes = world.getMapper(SpatialFootprintComponent.class);
        for (int i = 0; i < entities.size; i++) {
            int id = entities.get(i);
            if (shapes.has(id)) {
                entries.add(new Entry(bind(id), shapes.get(id).copy()));
            }
        }
    }

    long bind(int entity) {
        long existing = ids.historyIdOfEntity(entity);
        if (existing > 0) {
            return existing;
        }
        long created = ids.ensureForEntity(entity);
        fresh.add(created);
        return created;
    }

    private void releaseUncommittedBindings() {
        for (long binding : fresh) {
            int id = ids.entityOfHistoryId(binding);
            if (id >= 0) {
                ids.unbindEntity(id);
            }
        }
        fresh.clear();
    }

    boolean empty() {
        return entries.isEmpty();
    }

    int[] resolve(boolean restore) {
        var hierarchy = world.getSystem(GameObjectHierarchySystem.class);
        if (hierarchy != null) {
            hierarchy.topologyForRemoval();
        }
        var shapes = world.getMapper(SpatialFootprintComponent.class);
        int[] entities = new int[entries.size()];
        for (int i = 0; i < entries.size(); i++) {
            var entry = entries.get(i);
            int id = ids.entityOfHistoryId(entry.history);
            if (id < 0 || !world.getEntityManager().isActive(id)
                    || (restore ? shapes.has(id) : !EditSpatialFootprintCommand.Snapshot.capture(entry.value)
                    .equals(EditSpatialFootprintCommand.Snapshot.capture(shapes.getSafe(id, null))))) {
                throw new IllegalStateException("Spatial footprint changed or is unavailable.");
            }
            entities[i] = id;
        }
        if (restore && entities.length > 0) {
            SpatialActorAdmission.requireRestoredOwners(world, entities);
        }
        return entities;
    }

    void apply(boolean restore, Runnable refresh, Runnable notify) {
        apply(resolve(restore), restore, refresh, refresh, notify);
    }

    void apply(int[] entities, boolean restore, Runnable refresh, Runnable repairState, Runnable notify) {
        EventFlow.i().publishApplied(() -> {
            try {
                write(entities, restore);
                refresh.run();
                notify.run();
                fresh.clear();
                return CommandOutcome.APPLIED;
            } catch (RuntimeException | Error failure) {
                try {
                    write(entities, !restore);
                    repairState.run();
                    releaseUncommittedBindings();
                } catch (RuntimeException | Error repair) {
                    throw new RepairFailure(failure, repair);
                }
                throw failure;
            }
        }, CommandOutcome.APPLIED);
    }

    private void write(int[] entities, boolean present) {
        var mapper = world.getMapper(SpatialFootprintComponent.class);
        var dirty = world.getSystem(DirtyTrackerSystem.class);
        for (int i = 0; i < entities.length; i++) {
            int id = entities[i];
            if (present) {
                mapper.create(id).set(entries.get(i).value);
            } else {
                mapper.remove(id);
            }
            if (dirty != null) {
                dirty.order(id);
            }
        }
    }
}
