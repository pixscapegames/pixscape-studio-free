package games.pixscape.studio.service.entitygraph;

import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntIntMap;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.GraphCreation;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService.Destination;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService.PreparedCreation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** One detached capture, one identity namespace, one history entry. Never reads the user clipboard. */
public final class SelectionDuplication {
    private SelectionDuplication() {}

    public interface Prepare {
        PreparedCreation prepare(EntityGraph graph, Map<Integer, Destination> destinations, float dx, float dy);
    }

    public record Result(IntArray originals, IntArray copies, IntArray created) {}

    public static final class Invalid extends IllegalArgumentException {
        private Invalid(String code) {
            super(code);
        }
    }

    public static String restriction(World world, int id) {
        if (TiledEntityRole.of(world, id) != TiledEntityRole.NONE
                || world.getMapper(TiledLayerComponent.class).has(id)) {
            return "TILED_UNSUPPORTED";
        }
        var meta = world.getMapper(EntityMetaComponent.class).getSafe(id, null);
        boolean allowed = meta != null && meta.kind != null && world.getMapper(TransformComponent.class).has(id)
                && world.getMapper(EntityIndexComponent.class).has(id)
                && !world.getMapper(PhysicsJointComponent.class).has(id) && switch (meta.kind) {
                    case SPRITE, ANIMATION, PARTICLE, POINT_LIGHT, CONE_LIGHT -> true;
                    case GAME_OBJECT -> world.getMapper(GameObjectComponent.class).has(id);
                    default -> false;
                };
        return allowed ? null : "UNSUPPORTED_TARGET";
    }

    private static int layer(SceneEditorContext context, int id) {
        var world = context.world();
        var layers = context.layerService();
        int layer = layers.getEffectiveLayerEntity(id);
        var registry = context.identityRegistry();
        if (layer < 0 || !layers.isLayerEntity(layer) || registry.getStableId(layer) <= 0
                || registry.findByStableId(registry.getStableId(layer)) != layer) {
            throw new Invalid("INCOMPATIBLE_LAYER");
        }
        int index = world.getMapper(LayerComponent.class).get(layer).layerIndex;
        if (layers.getLayerEntity(index) != layer || !world.getMapper(GameObjectMemberComponent.class).has(id)
                && world.getMapper(EntityIndexComponent.class).get(id).layerIndex != index) {
            throw new Invalid("INCOMPATIBLE_LAYER");
        }
        var flags = world.getMapper(LayerMetaComponent.class).getSafe(layer, null);
        if (flags != null && flags.locked) {
            throw new Invalid("LAYER_LOCKED");
        }
        return index;
    }

    /** Source order is Z then ECS draw order. Only collisions within copied siblings advance Z. */
    public record Order(int key, int layer, int parent, int z, long tie) {}

    public static Map<Integer, Destination> destinations(List<Order> order) {
        order.sort(Comparator.comparingInt(Order::layer).thenComparingInt(Order::parent)
                .thenComparingInt(Order::z).thenComparingLong(Order::tie));
        var targets = new HashMap<Integer, Destination>();
        Order previous = null;
        long z = 0;
        for (Order item : order) {
            z = previous != null && previous.layer == item.layer && previous.parent == item.parent
                    ? Math.max(item.z, z + 1) : item.z;
            if (z > Integer.MAX_VALUE || targets.put(item.key, new Destination(item.layer, (int) z)) != null) {
                throw new Invalid("INVALID_ORDER");
            }
            previous = item;
        }
        return targets;
    }

    public static Result apply(SceneEditorContext context, long revision, IntArray requested,
                               float dx, float dy, Prepare prepare) {
        var world = context.world();
        var history = context.historyManager();
        var registry = context.identityRegistry();
        if (!context.isActive() || context.documentType() != EditorDocumentType.SCENE || !history.isIdle()
                || history.getMutationRevision() != revision) {
            throw new Invalid("BUSY");
        }
        if (requested.size == 0 || requested.size > DuplicationLimits.MAX_TARGET_VISITS) {
            throw new Invalid("COPY_LIMIT");
        }
        var seen = new IntSet();
        for (int id : requested.toArray()) {
            if (!seen.add(id)) {
                throw new Invalid("DUPLICATE_TARGET");
            }
            if (id < 0 || registry.getStableId(id) <= 0 || registry.findByStableId(registry.getStableId(id)) != id) {
                throw new Invalid("INVALID_REFERENCE");
            }
        }
        var roots = new ClipboardSelectionNormalizer(world).normalize(requested);
        if (roots.size == 0 || roots.size > DuplicationLimits.MAX_COPIES) {
            throw new Invalid("COPY_LIMIT");
        }
        var retained = new IntSet();
        for (int id : roots.toArray()) {
            retained.add(id);
            if (world.getMapper(GameObjectMemberComponent.class).has(id)) {
                throw new Invalid("MEMBER_REQUIRES_ROOT");
            }
            var reason = restriction(world, id);
            if (reason != null) {
                throw new Invalid(reason);
            }
            layer(context, id);
            var pose = world.getMapper(TransformComponent.class).get(id);
            if (!Float.isFinite(pose.x + dx) || !Float.isFinite(pose.y + dy)) {
                throw new Invalid("INVALID_COORDINATES");
            }
        }
        var sourceKeys = new IntIntMap();
        var graph = new EntityGraphCaptureService(world).captureDuplicate(roots, sourceKeys);
        if (graph.size() > DuplicationLimits.MAX_CONTENT || graph.size() != sourceKeys.size) {
            throw new Invalid("COPY_LIMIT");
        }
        var order = new ArrayList<Order>();
        var entities = new IntIntMap();
        for (var entry : sourceKeys) {
            entities.put(entry.value, entry.key);
        }
        for (int id : requested.toArray()) {
            if (!sourceKeys.containsKey(id)) {
                throw new Invalid("INVALID_HIERARCHY");
            }
        }
        for (var entry : graph.entries()) {
            int key = entry.sourceEntityId();
            int id = entities.get(key, -1);
            if (id < 0) {
                throw new Invalid("INVALID_HIERARCHY");
            }
            var joint = world.getMapper(PhysicsJointComponent.class).getSafe(id, null);
            if (joint == null) {
                var reason = restriction(world, id);
                if (reason != null) {
                    throw new Invalid(reason);
                }
            }
            int owner = joint == null ? id : joint.aEid;
            var index = world.getMapper(EntityIndexComponent.class).getSafe(id, null);
            order.add(new Order(key, layer(context, owner), joint == null ? entry.parentSourceEntityId() : -2,
                    index == null ? 0 : index.zIndex, id));
        }
        if (history.exceedsForwardLimit(world, context.sceneMeta(), graph.activeLightCount())
                || history.requiresLegacyCreation(graph.activeLightCount())) {
            throw new Invalid("FORWARD_LIGHT_LIMIT");
        }
        var prepared = prepare.prepare(graph, destinations(order), dx, dy);
        var creation = new GraphCreation(context, 0, graph.size(), () -> prepared, result -> {
            if (result.createdRootIds().size != roots.size || result.sourceToCreated().size != graph.size()) {
                throw new IllegalStateException("Incomplete graph duplication.");
            }
        });
        var command = new AtomicCommand(roots.size == 1 ? "Duplicate entity" : "Duplicate selection",
                creation.steps(), creation);
        try {
            history.execute(command);
        } finally {
            if (history.undoHead() == command) {
                history.onRedoDiscard(creation::expireCopies);
            }
        }
        if (command.failure() != null) {
            throw command.failure();
        }
        if (history.undoHead() != command || history.getMutationRevision() != revision + 1) {
            throw new Invalid("NOT_APPLIED");
        }
        var originals = new IntArray();
        var copies = new IntArray();
        for (int id : requested.toArray()) {
            if (retained.contains(id)) {
                originals.add(id);
                copies.add(prepared.result().sourceToCreated().get(sourceKeys.get(id, -1), -1));
            }
        }
        return new Result(originals, copies, prepared.result().createdIds());
    }
}