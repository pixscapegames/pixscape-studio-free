package games.pixscape.studio.history.commands;

import com.artemis.World;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsCompiledFixturesComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.spatial.SpatialBlockData;
import games.pixscape.runtime.spatial.SpatialBlockLinks;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.service.spatial.SpatialStructureTopology;

/** Detached, ordered authored snapshots. The command never installs either snapshot in the World. */
public final class SpatialVolumeChange {
    private final SpatialBlocksComponent before;
    private final SpatialBlocksComponent after;
    private final float oldHeight;
    private final float newHeight;
    private final CommandOutcome outcome;
    private final int parent;
    private final int id;

    private SpatialVolumeChange(World world, int layer, int id, SpatialStructureTopology.Plan topology,
                                SpatialBlocksComponent current, float height, float nextHeight) {
        this.id = id;
        parent = TiledDepthPublication.parent(world, layer);
        before = copy(current);
        after = new SpatialBlocksComponent();
        after.blocks = topology.walls;
        after.links = after.blocks.size < before.blocks.size
                ? SpatialStructureTopology.remainingLinks(before, id) : SpatialBlockLinks.copy(before.links);
        oldHeight = height;
        newHeight = nextHeight;
        outcome = !topology.valid ? CommandOutcome.REJECTED
                : same(before, after) ? CommandOutcome.NO_CHANGE : CommandOutcome.APPLIED;
    }

    static SpatialVolumeChange add(World world, int layer, SpatialBlockData candidate) {
        var current = world == null ? null : SpatialBlockCommandSupport.get(world, layer);
        var tiles = world == null ? null : world.getMapper(TiledLayerComponent.class).getSafe(layer, null);
        int next = current == null ? 1 : current.peekNextSpatialBlockId();
        var prepared = candidate == null ? null : candidate.copy();
        if (prepared != null) {
            prepared.id = next;
        }
        var topology = SpatialStructureTopology.add(current, prepared, tiles == null ? null : tiles.data);
        float height = tiles == null ? 0f : tiles.defaultTileHeight;
        return new SpatialVolumeChange(world, layer, next, topology, current, height, height);
    }

    static SpatialVolumeChange delete(World world, int layer, int id) {
        var current = world == null ? null : SpatialBlockCommandSupport.get(world, layer);
        var tiles = world == null ? null : world.getMapper(TiledLayerComponent.class).getSafe(layer, null);
        var topology = SpatialStructureTopology.delete(current, id, tiles == null ? null : tiles.data);
        float height = tiles == null ? 0f : tiles.defaultTileHeight;
        return new SpatialVolumeChange(world, layer, id, topology, current, height, height);
    }

    static SpatialVolumeChange edit(World world, int layer, int id, SpatialBlockData replacement) {
        var current = world == null ? null : SpatialBlockCommandSupport.get(world, layer);
        var tiles = world == null ? null : world.getMapper(TiledLayerComponent.class).getSafe(layer, null);
        var topology = SpatialStructureTopology.edit(current, id, replacement, tiles == null ? null : tiles.data);
        float height = tiles == null ? 0f : tiles.defaultTileHeight;
        var old = SpatialBlockCommandSupport.find(current, id);
        float next = height;
        for (var wall : topology.walls) {
            if (wall.id == id && old != null && wall.height != old.height) {
                next = wall.height;
            }
        }
        return new SpatialVolumeChange(world, layer, id, topology, current, height, next);
    }

    private static SpatialBlocksComponent copy(SpatialBlocksComponent value) {
        var result = new SpatialBlocksComponent();
        if (value != null) {
            result.blocks = SpatialBlockCommandSupport.snapshot(value);
            result.links = SpatialBlockLinks.copy(value.links);
        }
        return result;
    }

    public SpatialBlocksComponent snapshot(boolean applied) {
        return copy(applied ? after : before);
    }

    public float height(boolean applied) {
        return applied ? newHeight : oldHeight;
    }

    public int target() {
        return id;
    }

    CommandOutcome outcome() {
        return outcome;
    }

    public boolean changed() {
        return outcome == CommandOutcome.APPLIED;
    }

    public boolean equivalent(SpatialVolumeChange other) {
        return other != null && id == other.id && outcome == other.outcome && parent == other.parent
                && oldHeight == other.oldHeight && newHeight == other.newHeight
                && same(before, other.before) && same(after, other.after);
    }

    private static boolean same(SpatialBlocksComponent a, SpatialBlocksComponent b) {
        if (b == null) {
            return a.blocks.isEmpty() && a.links.isEmpty();
        }
        if (a.blocks.size != b.blocks.size || a.links.size != b.links.size) {
            return false;
        }
        for (int i = 0; i < a.blocks.size; i++) {
            if (!SpatialBlockCommandSupport.same(a.blocks.get(i), b.blocks.get(i))) {
                return false;
            }
        }
        for (int i = 0; i < a.links.size; i++) {
            var x = a.links.get(i);
            var y = b.links.get(i);
            if (x.firstBlockId != y.firstBlockId || x.firstFace != y.firstFace
                    || x.secondBlockId != y.secondBlockId || x.secondFace != y.secondFace) {
                return false;
            }
        }
        return true;
    }

    public boolean matches(World world, int layer, boolean applied) {
        var tiled = world.getMapper(TiledLayerComponent.class).getSafe(layer, null);
        return parent == TiledDepthPublication.parent(world, layer)
                && (tiled == null || tiled.defaultTileHeight == height(applied))
                && same(applied ? after : before, SpatialBlockCommandSupport.get(world, layer));
    }

    void validate(World world, int layer, Float scale) {
        if (outcome == CommandOutcome.REJECTED) {
            throw new IllegalArgumentException("Invalid volume topology.");
        }
        if (changed() && SpatialBlockCommandSupport.prepareReplacement(world, layer, after.blocks, after.links,
                scale, reason -> { throw new IllegalArgumentException(reason); }) == null) {
            throw new IllegalArgumentException("Volume validation failed.");
        }
    }

    CommandOutcome apply(World world, int layer, boolean forward, Float scale, Object source, Runnable select,
                         java.util.function.Consumer<SpatialBlocksComponent> allocate) {
        if (!changed()) {
            return outcome;
        }
        if (!matches(world, layer, !forward)) {
            return CommandOutcome.REJECTED;
        }
        var target = forward ? after : before;
        var prepared = SpatialBlockCommandSupport.prepareReplacement(world, layer, target.blocks, target.links, scale, null);
        if (prepared == null) {
            return CommandOutcome.REJECTED;
        }
        boolean absent = SpatialBlockCommandSupport.get(world, layer) == null;
        var component = SpatialBlockCommandSupport.getOrCreate(world, layer);
        int next = component.nextSpatialBlockId;
        var blocks = component.blocks;
        var links = component.links;
        int revision = component.revision;
        var tiled = world.getMapper(TiledLayerComponent.class).getSafe(layer, null);
        float runtimeHeight = tiled != null && tiled.data != null ? tiled.data.defaultTileHeight : 0f;
        var shapes = world.getMapper(PhysicsShapesComponent.class).getSafe(layer, null);
        var body = world.getMapper(PhysicsBodyComponent.class).getSafe(layer, null);
        var compiled = world.getMapper(PhysicsCompiledFixturesComponent.class).getSafe(layer, null);
        var originalShapes = shapes == null ? null : shapes.shapes;
        var fixtures = compiled == null ? null : compiled.fixtures;
        int generation = compiled == null ? 0 : compiled.generation;
        int type = body == null ? 0 : body.type;
        return EventFlow.i().publishApplied(() -> {
            try {
                if (allocate != null) {
                    allocate.accept(component);
                }
                prepared.publish(world, layer, component);
                if (oldHeight != newHeight && tiled != null) {
                    tiled.defaultTileHeight = height(forward);
                    if (tiled.data != null) {
                        tiled.data.defaultTileHeight = tiled.defaultTileHeight;
                        tiled.data.markAllChunksContentDirty();
                    }
                    EventFlow.i().publish(new EventFlow.LayerSpatialDepthChanged(layer, EventFlow.tag(source)));
                }
                SpatialBlockCommandSupport.markChanged(world, layer, source);
                if (select != null) {
                    select.run();
                }
                return CommandOutcome.APPLIED;
            } catch (RuntimeException | Error failure) {
                try {
                    component.nextSpatialBlockId = next;
                    component.blocks = blocks;
                    component.links = links;
                    component.revision = revision;
                    if (absent) {
                        world.getMapper(SpatialBlocksComponent.class).remove(layer);
                    }
                    if (prepared.physics() != null) {
                        shapes.shapes = originalShapes;
                        body.type = type;
                        compiled.fixtures = fixtures;
                        compiled.generation = generation;
                        compiled.valid = true;
                    }
                    if (oldHeight != newHeight && tiled != null) {
                        tiled.defaultTileHeight = height(!forward);
                        if (tiled.data != null) {
                            tiled.data.defaultTileHeight = runtimeHeight;
                            tiled.data.markAllChunksContentDirty();
                        }
                    }
                } catch (RuntimeException | Error repair) {
                    throw new RepairFailure(failure, repair);
                }
                throw failure;
            }
        }, CommandOutcome.APPLIED);
    }

    private static final class RepairFailure extends IllegalStateException implements RecoveryStatus {
        RepairFailure(Throwable original, Throwable repair) {
            super("Could not verify volume rollback.", original);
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
