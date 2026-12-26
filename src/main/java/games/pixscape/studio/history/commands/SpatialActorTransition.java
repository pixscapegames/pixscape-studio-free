package games.pixscape.studio.history.commands;

import com.artemis.World;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.service.SpatialActorPose;
import games.pixscape.runtime.service.SpatialRepresentationAuthoring;
import games.pixscape.runtime.spatial.ActorSpatialRectangles;
import games.pixscape.runtime.spatial.SpatialActorGeometry;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.EditSpatialFootprintCommand.Snapshot;
import games.pixscape.studio.service.LayerService;
import games.pixscape.studio.service.SpatialActorShapeSupport;
import games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations;
import games.pixscape.studio.service.property.SpatialActorProperties;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

import java.util.HashMap;
import java.util.Map;

/** Value-only decision at an authoring boundary. No command, world or history binding is retained. */
public record SpatialActorTransition(Action action, int target, int layer, String source,
                                     Circle before, Circle after, Map<Integer, Effect> effects,
                                     Map<Integer, Dependency> dependencies) {
    public static final String USE_MAKE_OWN = "Inherited footprint. Use make_own.";

    public enum Action { ENABLE, MAKE_OWN, INHERIT, DISABLE }

    public static final class RootRequired extends IllegalArgumentException {
        public final int root;
        public final boolean override;

        RootRequired(int root, boolean override) {
            super("Remove Spatial only from the spatial composition root.");
            this.root = root;
            this.override = override;
        }
    }

    public record Circle(int owner, Snapshot local, float worldX, float worldY) {}
    public record Pivot(float x, float y, float projectedX, float projectedY) {}
    public record Effect(int ownerBefore, Snapshot removed, boolean convert, boolean initialize, Pivot before, Pivot after,
                         SpatialLightingTransaction.Representation initialized) {}
    public record Dependency(int entity, SpatialLightingTransaction.Node authored,
                             Float width, Float height, boolean visual, int owner) {}

    /** Bound variable-length data retained by clients, including inactive clips and custom surfaces. */
    public boolean withinBudget(long remaining) {
        return withinBudget(dependencies, effects, remaining);
    }

    static boolean withinBudget(Map<Integer, Dependency> dependencies, Map<Integer, Effect> effects, long remaining) {
        for (var dependency : dependencies.values()) {
            var node = dependency.authored;
            remaining -= node.storageCost();
            if (remaining < 0) {
                return false;
            }
        }
        for (var effect : effects.values()) {
            if (effect.initialized != null) {
                remaining -= effect.initialized.storageCost();
            }
        }
        return remaining >= 0;
    }

    public boolean changed() {
        return !effects.isEmpty();
    }

    public static SpatialActorTransition inspect(World world, LayerService layers, int id, Action action) {
        return inspect(world, layers, id, action, false);
    }

    /** The Inspector also allows explicit cleanup of a retained footprint outside the actor layer. */
    public static SpatialActorTransition inspectorRemoval(World world, LayerService layers, int id) {
        return inspect(world, layers, id, Action.DISABLE, true);
    }

    private static SpatialActorTransition inspect(World world, LayerService layers, int id, Action action,
                                                   boolean allowRetained) {
        var ids = IdentityRegistry.boundTo(world);
        int target = stable(world, ids, id);
        TiledEntityRole.requireActorCapability(world, id, "Footprint");
        int layer = CurrentGameObjectRelations.layerIndex(world, id);
        if (layers.documentType() != EditorDocumentType.GAME_OBJECT
                && layer != layers.getPublishedEffectiveLayerIndex(id)) {
            throw new IllegalStateException("Waiting for the layer to be published.");
        }
        if (!SpatialActorProperties.writable(world, layers, id)
                && !(allowRetained && !layers.admitsSpatialActor(id))) {
            throw new IllegalArgumentException("Choose an unlocked Spatial actor layer first.");
        }
        var dependencies = new HashMap<Integer, Dependency>();
        var entities = SpatialRepresentationInitialization.subtree(world, id);
        for (int i = 0; i < entities.size; i++) {
            capture(world, ids, dependencies, entities.get(i));
        }
        int parent = dependencies.get(target).authored.parent();
        int ancestor = parent > 0 ? SpatialActorAdmission.authoredOwner(world, ids.findByStableId(parent)) : -1;
        for (int key = parent; key > 0; key = dependencies.get(key).authored.parent()) {
            capture(world, ids, dependencies, ids.findByStableId(key));
        }
        if (ancestor != SpatialActorShapeSupport.ancestorOwner(world, id)) {
            throw new IllegalStateException("Waiting for footprint ownership to be published.");
        }
        var shapes = world.getMapper(SpatialFootprintComponent.class);
        boolean own = shapes.has(id);
        if (action == Action.DISABLE) {
            if (ancestor >= 0) {
                int root = ids.getStableId(ancestor);
                for (int key = root; key > 0; key = dependencies.get(key).authored.parent()) {
                    if (shapes.has(dependencies.get(key).entity)) {
                        root = key;
                    }
                }
                throw new RootRequired(root, own);
            }
            if (!own && dependencies.values().stream().anyMatch(dep -> dep.owner >= 0)) {
                throw new RootRequired(-1, false);
            }
            var effects = removals(world, ids, dependencies);
            Circle before = own ? circle(world, ids, id, shapes.get(id)) : null;
            return new SpatialActorTransition(action, target, layer, "none", before, null, effects,
                    Map.copyOf(dependencies));
        }
        if (action == Action.ENABLE && !own && ancestor >= 0) {
            throw new IllegalArgumentException(USE_MAKE_OWN);
        }
        if (action != Action.ENABLE && ancestor < 0) {
            throw new IllegalArgumentException("A spatial ancestor is required.");
        }
        int current = own ? id : ancestor;
        int future = action == Action.INHERIT ? ancestor : id;
        var before = current < 0 ? null : circle(world, ids, current, shapes.get(current));
        if (current == future) {
            return new SpatialActorTransition(action, target, layer, "existing", before, before,
                    Map.of(), Map.copyOf(dependencies));
        }

        SpatialFootprintComponent next;
        String source;
        if (action == Action.ENABLE) {
            next = createDefaultFootprint(world.getMapper(DimensionsComponent.class).getSafe(id, null),
                    world.getMapper(TransformComponent.class).get(id));
            source = next == null ? "component_default" : "dimensions";
            if (next == null) {
                next = new SpatialFootprintComponent();
            }
        } else if (action == Action.MAKE_OWN) {
            next = SetFootprintInheritanceCommand.convertedFootprint(world, ancestor, id);
            source = "converted_ancestor";
        } else {
            next = shapes.get(ancestor);
            source = "ancestor";
        }
        var after = circle(world, ids, future, next);
        if (action == Action.MAKE_OWN && (Math.abs(before.worldX - after.worldX) > .0001f
                || Math.abs(before.worldY - after.worldY) > .0001f)) {
            throw new IllegalArgumentException("The inherited circle cannot be represented precisely.");
        }
        var effects = new HashMap<Integer, Effect>();
        for (int i = 0; i < entities.size; i++) {
            int entity = entities.get(i);
            int key = ids.getStableId(entity);
            var dependency = dependencies.get(key);
            if (dependency.owner != current) {
                continue;
            }
            boolean conversion = SpatialLightingTransaction.conversionRequired(world, entity, current, future);
            var candidate = action == Action.ENABLE ? SpatialRepresentationAuthoring.prepare(world, entity) : null;
            var table = world.getMapper(SpatialRepresentationComponent.class).getSafe(entity, null);
            var stored = table == null ? null : table.rectangles;
            var oldPivot = current < 0 ? null : pivot(world, entity, dependency, stored, current);
            var newPivot = pivot(world, entity, dependency, candidate == null ? stored : candidate, future);
            effects.put(key, new Effect(before == null ? -1 : before.owner,
                    action == Action.INHERIT && key == target ? before.local : null,
                    conversion, candidate != null, oldPivot, newPivot,
                    candidate == null ? null : SpatialLightingTransaction.Representation.snapshot(candidate)));
        }
        return new SpatialActorTransition(action, target, layer, source, before, after,
                Map.copyOf(effects), Map.copyOf(dependencies));
    }

    static Map<Integer, Effect> removals(World world, IdentityRegistry ids, Map<Integer, Dependency> dependencies) {
        var effects = new HashMap<Integer, Effect>();
        var shapes = world.getMapper(SpatialFootprintComponent.class);
        for (var entry : dependencies.entrySet()) {
            var dep = entry.getValue();
            if (dep.owner >= 0) {
                int owner = stable(world, ids, dep.owner);
                if (!dependencies.containsKey(owner)) {
                    throw new IllegalStateException("Spatial owner outside the removal scope.");
                }
                var removed = Snapshot.capture(shapes.getSafe(dep.entity, null));
                effects.put(entry.getKey(), new Effect(owner, removed, false, false, null, null, null));
            }
        }
        return Map.copyOf(effects);
    }

    private static int stable(World world, IdentityRegistry ids, int entity) {
        if (entity < 0 || !world.getEntityManager().isActive(entity) || ids.getStableId(entity) <= 0
                || ids.findByStableId(ids.getStableId(entity)) != entity) {
            throw new IllegalArgumentException("Invalid object identity.");
        }
        return ids.getStableId(entity);
    }

    static void capture(World world, IdentityRegistry ids, Map<Integer, Dependency> values, int entity) {
        int key = stable(world, ids, entity);
        if (values.containsKey(key)) {
            throw new IllegalArgumentException("Invalid footprint ancestry.");
        }
        var node = SpatialLightingTransaction.read(world, entity);
        var hierarchy = world.getSystem(GameObjectHierarchySystem.class);
        int owner = SpatialActorAdmission.authoredOwner(world, entity);
        if (owner != SpatialActorShapeSupport.owner(world, entity)) {
            throw new IllegalStateException("Waiting for footprint ownership to be published.");
        }
        if (hierarchy != null) {
            var poses = hierarchy.worldTransforms();
            var topology = hierarchy.topologyForRemoval();
            int parent = node.parent() > 0 ? ids.findByStableId(node.parent()) : -1;
            var pose = GameObjectHierarchyCommandSupport.worldTransform(world, ids, entity);
            if (entity >= topology.getEntityCapacity() || topology.parentEntityId[entity] != parent
                    || !poses.isResolved(entity) || poses.x[entity] != pose.x || poses.y[entity] != pose.y
                    || poses.rotationRad[entity] != pose.rotationRad || poses.scaleX[entity] != pose.scaleX
                    || poses.scaleY[entity] != pose.scaleY) {
                throw new IllegalStateException("Waiting for the current hierarchy pose.");
            }
            for (int child = topology.firstChildEntityId[entity]; child >= 0; child = topology.nextSiblingEntityId[child]) {
                var member = world.getMapper(GameObjectMemberComponent.class).getSafe(child, null);
                if (member == null || member.parentStableId != key || !world.getEntityManager().isActive(child)
                        || ids.getStableId(child) <= 0 || ids.findByStableId(ids.getStableId(child)) != child) {
                    throw new IllegalStateException("Waiting for current child links.");
                }
            }
        }
        var size = world.getMapper(DimensionsComponent.class).getSafe(entity, null);
        values.put(key, new Dependency(entity, node, size == null ? null : size.width,
                size == null ? null : size.height, world.getMapper(TextureRegionComponent.class).has(entity), owner));
    }

    private static Circle circle(World world, IdentityRegistry ids, int owner, SpatialFootprintComponent shape) {
        shape.validate();
        var out = new SpatialActorGeometry.Footprint();
        var hierarchy = world.getSystem(GameObjectHierarchySystem.class);
        var pose = GameObjectHierarchyCommandSupport.worldTransform(world, ids, owner);
        if (!SpatialActorPose.resolve(owner, pose, shape, hierarchy == null ? null : hierarchy.worldTransforms(), out)
                || !finite(out.footX) || !finite(out.footY)) {
            throw new IllegalArgumentException("Footprint has no valid world circle.");
        }
        return new Circle(stable(world, ids, owner), Snapshot.capture(shape), out.footX, out.footY);
    }

    private static Pivot pivot(World world, int entity, Dependency dependency, ActorSpatialRectangles table, int owner) {
        if (!dependency.visual) {
            return null;
        }
        var rect = SpatialActorProperties.visual(world, entity, table);
        if (rect == null) {
            throw new IllegalArgumentException("The active spatial visual cannot be projected.");
        }
        var pose = GameObjectHierarchyCommandSupport.worldTransform(world, IdentityRegistry.boundTo(world), owner);
        float x = pose.x + rect.pivotX;
        float y = pose.y + rect.pivotY;
        if (!finite(x) || !finite(y)) {
            throw new IllegalArgumentException("The projected pivot must be finite.");
        }
        return new Pivot(rect.pivotX, rect.pivotY, x, y);
    }

    public boolean applied(SpatialActorTransition result) {
        if (result.changed() || !java.util.Objects.equals(after, result.before) || layer != result.layer) {
            return false;
        }
        return matches(dependencies, effects, target, after, result.dependencies);
    }

    static boolean matches(Map<Integer, Dependency> dependencies, Map<Integer, Effect> effects, int target,
                           Circle after, Map<Integer, Dependency> actual) {
        if (!dependencies.keySet().equals(actual.keySet())) {
            return false;
        }
        for (var entry : dependencies.entrySet()) {
            int key = entry.getKey();
            var value = entry.getValue();
            var effect = effects.get(key);
            var expected = value;
            if (effect != null) {
                var node = value.authored.withSpatial(after != null && target == after.owner ? after.local : null,
                        key == target || effect.removed != null,
                        effect.convert, effect.initialized);
                expected = new Dependency(value.entity, node, value.width, value.height, value.visual,
                        after == null ? -1 : dependencies.get(after.owner).entity);
            }
            if (!expected.equals(actual.get(key))) {
                return false;
            }
        }
        return true;
    }

    public boolean current(World world, LayerService layers) {
        try {
            return equals(inspect(world, layers, dependencies.get(target).entity, action));
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            return false;
        }
    }

    public Command command(World world, LayerService layers, HistoryManager history) {
        if (!changed() || !current(world, layers)) {
            throw new IllegalStateException("The footprint plan has changed.");
        }
        int id = dependencies.get(target).entity;
        if (action == Action.DISABLE) {
            return new RemoveSpatialSubtreeCommand(world, history.historyIds(), id);
        }
        if (action == Action.ENABLE) {
            var initial = new SpatialFootprintComponent();
            initial.localOffsetXPx = after.local.offsetX();
            initial.localOffsetYPx = after.local.offsetY();
            initial.altitude = after.local.altitude();
            initial.radiusPx = after.local.radius();
            return SpatialLightingTransaction.enable(world, history, id, initial, layers.documentType());
        }
        return new SetFootprintInheritanceCommand(world, history.historyIds(), id, action == Action.INHERIT,
                layers.documentType());
    }

    public static SpatialFootprintComponent createDefaultFootprint(
            DimensionsComponent dimensions,
            TransformComponent transform) {
        if (dimensions == null || transform == null
                || !finite(dimensions.width) || !finite(dimensions.height)
                || !finite(transform.originX) || !finite(transform.originY)
                || !finite(transform.scaleX) || !finite(transform.scaleY)) {
            return null;
        }

        float x0 = -transform.originX * transform.scaleX;
        float x1 = (dimensions.width - transform.originX) * transform.scaleX;
        float y0 = -transform.originY * transform.scaleY;
        float y1 = (dimensions.height - transform.originY) * transform.scaleY;
        if (!finite(x0) || !finite(x1) || !finite(y0) || !finite(y1)) {
            return null;
        }

        float minX = Math.min(x0, x1);
        float maxX = Math.max(x0, x1);
        float minY = Math.min(y0, y1);
        float visualWidthPx = maxX - minX;
        float diameterPx = visualWidthPx * 0.5f;
        float radiusPx = diameterPx * 0.5f;
        if (!finitePositive(visualWidthPx) || !finitePositive(radiusPx)) {
            return null;
        }
        float centerXPx = (minX + maxX) * 0.5f;
        float centerYPx = minY + radiusPx;
        if (!finite(centerXPx) || !finite(centerYPx)) {
            return null;
        }

        SpatialFootprintComponent shape = new SpatialFootprintComponent();
        shape.radiusPx = radiusPx;
        shape.localOffsetXPx = centerXPx;
        shape.localOffsetYPx = centerYPx;
        return shape;
    }

    private static boolean finitePositive(float value) {
        return finite(value) && value > 0f;
    }

    private static boolean finite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }
}
