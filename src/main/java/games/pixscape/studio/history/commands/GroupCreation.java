package games.pixscape.studio.history.commands;

import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.component.physics.PhysicsGearJointComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.helper.OrientedBoundsHelper;
import games.pixscape.runtime.hierarchy.GameObjectTransformMath;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.history.commands.ItemMovePreparation.*;
import games.pixscape.studio.history.initializer.GameObjectRootInitializer;
import games.pixscape.studio.service.gameobject.GameObjectGrouping;
import games.pixscape.studio.service.zorder.LayerLogicalOrderService;

import java.util.*;

/** One scene-local composition. Only the detached projection may outlive preparation. */
public final class GroupCreation {
    public record Update(int z, Pose pose, boolean member, boolean promote) {}
    public record Joint(int entity, long binding, int type, int first, int second, int gearA, int gearB) {}

    public record Projection(String name, int layer, ItemMove.Layer target, int parent, int rank, int z,
                             Pose local, Pose resolved, List<Integer> members, List<Integer> covered,
                             List<Integer> siblings, Map<Integer, ItemMove.Dependency> guards,
                             Map<Integer, Update> updates, Map<Integer, List<Float>> bounds,
                             Map<Integer, Joint> joints) {
        public boolean promoted() {
            return parent != 0 && updates.containsKey(parent);
        }

        public long storageCost() {
            long cost = name.length() + target.values().name().length() + target.values().description().length();
            for (var entry : guards.values()) {
                cost += entry.authored().storageCost() + Objects.toString(entry.provenance(), "").length();
            }
            return cost;
        }

        public boolean matches(SceneEditorDocument document, int createdKey, boolean applied) {
            try {
                var current = new Current(document, true);
                if (!target.equals(ItemMove.readLayer(document, current, layer))) {
                    return false;
                }
                var expected = new ArrayList<>(siblings);
                if (applied) {
                    var group = ItemMove.read(document, current, createdKey);
                    var node = group.authored();
                    if (!node.group() || node.parent() != parent || node.z() != z || !node.pose().equals(local)
                            || group.layer() != layer || !group.worldPose().closeTo(resolved)
                            || group.provenance() != null || group.body() || node.foot() != null || node.light() != null
                            || node.represented() != null || node.layer() != target.index()
                            || !name.equals(current.world.getMapper(PixscapeIdentityComponent.class).get(group.entity()).name)
                            || !current.order(new Group(0, createdKey)).equals(members)) {
                        return false;
                    }
                    expected.subList(rank, rank + members.size()).clear();
                    expected.add(rank, createdKey);
                } else if (createdKey > 0 && current.ids.findByStableId(createdKey) >= 0) {
                    return false;
                }
                if (!current.order(destination(layer, parent)).equals(expected)) {
                    return false;
                }
                for (var entry : guards.entrySet()) {
                    int key = entry.getKey();
                    var old = entry.getValue();
                    var now = ItemMove.read(document, current, key);
                    var node = old.authored();
                    var update = applied ? updates.get(key) : null;
                    if (update != null) {
                        node = node.moved(new State(key, update.member ? createdKey : node.parent(), node.layer(),
                                update.z, update.pose, node.group() || update.promote));
                    }
                    if (!node.equals(now.authored()) || old.entity() != now.entity()
                            || old.binding() > 0 && old.binding() != now.binding()
                            || old.body() != now.body() || old.owner() != now.owner() || old.layer() != now.layer()
                            || !Objects.equals(old.provenance(), now.provenance())
                            || !old.worldPose().closeTo(now.worldPose())) {
                        return false;
                    }
                }
                var tree = new HashSet<Integer>();
                for (int root : members) {
                    current.collectSubtree(root, tree);
                }
                if (!tree.equals(bounds.keySet())) {
                    return false;
                }
                for (var joint : joints.entrySet()) {
                    if (!joint.getValue().equals(joint(document, current, current.entity(joint.getKey())))) {
                        return false;
                    }
                }
                return true;
            } catch (IllegalArgumentException | IllegalStateException stale) {
                return false;
            }
        }
    }

    private final SceneEditorDocument document;
    private final Projection projection;
    private final ConvertSelectionToGameObjectCommand.Layout layout;

    private GroupCreation(SceneEditorDocument document, Projection projection,
                          ConvertSelectionToGameObjectCommand.Layout layout) {
        this.document = document;
        this.projection = projection;
        this.layout = layout;
    }

    public Projection projection() {
        return projection;
    }

    /** Called only after acceptance. No identity is allocated during preview. */
    public Command command() {
        var ctx = document.context();
        var ids = ctx.identityRegistry();
        var history = ctx.historyManager().historyIds();
        if (layout != null) {
            return new ConvertSelectionToGameObjectCommand(ctx.world(), history, ids, null, layout, "", projection.name);
        }
        var initializer = new GameObjectRootInitializer(ctx.world())
                .configure(0, 0, projection.target.index()).setName(projection.name);
        initializer.setIdentityStableId(ids.allocateStableId());
        return new CreateGameObjectChildCommand(ctx.world(), history, ids, ids.findByStableId(projection.parent),
                initializer, null);
    }

    public static int createdEntityId(Command command) {
        return command instanceof CreateGameObjectChildCommand child ? child.getCreatedEntityId()
                : ((ConvertSelectionToGameObjectCommand) command).getCreatedEntityId();
    }

    private static Group destination(int layer, int parent) {
        return new Group(parent == 0 ? layer : 0, parent);
    }

    public static GroupCreation empty(SceneEditorDocument document, int layer, int parent,
                                      float x, float y, String name) {
        if ((layer == 0) == (parent == 0) || !Float.isFinite(x) || !Float.isFinite(y)
                || parent != 0 && (x != 0 || y != 0)) {
            throw new IllegalArgumentException("Expected one destination and finite coordinates.");
        }
        return prepare(document, layer, parent, x, y, name, List.of());
    }

    public static GroupCreation group(SceneEditorDocument document, List<Integer> sources, String name) {
        if (sources.isEmpty() || Set.copyOf(sources).size() != sources.size()) {
            throw new IllegalArgumentException("Expected distinct source items.");
        }
        return prepare(document, 0, 0, 0, 0, name, sources);
    }

    private static GroupCreation prepare(SceneEditorDocument document, int layer, int parent, float x, float y,
                                         String name, List<Integer> sources) {
        if (document.isClosed() || !document.context().isInitialized()) {
            throw new IllegalArgumentException("An open scene is required.");
        }
        var current = new Current(document, true);
        var world = current.world;
        var ids = current.ids;
        var guards = new LinkedHashSet<Integer>();
        var members = new ArrayList<Integer>();
        var covered = new ArrayList<Integer>();
        var updates = new LinkedHashMap<Integer, Update>();
        var bounds = new HashMap<Integer, List<Float>>();
        var joints = new HashMap<Integer, Joint>();
        Pose local = new Pose(x, y, 0, 0, 0, 1, 1);
        Pose resolved = local;
        int rank = 0;
        int z;
        ConvertSelectionToGameObjectCommand.Layout layout = null;
        if (parent != 0) {
            layer = current.layerOf(parent);
            current.requireLayer(layer);
            current.guardAncestors(parent, guards);
            if (guards.size() >= 1024) {
                throw new IllegalArgumentException("Game Object depth is exhausted.");
            }
            for (int key : guards) {
                var state = current.states.get(key);
                if (TiledEntityRole.of(world, current.entity(key)) != TiledEntityRole.NONE) {
                    throw new IllegalArgumentException("Expected an ordinary parent.");
                }
                GameObjectTransformMath.requirePositiveUniformParentScale(state.pose().component());
            }
            int id = current.entity(parent);
            if (world.getMapper(PhysicsBodyComponent.class).has(id)) {
                GameObjectHierarchyCommandSupport.requirePhysicsAncestry(world, ids, id);
            }
            var child = CreateGameObjectChildCommand.prepare(world, ids, id);
            z = child.z();
            if (child.promote()) {
                updates.put(parent, new Update(current.states.get(parent).z(), child.after(), false, true));
            }
            var transform = GameObjectHierarchyCommandSupport.worldTransform(world, ids, id);
            resolved = Pose.read(GameObjectTransformMath.localToWorld(transform, local.component(), true,
                    new TransformComponent()));
        } else {
            var selected = new IntArray();
            LayerLogicalOrderService.LayerOrder order;
            if (sources.isEmpty()) {
                order = new LayerLogicalOrderService(world).derive(current.requireLayer(layer).index());
            } else {
                var grouping = new GameObjectGrouping(world);
                for (int key : sources) {
                    current.requireLayer(current.layerOf(key));
                    selected.add(current.entity(key));
                }
                selected = grouping.normalizeSelection(selected);
                if (selected.size == 1 && world.getMapper(GameObjectComponent.class).has(selected.first())) {
                    throw new IllegalArgumentException("Selection is already one composition.");
                }
                var plan = grouping.prepareConversion(selected);
                order = plan.order();
                selected = plan.selectedTopToBottom();
                layer = current.layerByIndex(order.layerIndex()).stableId();
                for (int i = 0; i < selected.size; i++) {
                    members.add(ids.getStableId(selected.get(i)));
                }
                for (int key : sources) {
                    if (!members.contains(key)) {
                        covered.add(key);
                    }
                }
                for (int i = 0; i < plan.hierarchy().size; i++) {
                    int entity = plan.hierarchy().get(i);
                    int key = ids.getStableId(entity);
                    guards.add(key);
                    bounds.put(key, geometry(current, entity, key));
                }
                for (int i = 0; i < plan.joints().size; i++) {
                    int entity = plan.joints().get(i);
                    joints.put(ids.getStableId(entity), joint(document, current, entity));
                }
                local = new Pose(plan.rootX(), plan.rootY(), plan.rootOriginX(), plan.rootOriginY(), 0, 1, 1);
                resolved = local;
            }
            layout = ConvertSelectionToGameObjectCommand.layout(world, order, selected, local);
            rank = layout.rank();
            z = layout.z();
            for (var entry : layout.entries()) {
                if (entry.member() || entry.z() != entry.targetZ()) {
                    var pose = entry.member() ? entry.local() : current.states.get(entry.key()).pose();
                    updates.put(entry.key(), new Update(entry.targetZ(), pose, entry.member(), false));
                }
            }
        }
        var siblings = current.order(destination(layer, parent));
        guards.addAll(siblings);
        var dependencies = new LinkedHashMap<Integer, ItemMove.Dependency>();
        for (int key : guards) {
            dependencies.put(key, ItemMove.read(document, current, key));
        }
        if (!members.isEmpty()) {
            requirePreservedBranch(current, local, bounds.keySet(), updates, dependencies);
        }
        var value = new Projection(name == null ? "Game Object" : name, layer, ItemMove.readLayer(document, current, layer),
                parent, rank, z, local, resolved, List.copyOf(members), List.copyOf(covered), List.copyOf(siblings),
                Map.copyOf(dependencies), Map.copyOf(updates), Map.copyOf(bounds), Map.copyOf(joints));
        return new GroupCreation(document, value, layout);
    }

    // A small round-off error on a root can be amplified at a remote descendant.
    private static void requirePreservedBranch(Current current, Pose root, Set<Integer> branch,
                                               Map<Integer, Update> updates,
                                               Map<Integer, ItemMove.Dependency> dependencies) {
        var projected = new HashMap<Integer, TransformComponent>();
        var depths = new HashMap<Integer, Integer>();
        for (int key : current.readingOrder) {
            if (!branch.contains(key)) {
                continue;
            }
            var state = current.states.get(key);
            int parent = state.parentStableId();
            int depth = parent == 0 ? 2 : depths.get(parent) + 1;
            var frame = parent == 0 ? root.component() : projected.get(parent);
            var pose = parent == 0 ? updates.get(key).pose : state.pose();
            var world = GameObjectTransformMath.localToWorld(frame, pose.component(),
                    state.composition(), new TransformComponent());
            if (depth > 1024 || !dependencies.get(key).worldPose().closeTo(Pose.read(world))) {
                throw new IllegalArgumentException("The group exceeds the depth or world pose limit.");
            }
            depths.put(key, depth);
            projected.put(key, world);
        }
    }

    private static Joint joint(SceneEditorDocument document, Current current, int id) {
        var joint = current.world.getMapper(PhysicsJointComponent.class).get(id);
        var gear = current.world.getMapper(PhysicsGearJointComponent.class).getSafe(id, null);
        return new Joint(id, document.context().historyManager().historyIds().historyIdOfEntity(id),
                joint.type, current.ids.getStableId(joint.aEid), current.ids.getStableId(joint.bEid),
                gear == null ? 0 : current.ids.getStableId(gear.joint1Eid),
                gear == null ? 0 : current.ids.getStableId(gear.joint2Eid));
    }

    private static List<Float> geometry(Current current, int entity, int key) {
        var world = current.world;
        var system = world.getSystem(GameObjectHierarchySystem.class);
        if (system != null) {
            var poses = system.worldTransforms();
            var state = current.states.get(key);
            var pose = Pose.read(GameObjectHierarchyCommandSupport.worldTransform(world, current.ids, entity));
            if (!poses.isResolved(entity) || system.topology().parentEntityId[entity] !=
                    (state.parentStableId() == 0 ? -1 : current.entity(state.parentStableId()))
                    || !pose.closeTo(new Pose(poses.x[entity], poses.y[entity], pose.originX(), pose.originY(),
                    poses.rotationRad[entity], poses.scaleX[entity], poses.scaleY[entity]))) {
                throw new IllegalArgumentException("Wait for hierarchy and geometry publication.");
            }
        }
        var values = new ArrayList<Float>();
        var dims = world.getMapper(DimensionsComponent.class).getSafe(entity, null);
        if (dims != null) {
            values.add(dims.width);
            values.add(dims.height);
        }
        var obb = world.getMapper(OrientedBoundsComponent.class).getSafe(entity, null);
        if (obb != null) {
            var corners = new float[8];
            OrientedBoundsHelper.toCorners(obb, corners);
            for (float val : corners) {
                values.add(val);
            }
        }
        for (float value : values) {
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException("Non-finite group geometry.");
            }
        }
        return List.copyOf(values);
    }
}
