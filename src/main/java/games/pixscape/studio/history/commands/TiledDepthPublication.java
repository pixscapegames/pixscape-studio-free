package games.pixscape.studio.history.commands;

import com.artemis.World;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsCompiledFixturesComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.physics.PreparedPhysicsBodyCandidate;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.event.EventFlow;

/** Shared commit point for execute, Undo and Redo. Physics publishes by swapping arrays. */
final class TiledDepthPublication {
    private TiledDepthPublication() {}

    static int parent(World world, int id) {
        if (world == null || id < 0 || !world.getEntityManager().isActive(id)) {
            return -1;
        }
        var member = world.getMapper(games.pixscape.runtime.component.GameObjectMemberComponent.class).getSafe(id, null);
        return member == null ? -1 : member.parentStableId;
    }

    static CommandOutcome publish(Command source, World world, int id, TiledLayerComponent tiles,
                                  boolean enabled, float altitude, float height, PreparedPhysicsBodyCandidate physics) {
        var data = tiles.data;
        boolean oldEnabled = tiles.spatialEnabled;
        float oldAltitude = tiles.defaultTileAltitude;
        float oldHeight = tiles.defaultTileHeight;
        boolean runtimeEnabled = data != null && data.spatialEnabled;
        float runtimeAltitude = data == null ? 0f : data.defaultTileAltitude;
        float runtimeHeight = data == null ? 0f : data.defaultTileHeight;
        var body = physics == null ? null : world.getMapper(PhysicsBodyComponent.class).getSafe(id, null);
        var shapes = physics == null ? null : world.getMapper(PhysicsShapesComponent.class).getSafe(id, null);
        var cache = physics == null ? null : world.getMapper(PhysicsCompiledFixturesComponent.class).getSafe(id, null);
        if (physics != null && (body == null || shapes == null
                || shapes.shapes.size == 0 || cache == null || !cache.valid)) {
            return CommandOutcome.REJECTED;
        }
        int bodyType = body == null ? 0 : body.type;
        var previousShapes = shapes == null ? null : shapes.shapes;
        var fixtures = cache == null ? null : cache.fixtures;
        int generation = cache == null ? 0 : cache.generation;
        return EventFlow.i().publishApplied(() -> {
            try {
                tiles.spatialEnabled = enabled;
                tiles.defaultTileAltitude = altitude;
                tiles.defaultTileHeight = height;
                if (data != null) {
                    data.spatialEnabled = enabled;
                    data.defaultTileAltitude = altitude;
                    data.defaultTileHeight = height;
                    data.markAllChunksContentDirty();
                }
                if (physics != null) {
                    SpatialBlockCommandSupport.publishStaticTiledPhysicsCandidate(world, id, previousShapes, physics);
                    if (!cache.valid || cache.fixtures == fixtures) {
                        throw new IllegalStateException("Missing projected fixtures.");
                    }
                }
                invalidate(world, id);
                EventFlow.i().publish(new EventFlow.LayerSpatialDepthChanged(id, EventFlow.tag(source)));
                return CommandOutcome.APPLIED;
            } catch (RuntimeException | Error failure) {
                try {
                    tiles.spatialEnabled = oldEnabled;
                    tiles.defaultTileAltitude = oldAltitude;
                    tiles.defaultTileHeight = oldHeight;
                    if (physics != null) {
                        body.type = bodyType;
                        shapes.shapes = previousShapes;
                        cache.fixtures = fixtures;
                        cache.generation = generation;
                        cache.valid = true;
                    }
                    if (data != null) {
                        data.spatialEnabled = runtimeEnabled;
                        data.defaultTileAltitude = runtimeAltitude;
                        data.defaultTileHeight = runtimeHeight;
                        data.markAllChunksContentDirty();
                    }
                    invalidate(world, id);
                } catch (RuntimeException | Error repair) {
                    throw new RepairFailure(failure, repair);
                }
                throw failure;
            }
        }, CommandOutcome.APPLIED);
    }

    private static void invalidate(World world, int id) {
        var dirty = world.getSystem(DirtyTrackerSystem.class);
        if (dirty != null) {
            dirty.layer(id);
            dirty.order(id);
        }
    }

    private static final class RepairFailure extends IllegalStateException implements RecoveryStatus {
        RepairFailure(Throwable original, Throwable repair) {
            super("Could not verify tiled depth rollback.", original);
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
}
