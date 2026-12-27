package games.pixscape.studio.history.commands;

import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.hierarchy.GameObjectTransformMath;
import games.pixscape.runtime.service.SpatialRepresentationAuthoring;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.history.commands.ItemMovePreparation.Change;
import games.pixscape.studio.history.commands.ItemMovePreparation.Current;
import games.pixscape.studio.history.commands.ItemMovePreparation.Order;
import games.pixscape.studio.history.commands.ItemMovePreparation.Pose;
import games.pixscape.studio.history.commands.ItemMovePreparation.Prepared;
import games.pixscape.studio.history.commands.SpatialLightingTransaction.Node;
import games.pixscape.studio.history.commands.SpatialLightingTransaction.Representation;
import games.pixscape.studio.service.property.LayerPropertyService;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Final Items drop. The live preparation belongs to this Studio turn only. */
public final class ItemMove {
    private final Prepared prepared;
    private final Projection projection;

    private ItemMove(Prepared prepared, Projection projection) {
        this.prepared = prepared;
        this.projection = projection;
    }

    private static boolean inherits(Prepared move) {
        int parent = move.destination.parentStableId();
        return parent != 0 && SpatialActorAdmission.hasFootprintOwner(move.world,
                move.owner.context().identityRegistry().findByStableId(parent));
    }

    /** Called only on release or confirmation. A command may reserve history bindings. */
    public static Command finish(Prepared move) {
        if (inherits(move)) {
            return SpatialLightingTransaction.move(move);
        }
        return move.command();
    }

    public Projection projection() {
        return projection;
    }

    public Command command() {
        return finish(prepared);
    }

    public record Dependency(int entity, long binding, int layer, int owner, Pose worldPose, Node authored,
                             boolean body, String provenance) {
        public int z() {
            return authored.z();
        }
    }

    public record Layer(int entity, long binding, int index, boolean spatial, LayerPropertyService.State values) {}

    public record Effect(int owner, boolean convert, Representation initialized) {
        public boolean initializes() {
            return initialized != null;
        }
    }

    /** The only data retained between preview, acceptance and verified undo. */
    public record Projection(List<Integer> roots, List<Change> changes, List<Order> orders,
                             Map<Integer, Dependency> dependencies, Map<Integer, Layer> layers,
                             Map<Integer, Effect> branch, int destinationLayer, int parent, int rank) {
        public ItemMovePreparation.State state(int id) {
            var node = dependencies.get(id).authored;
            return new ItemMovePreparation.State(id, node.parent(), node.layer(), node.z(), node.pose(), node.group());
        }

        public boolean withinBudget(long remaining) {
            for (var entry : dependencies.values()) {
                remaining -= entry.authored.storageCost();
                if (entry.provenance != null) {
                    remaining -= entry.provenance.length();
                }
            }
            for (var effect : branch.values()) {
                if (effect.initializes()) {
                    remaining -= effect.initialized.storageCost();
                }
            }
            for (var layer : layers.values()) {
                if (layer.values != null) {
                    remaining -= layer.values.name().length() + layer.values.description().length();
                }
            }
            return remaining >= 0;
        }

        /** Check authored links before publication, not the last rendered composition. */
        public boolean matches(SceneEditorDocument document, boolean applied) {
            try {
                var current = new Current(document, true);
                for (var layer : layers.entrySet()) {
                    if (!layer.getValue().equals(readLayer(document, current, layer.getKey()))) {
                        return false;
                    }
                }
                for (var order : orders) {
                    if (!current.order(order.group()).equals(applied ? order.after() : order.before())) {
                        return false;
                    }
                }
                var byId = new HashMap<Integer, Change>();
                if (applied) {
                    for (var change : changes) {
                        byId.put(change.before().stableId(), change);
                    }
                }
                var subtree = new java.util.HashSet<Integer>();
                for (int root : roots) {
                    current.collectSubtree(root, subtree);
                }
                if (!subtree.equals(branch.keySet())) {
                    return false;
                }
                for (var entry : dependencies.entrySet()) {
                    int key = entry.getKey();
                    var old = entry.getValue();
                    var now = read(document, current, key);
                    var effect = applied ? branch.get(key) : null;
                    var expected = old.authored;
                    if (effect != null) {
                        expected = expected.withSpatial(null, false, effect.convert, effect.initialized);
                    }
                    var change = byId.get(key);
                    if (change != null) {
                        expected = expected.moved(change.after());
                    }
                    if (!expected.equals(now.authored) || old.entity != now.entity
                            || old.binding > 0 && old.binding != now.binding
                            || old.body != now.body || !java.util.Objects.equals(old.provenance, now.provenance)
                            || now.layer != (effect == null ? old.layer : destinationLayer)
                            || now.owner != (effect == null ? old.owner : effect.owner)
                            || !old.worldPose.closeTo(now.worldPose)) {
                        return false;
                    }
                }
                return true;
            } catch (IllegalArgumentException | IllegalStateException stale) {
                return false;
            }
        }
    }

    static Layer readLayer(SceneEditorDocument document, Current current, int key) {
        var ctx = document.context();
        int id = current.ids.findByStableId(key);
        var properties = ctx.layerProperties();
        var layer = current.world.getMapper(LayerComponent.class).get(id);
        return new Layer(id, ctx.historyManager().historyIds().historyIdOfEntity(id),
                current.requireLayer(key).index(), layer.spatialEnabled, properties.read(properties.target(id)));
    }

    static Dependency read(SceneEditorDocument document, Current current, int key) {
        var world = current.world;
        int id = current.entity(key);
        int owner = SpatialActorAdmission.authoredOwner(world, id);
        var group = world.getMapper(GameObjectComponent.class).getSafe(id, null);
        var pose = Pose.read(GameObjectHierarchyCommandSupport.worldTransform(world, current.ids, id));
        String source = group == null ? null : group.sourceAssetId;
        return new Dependency(id, document.context().historyManager().historyIds().historyIdOfEntity(id),
                current.layerOf(key), owner < 0 ? 0 : current.ids.getStableId(owner), pose,
                SpatialLightingTransaction.read(world, id), world.getMapper(PhysicsBodyComponent.class).has(id),
                source == null || source.isEmpty() ? null : source);
    }

    /** Explicit ordinary scene gesture, including the same deferred lighting decision as Items. */
    public static ItemMove prepare(SceneEditorDocument document, List<Integer> sources, int layer, int parent,
                                   int anchor, boolean after) {
        if (document.isClosed() || !document.context().isInitialized() || (layer == 0) == (parent == 0)) {
            throw new IllegalArgumentException("An open scene and one destination are required.");
        }
        if (sources.isEmpty() || Set.copyOf(sources).size() != sources.size()) {
            throw new IllegalArgumentException("Expected distinct source items.");
        }
        var current = new Current(document, true);
        if (parent != 0) {
            requireOrdinary(current, parent);
            layer = current.layerOf(parent);
        }
        var destination = new ItemMovePreparation.Destination(document, layer, parent, 0);
        var move = ItemMovePreparation.prepare(document, current, sources, destination, anchor, after);
        boolean inherit = inherits(move);
        var dependencies = new LinkedHashMap<Integer, Dependency>();
        var layers = new HashMap<Integer, Layer>();
        var branch = new LinkedHashMap<Integer, Effect>();
        for (var target : move.layers) {
            layers.put(target.stableId(), readLayer(document, current, target.stableId()));
        }
        for (var guard : move.guards) {
            dependencies.put(guard.stableId(), read(document, current, guard.stableId()));
        }
        int inherited = inherit ? dependencies.get(parent).owner : 0;
        var projected = new HashMap<Integer, TransformComponent>();
        var depths = new HashMap<Integer, Integer>();
        var updated = new HashMap<Integer, ItemMovePreparation.State>();
        for (var change : move.changes) {
            updated.put(change.after().stableId(), change.after());
        }
        if (parent != 0) {
            int depth = 0;
            for (int id = parent; id != 0; id = current.states.get(id).parentStableId()) {
                depth++;
            }
            depths.put(parent, depth);
            projected.put(parent, dependencies.get(parent).worldPose.component());
        }
        Set<Integer> roots = Set.copyOf(move.sources);
        for (int key : current.readingOrder) {
            if (!move.subtreeIds.contains(key)) {
                continue;
            }
            requireOrdinary(current, key);
            var node = dependencies.get(key);
            var state = updated.getOrDefault(key, current.states.get(key));
            int target = state.parentStableId();
            int depth = target == 0 ? 1 : depths.get(target) + 1;
            var pose = target == 0 ? state.pose().component() : GameObjectTransformMath.localToWorld(
                    projected.get(target), state.pose().component(), state.composition(), new TransformComponent());
            if (depth > 1024 || !node.worldPose.closeTo(Pose.read(pose))) {
                throw new IllegalArgumentException("The branch exceeds the depth or world pose limit.");
            }
            projected.put(key, pose);
            depths.put(key, depth);
            int next = roots.contains(key) ? inherited : branch.get(node.authored.parent()).owner;
            if (node.owner == key) {
                next = key;
            }
            boolean convert = !move.isNoop() && SpatialLightingTransaction.conversionRequired(current.world, node.entity,
                    current.ids.findByStableId(node.owner), current.ids.findByStableId(next));
            Representation initialized = null;
            if (inherit && !move.isNoop()) {
                var value = SpatialRepresentationAuthoring.prepare(current.world, node.entity);
                if (value != null) {
                    var candidate = Representation.snapshot(value);
                    if (!candidate.equals(node.authored.represented())) {
                        initialized = candidate;
                    }
                }
            }
            branch.put(key, new Effect(next, convert, initialized));
        }
        var projection = new Projection(move.sources, move.changes, move.orders, Map.copyOf(dependencies),
                Map.copyOf(layers), Map.copyOf(branch), layer, parent, move.destination.insertionIndex());
        return new ItemMove(move, projection);
    }

    private static void requireOrdinary(Current current, int key) {
        int id = current.entity(key);
        if (TiledEntityRole.of(current.world, id) != TiledEntityRole.NONE) {
            throw new IllegalArgumentException("A Tiled structure cannot be moved here.");
        }
        GameObjectHierarchyCommandSupport.requireSupportedMember(current.world, id);
    }
}
