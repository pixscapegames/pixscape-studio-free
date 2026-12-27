package games.pixscape.studio.service.gameobject;

import com.artemis.Aspect;
import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntIntMap;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.VisibilityComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.system.GameObjectCompositionSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.helper.AuthoredGeometryTransform;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.zorder.LayerLogicalOrderService;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Cold, Studio-thread snapshot of Items. Only immutable values and scene stable keys leave this call. */
public final class GameObjectInspection {
    public record Pose(float x, float y, float originX, float originY, float scaleX, float scaleY, float rotationRad) {}

    public record Node(int key, String name, GameObjectRole role, int parent, int root, int queryRoot,
                       int rank, int depth, int childCount, int layer, int layerIndex, String layerName, int z,
                       boolean visible, boolean layerVisible, boolean editorVisible, Pose local, Pose resolved) {}

    private record Visit(int id, int parent, int root, int rank, int depth, int relative) {}

    private GameObjectInspection() {}

    /** A negative target requests composition roots only. One identity pass and one ordered forest walk. */
    public static List<Node> snapshot(SceneEditorContext context, int target) {
        ready(context.hasCurrentGeometry());
        World world = context.world();
        var ids = context.identityRegistry();
        var hierarchy = world.getSystem(GameObjectHierarchySystem.class);
        var composition = world.getSystem(GameObjectCompositionSystem.class);
        ready(hierarchy != null && composition != null);
        var topology = hierarchy.topology();
        var state = composition.state();
        var layers = context.layerService();
        var indexes = world.getMapper(EntityIndexComponent.class);
        var members = world.getMapper(GameObjectMemberComponent.class);
        var roots = new ArrayList<Integer>();
        var indexed = new IntArray();
        ids.collectIndexedEntityIds(indexed);
        limit(indexed.size <= 65536);
        int expected = 0;
        for (int i = 0; i < indexed.size; i++) {
            int id = indexed.get(i);
            if (!indexes.has(id) || world.getMapper(LayerComponent.class).has(id)
                    || world.getMapper(PhysicsJointComponent.class).has(id)) {
                ready(!members.has(id));
                continue;
            }
            expected++;
            ready(id < topology.getEntityCapacity() && id < state.getEntityCapacity());
            var member = members.getSafe(id, null);
            if (member == null) {
                ready(!topology.parented[id]);
                roots.add(id);
            } else {
                int parent = ids.findByStableId(member.parentStableId);
                ready(parent >= 0 && world.getMapper(GameObjectComponent.class).has(parent)
                        && topology.parented[id] && topology.parentEntityId[id] == parent);
            }
        }
        roots.sort((a, b) -> {
            var first = indexes.get(a);
            var second = indexes.get(b);
            int layer = Integer.compare(second.layerIndex, first.layerIndex);
            return layer != 0 ? layer : LayerLogicalOrderService.compareTopToBottom(a, first.zIndex, b, second.zIndex);
        });
        var result = new ArrayList<Node>();
        var stack = new ArrayDeque<Visit>();
        var visited = new HashSet<Integer>();
        int previous = -1;
        int rank = 0;
        for (int root : roots) {
            int layerIndex = indexes.get(root).layerIndex;
            if (previous != layerIndex) {
                rank = 0;
                previous = layerIndex;
            }
            stack.push(new Visit(root, -1, root, rank++, 0, -1));
            while (!stack.isEmpty()) {
                var visit = stack.pop();
                int id = visit.id;
                ready(visited.add(id) && visit.depth < 1024 && ids.getStableId(id) > 0
                        && indexes.has(id) && id < topology.getEntityCapacity() && id < state.getEntityCapacity());
                if (visit.parent >= 0) {
                    ready(members.has(id) && topology.parentEntityId[id] == visit.parent
                            && topology.rootEntityId[id] == root);
                }
                var children = GameObjectRole.children(state, id);
                int depth = id == target ? 0 : visit.relative;
                for (int i = children.size - 1; i >= 0; i--) {
                    stack.push(new Visit(children.get(i), id, root, i, visit.depth + 1, depth < 0 ? -1 : depth + 1));
                }
                var role = GameObjectRole.of(world, id);
                if (target < 0 ? visit.parent >= 0 || !role.composition() : depth < 0) {
                    continue;
                }
                if (TiledEntityRole.of(world, id) != TiledEntityRole.NONE) {
                    throw new IllegalArgumentException("Structural node.");
                }
                ready(layers.getPublishedEffectiveLayerIndex(id) == layerIndex);
                int layer = layers.getLayerEntity(layerIndex);
                ready(layer >= 0 && ids.getStableId(layer) > 0);
                var local = world.getMapper(TransformComponent.class).getSafe(id, null);
                ready(local != null && (visit.parent < 0 || hierarchy.worldTransforms().isResolved(id)));
                var pose = AuthoredGeometryTransform.resolvedPose(world, id, new TransformComponent());
                result.add(new Node(ids.getStableId(id), ids.getName(id), role, key(ids, visit.parent),
                        ids.getStableId(root), ids.getStableId(target < 0 ? root : target),
                        visit.rank, Math.max(0, depth), children.size, ids.getStableId(layer), layerIndex,
                        layers.getName(layer), indexes.get(id).zIndex, visible(world, id), visible(world, layer),
                        layers.isPublishedContentVisible(id) && layers.isTiledEditorVisible(id), pose(local), pose(pose)));
            }
        }
        ready(visited.size() == expected);
        if (target >= 0 && result.isEmpty()) {
            throw new IllegalArgumentException("Not a scene item.");
        }
        return List.copyOf(result);
    }

    private static int key(IdentityRegistry ids, int entity) {
        return entity < 0 ? -1 : ids.getStableId(entity);
    }

    private static boolean visible(World world, int id) {
        var flag = world.getMapper(VisibilityComponent.class).getSafe(id, null);
        return flag == null || flag.visible;
    }

    private static Pose pose(TransformComponent t) {
        return new Pose(t.x, t.y, t.originX, t.originY, t.scaleX, t.scaleY, t.rotationRad);
    }

    /**
     * Walk only this published subtree. One cold member pass proves completeness and
     * recovers native file order. The old writer scanned the same subscription until
     * stable. A child preceding its parent was first reachable on the next pass.
     */
    static IntArray publicationOrder(World world, int root, int limit) {
        var ids = IdentityRegistry.boundTo(world);
        var topology = world.getSystem(GameObjectHierarchySystem.class).topology();
        var state = world.getSystem(GameObjectCompositionSystem.class).state();
        var members = world.getMapper(GameObjectMemberComponent.class);
        var indexes = world.getMapper(EntityIndexComponent.class);
        var pending = new IntArray();
        var depths = new IntIntMap();
        var positions = new IntIntMap();
        pending.add(root);
        depths.put(root, 0);
        for (int i = 0; i < pending.size; i++) {
            int id = pending.get(i);
            int depth = depths.get(id, -1);
            ready(depth >= 0 && depth < 1024 && id < topology.getEntityCapacity()
                    && id < state.getEntityCapacity() && world.getEntityManager().isActive(id)
                    && ids.getStableId(id) > 0 && ids.findByStableId(ids.getStableId(id)) == id
                    && indexes.has(id) && topology.parented[id] == (id != root));
            int previous = -1;
            int child = state.orderedFirstChildEntityId[id];
            while (child >= 0) {
                limit(pending.size < limit);
                ready(child < state.getEntityCapacity() && child < topology.getEntityCapacity()
                        && !depths.containsKey(child) && members.has(child) && indexes.has(child)
                        && world.getMapper(GameObjectComponent.class).has(id)
                        && members.get(child).parentStableId == ids.getStableId(id)
                        && topology.parentEntityId[child] == id && topology.rootEntityId[child] == root);
                if (previous >= 0) {
                    int z = indexes.get(child).zIndex;
                    int prior = indexes.get(previous).zIndex;
                    ready(prior < z || prior == z && ids.getStableId(previous) < ids.getStableId(child));
                }
                depths.put(child, depth + 1);
                pending.add(child);
                previous = child;
                child = state.orderedNextSiblingEntityId[child];
            }
            ready(child == -1);
        }

        var subscription = world.getAspectSubscriptionManager()
                .get(Aspect.all(GameObjectMemberComponent.class)).getEntities();
        for (int i = 0; i < subscription.size(); i++) {
            int id = subscription.get(i);
            var member = members.getSafe(id, null);
            ready(member != null);
            if (depths.containsKey(ids.findByStableId(member.parentStableId))) {
                ready(depths.containsKey(id) && id != root && !positions.containsKey(id));
                positions.put(id, i);
            }
        }
        ready(positions.size == pending.size - 1);
        var rounds = new IntIntMap();
        var ordered = new ArrayList<Integer>(positions.size);
        for (int i = 1; i < pending.size; i++) {
            int id = pending.get(i);
            int parent = topology.parentEntityId[id];
            int round = rounds.get(parent, 0);
            if (positions.get(id, -1) < positions.get(parent, -1)) {
                round++;
            }
            rounds.put(id, round);
            ordered.add(id);
        }
        ordered.sort(java.util.Comparator.<Integer>comparingInt(id -> rounds.get(id, 0))
                .thenComparingInt(id -> positions.get(id, -1)));
        for (int i = 0; i < ordered.size(); i++) {
            pending.set(i + 1, ordered.get(i));
        }
        return pending;
    }

    static void limit(boolean ok) {
        if (!ok) {
            throw new Limit();
        }
    }

    public static final class Limit extends RuntimeException {}

    private static void ready(boolean ok) {
        if (!ok) {
            throw new IllegalStateException("Hierarchy is not ready for inspection.");
        }
    }
}
