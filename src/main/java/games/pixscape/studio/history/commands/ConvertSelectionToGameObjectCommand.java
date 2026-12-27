package games.pixscape.studio.history.commands;

import games.pixscape.runtime.tiled.TiledEntityRole;

import games.pixscape.runtime.render.SortKey64;
import games.pixscape.studio.history.commands.ItemMovePreparation.Pose;
import games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations;
import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.hierarchy.GameObjectTransformMath;
import games.pixscape.runtime.render.GeometryDirty;
import games.pixscape.runtime.render.PhysicsDirtyBits;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.initializer.GameObjectRootInitializer;
import games.pixscape.studio.service.SelectionService;
import games.pixscape.studio.service.zorder.LayerLogicalOrderService;

import java.util.ArrayList;
import java.util.List;

/**
 * One history operation that wraps existing top-level scene items in a real Game Object root.
 */
public final class ConvertSelectionToGameObjectCommand implements Command {
    record Entry(int key, int z, int targetZ, Pose before, Pose local) {
        boolean member() {
            return local != null;
        }
    }

    record Layout(Pose pose, int layer, int rank, int z, List<Entry> entries) {}

    static Layout layout(World world, LayerLogicalOrderService.LayerOrder order, IntArray selected, Pose pose) {
        var items = order.items();
        int rank = 0;
        if (selected.size > 0) {
            while (rank < items.size() && items.get(rank).entityId() != selected.first()) {
                rank++;
            }
        }
        int front = items.size() - selected.size;
        if (rank > front || Math.max(front, selected.size - 1) > SortKey64.MAX_Z) {
            throw new IllegalArgumentException("Invalid range or exhausted layer order.");
        }
        var entries = new ArrayList<Entry>(items.size());
        var root = pose.component();
        var ids = IdentityRegistry.boundTo(world);
        for (int i = 0; i < items.size(); i++) {
            int id = items.get(i).entityId();
            int key = ids.getStableId(id);
            if (key <= 0 || ids.findByStableId(key) != id) {
                throw new IllegalStateException("Invalid identity in layer order.");
            }
            int z = world.getMapper(EntityIndexComponent.class).get(id).zIndex;
            if (i >= rank && i < rank + selected.size) {
                if (id != selected.get(i - rank)) {
                    throw new IllegalArgumentException("Expected contiguous items in layer order.");
                }
                TiledEntityRole.requireGenericMember(world, id);
                boolean group = world.getMapper(GameObjectComponent.class).has(id);
                var before = world.getMapper(TransformComponent.class).get(id);
                var local = GameObjectTransformMath.worldToLocal(root, before, group, new TransformComponent());
                var restored = GameObjectTransformMath.localToWorld(root, local, group, new TransformComponent());
                if (!Pose.read(before).closeTo(Pose.read(restored))) {
                    throw new IllegalArgumentException("Conversion exceeds world-pose tolerance.");
                }
                entries.add(new Entry(key, z, selected.size - 1 - (i - rank), Pose.read(before), Pose.read(local)));
            } else {
                entries.add(new Entry(key, z, i < rank ? front - i : items.size() - 1 - i, null, null));
            }
        }
        return new Layout(Pose.read(root), order.layerIndex(), rank, front - rank, List.copyOf(entries));
    }

    private final World world;
    private final HistoryIdRegistry historyIds;
    private final IdentityRegistry identities;
    private final SelectionService selection;
    private final Layout layout;
    private final long[] bindings;
    private final GameObjectRootInitializer initializer;
    private final CreateEntityCommand createRoot;
    private final IntArray previous;
    private final int sourceTag = EventFlow.tag(this);

    public static ConvertSelectionToGameObjectCommand empty(World world, HistoryIdRegistry historyIds,
                                                            SelectionService selection, int layer, float x, float y) {
        var order = new LayerLogicalOrderService(world).derive(layer);
        return new ConvertSelectionToGameObjectCommand(world, historyIds, IdentityRegistry.boundTo(world),
                selection, layout(world, order, new IntArray(), new Pose(x, y, 0, 0, 0, 1, 1)), "", "Game Object");
    }

    public ConvertSelectionToGameObjectCommand(
            World world, HistoryIdRegistry historyIds, IdentityRegistry identities,
            SelectionService selection, IntArray selectedTopToBottom,
            LayerLogicalOrderService.LayerOrder order, float rootX, float rootY,
            float rootOriginX, float rootOriginY, String sourceAssetId) {
        this(world, historyIds, identities, selection, layout(world, order, selectedTopToBottom,
                new Pose(rootX, rootY, rootOriginX, rootOriginY, 0, 1, 1)), sourceAssetId, "Game Object");
        if (selectedTopToBottom.size == 0) {
            throw new IllegalArgumentException("Expected a non-empty selection.");
        }
    }

    ConvertSelectionToGameObjectCommand(World world, HistoryIdRegistry historyIds, IdentityRegistry identities,
                                        SelectionService selection, Layout layout, String sourceAssetId, String name) {
        this.world = world;
        this.historyIds = historyIds;
        this.identities = identities;
        this.selection = selection;
        this.layout = layout;
        previous = selectedKeys();
        bindings = new long[layout.entries.size()];
        for (int i = 0; i < bindings.length; i++) {
            bindings[i] = historyIds.ensureForEntity(identities.findByStableId(layout.entries.get(i).key));
        }
        var pose = layout.pose;
        initializer = new GameObjectRootInitializer(world)
                .configure(pose.x(), pose.y(), pose.originX(), pose.originY(), layout.layer)
                .setSourceAssetId(sourceAssetId).setName(name);
        initializer.overrideZIndex(layout.z);
        createRoot = new CreateEntityCommand(world, historyIds, initializer, identities::indexEntityImmediately);
    }

    public int getCreatedEntityId() {
        return createRoot.liveBinding();
    }

    @Override
    public String label() {
        return layout.entries.stream().anyMatch(Entry::member) ? "Convert Selection to Game Object" : "Create Game Object";
    }

    @Override
    public void redo() {
        transition(false);
    }

    @Override
    public void undo() {
        transition(true);
    }

    private void transition(boolean undo) {
        var entities = resolveAll(undo);
        var selected = selectedKeys();
        EventFlow.i().publishApplied(() -> {
            boolean created = false;
            try {
                if (!undo) {
                    if (initializer.stableId() <= 0) {
                        initializer.setIdentityStableId(identities.allocateStableId());
                    }
                    createRoot.redo();
                    created = true;
                    dirty(getCreatedEntityId());
                }
                write(entities, undo);
                if (selection != null) {
                    if (undo) {
                        restore(previous);
                    } else {
                        selection.selectOnly(getCreatedEntityId());
                    }
                }
                EventFlow.i().publish(new EventFlow.EntityZOrderChanged(layout.layer, sourceTag));
                if (undo) {
                    createRoot.undo();
                }
                return CommandOutcome.APPLIED;
            } catch (RuntimeException | Error failure) {
                if (created || undo) {
                    write(entities, !undo);
                    if (created) {
                        createRoot.undo();
                    }
                    restore(selected);
                }
                throw failure;
            }
        }, CommandOutcome.APPLIED);
    }

    private int[] resolveAll(boolean undo) {
        int root = getCreatedEntityId();
        int key = initializer.stableId();
        var members = world.getMapper(GameObjectMemberComponent.class);
        var indexes = world.getMapper(EntityIndexComponent.class);
        int[] resolved = new int[bindings.length];
        int count = 0;
        for (int i = 0; i < bindings.length; i++) {
            var row = layout.entries.get(i);
            int id = historyIds.entityOfHistoryId(bindings[i]);
            if (id < 0 || identities.findByStableId(row.key) != id || identities.getStableId(id) != row.key) {
                throw new IllegalStateException("Layer item identity changed.");
            }
            var link = members.getSafe(id, null);
            var index = indexes.getSafe(id, null);
            if (index == null || index.layerIndex != layout.layer || index.zIndex != (undo ? row.targetZ : row.z)
                    || (undo && row.member() ? link == null || link.parentStableId != key : link != null)) {
                throw new IllegalStateException("Layer order or membership changed.");
            }
            if (row.member()) {
                var pose = Pose.read(world.getMapper(TransformComponent.class).get(id));
                if (!pose.closeTo(undo ? row.local : row.before)) {
                    throw new IllegalStateException("Member pose changed.");
                }
                count++;
            }
            resolved[i] = id;
        }
        int expected = undo ? bindings.length - count + 1 : bindings.length;
        if (new LayerLogicalOrderService(world).derive(layout.layer).items().size() != expected) {
            throw new IllegalStateException("Layer membership changed.");
        }
        if (undo) {
            GameObjectHierarchyCommandSupport.requireUnreferenced(world, identities, key);
            var children = CurrentGameObjectRelations.collectCurrentChildrenByParentStableId(world, identities).get(key);
            if (root < 0 || identities.findByStableId(key) != root || identities.getStableId(root) != key
                    || members.has(root) || !world.getMapper(GameObjectComponent.class).has(root)
                    || indexes.get(root).layerIndex != layout.layer || indexes.get(root).zIndex != layout.z
                    || (children == null ? 0 : children.size) != count) {
                throw new IllegalStateException("Created group changed.");
            }
        } else if (key > 0 && identities.findByStableId(key) >= 0) {
            throw new IllegalStateException("Group identity is already in use.");
        }
        return resolved;
    }

    private void write(int[] entities, boolean restore) {
        var members = world.getMapper(GameObjectMemberComponent.class);
        for (int i = 0; i < entities.length; i++) {
            int id = entities[i];
            var row = layout.entries.get(i);
            if (row.member()) {
                if (restore) {
                    members.remove(id);
                } else {
                    members.create(id).parentStableId = initializer.stableId();
                }
                GameObjectHierarchyCommandSupport.apply(world.getMapper(TransformComponent.class).get(id),
                        (restore ? row.before : row.local).component());
            }
            if (row.member() || row.z != row.targetZ) {
                world.getMapper(EntityIndexComponent.class).get(id).zIndex = restore ? row.z : row.targetZ;
                dirty(id);
            }
        }
    }

    private IntArray selectedKeys() {
        var keys = new IntArray();
        if (selection != null) {
            var values = selection.getSelectionSnapshot();
            int first = selection.getFirstSelectedEntityId();
            if (first >= 0) {
                keys.add(identities.getStableId(first));
            }
            for (int i = 0; i < values.size; i++) {
                if (values.get(i) != first) {
                    keys.add(identities.getStableId(values.get(i)));
                }
            }
        }
        return keys;
    }

    private void restore(IntArray keys) {
        if (selection != null) {
            var values = new IntArray();
            for (int i = 0; i < keys.size; i++) {
                int id = identities.findByStableId(keys.get(i));
                if (id >= 0) {
                    values.add(id);
                }
            }
            selection.replaceSelection(values, SelectionService.SelectionSource.VIEWPORT);
        }
    }

    private void dirty(int entityId) {
        DirtyTrackerSystem dirty = world.getSystem(DirtyTrackerSystem.class);
        if (dirty != null) {
            dirty.geometry(entityId, GeometryDirty.ALL);
            dirty.layer(entityId);
            dirty.order(entityId);
            if (world.getMapper(PhysicsBodyComponent.class).has(entityId)) {
                dirty.physics(entityId, PhysicsDirtyBits.ALL);
            }
        }
    }
}
