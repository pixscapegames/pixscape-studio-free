package games.pixscape.studio.service.gameobject;

import games.pixscape.runtime.tiled.TiledEntityRole;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.utils.*;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.physics.*;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.component.spatial.SpatialShapesComponent;
import games.pixscape.runtime.helper.OrientedBoundsHelper;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.studio.helper.AuthoredGeometryTransform;
import games.pixscape.studio.helper.GameObjectGizmoGeometry;
import games.pixscape.studio.service.zorder.LayerLogicalOrderService;

/** Cold, read-only preparation shared by scene grouping and explicit asset publication. */
public final class GameObjectGrouping {
    private final World world;

    public GameObjectGrouping(World world) {
        this.world = world;
    }

    public IntArray normalizeSelection(IntArray selection) {
        IntArray requested = new IntArray(false, selection != null ? selection.size : 0);
        if (selection == null) {
            return requested;
        }
        IntSet requestedIds = new IntSet(selection.size);
        for (int i = 0; i < selection.size; i++) {
            int entityId = selection.get(i);
            if (requestedIds.add(entityId)) {
                requested.add(entityId);
            }
        }

        IdentityRegistry entityByStableId = IdentityRegistry.boundTo(world);
        IntArray effective = new IntArray(false, requested.size);
        ComponentMapper<GameObjectMemberComponent> members =
                world.getMapper(GameObjectMemberComponent.class);
        ComponentMapper<GameObjectComponent> gameObjects = world.getMapper(GameObjectComponent.class);
        for (int i = 0; i < requested.size; i++) {
            int entityId = requested.get(i);
            if (!hasSelectedGameObjectAncestor(entityId, requestedIds, entityByStableId,
                    members, gameObjects)) {
                effective.add(entityId);
            }
        }
        return effective;
    }

    private static boolean hasSelectedGameObjectAncestor(
            int entityId, IntSet selected, IdentityRegistry entityByStableId,
            ComponentMapper<GameObjectMemberComponent> members,
            ComponentMapper<GameObjectComponent> gameObjects) {
        GameObjectMemberComponent member = members.getSafe(entityId, null);
        IntSet visitedParents = new IntSet();
        while (member != null && visitedParents.add(member.parentStableId)) {
            int parent = entityByStableId.findByStableId(member.parentStableId);
            if (parent < 0) {
                return false;
            }
            if (selected.contains(parent) && gameObjects.has(parent)) {
                return true;
            }
            member = members.getSafe(parent, null);
        }
        return false;
    }

    public ConversionPlan prepareConversion(IntArray selection) {
        if (selection == null || selection.size == 0) {
            throw new IllegalArgumentException("Select one or more supported top-level entities.");
        }
        ComponentMapper<GameObjectMemberComponent> members = world.getMapper(GameObjectMemberComponent.class);
        ComponentMapper<EntityIndexComponent> indexes = world.getMapper(EntityIndexComponent.class);
        ComponentMapper<PixscapeIdentityComponent> identities = world.getMapper(PixscapeIdentityComponent.class);
        int layer = -1;
        IntSet selected = new IntSet(selection.size);
        for (int i = 0; i < selection.size; i++) {
            int entityId = selection.get(i);
            if (!selected.add(entityId)) {
                continue;
            }
            requireConvertibleTopLevel(entityId);
            if (members.has(entityId)) {
                throw new IllegalArgumentException("A Game Object member cannot be converted independently.");
            }
            EntityIndexComponent index = indexes.get(entityId);
            if (layer < 0) {
                layer = index.layerIndex;
            } else if (layer != index.layerIndex) {
                throw new IllegalArgumentException("Selected entities must belong to the same Layer.");
            }
            if (identities.get(entityId).stableId <= 0) {
                throw new IllegalArgumentException("Selected entity requires a positive stable identity.");
            }
        }
        LayerLogicalOrderService.LayerOrder order = new LayerLogicalOrderService(world).derive(layer);
        IntArray selectedTopToBottom = new IntArray(false, selected.size);
        int first = -1;
        int last = -1;
        for (int i = 0; i < order.items().size(); i++) {
            int entityId = order.items().get(i).entityId();
            if (selected.contains(entityId)) {
                if (first < 0) {
                    first = i;
                }
                last = i;
                selectedTopToBottom.add(entityId);
            }
        }
        if (selectedTopToBottom.size != selected.size) {
            throw new IllegalArgumentException("Selection contains a non-logical scene item.");
        }
        if (last - first + 1 != selectedTopToBottom.size) {
            throw new IllegalArgumentException(
                    "Selected entities must form one contiguous range in Layer order.");
        }
        IntArray conversionHierarchy = collectConversionHierarchy(selectedTopToBottom);
        var joints = requireInternalJointClosure(toLocalIds(conversionHierarchy));
        requireConvertiblePhysicsHierarchy(conversionHierarchy);
        Bounds bounds = computeBounds(selectedTopToBottom);
        return new ConversionPlan(order, selectedTopToBottom, bounds.minX, bounds.minY,
                (bounds.maxX - bounds.minX) * .5f, (bounds.maxY - bounds.minY) * .5f,
                conversionHierarchy, joints);
    }

    IntArray collectConversionHierarchy(IntArray top) {
        var ids = IdentityRegistry.boundTo(world);
        var children = ids == null ? standaloneMembers() : games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations
                .collectCurrentChildrenByParentStableId(world, ids);
        var result = new IntArray(top);
        var seen = new IntSet();
        for (int i = 0; i < result.size; i++) {
            int entity = result.get(i);
            int key = world.getMapper(PixscapeIdentityComponent.class).get(entity).stableId;
            if (key <= 0 || ids != null && ids.findByStableId(key) != entity || !seen.add(key)) {
                throw new IllegalArgumentException("Invalid hierarchy identity or cycle.");
            }
            requireSupported(entity);
            var nested = children.get(key);
            if (nested != null) {
                result.addAll(nested);
            }
        }
        return result;
    }

    // Standalone asset export can run without a scene registry.
    private IntMap<IntArray> standaloneMembers() {
        var result = new IntMap<IntArray>();
        var entities = world.getAspectSubscriptionManager()
                .get(com.artemis.Aspect.all(GameObjectMemberComponent.class)).getEntities();
        for (int i = 0; i < entities.size(); i++) {
            int id = entities.get(i);
            int parent = world.getMapper(GameObjectMemberComponent.class).get(id).parentStableId;
            if (!result.containsKey(parent)) {
                result.put(parent, new IntArray());
            }
            result.get(parent).add(id);
        }
        return result;
    }

    void requireConvertibleTopLevel(int entityId) {
        if (entityId < 0 || !world.getEntityManager().isActive(entityId)
                || world.getMapper(LayerComponent.class).has(entityId)
                || !world.getMapper(EntityIndexComponent.class).has(entityId)
                || !world.getMapper(TransformComponent.class).has(entityId)
                || !world.getMapper(PixscapeIdentityComponent.class).has(entityId)) {
            throw new IllegalArgumentException("Selection contains a non-authorable scene entity.");
        }
        requireSupported(entityId);
    }

    private Bounds computeBounds(IntArray selectedTopToBottom) {
        Bounds bounds = new Bounds();
        GameObjectGizmoGeometry gizmo = new GameObjectGizmoGeometry(world);
        float[] corners = new float[8];
        for (int i = 0; i < selectedTopToBottom.size; i++) {
            int entityId = selectedTopToBottom.get(i);
            boolean wrote = world.getMapper(GameObjectComponent.class).has(entityId)
                    && gizmo.writeWorldCorners(entityId, 0f, corners);
            if (!wrote) {
                wrote = writeEntityBounds(entityId, corners);
            }
            if (wrote) {
                bounds.include(corners);
            } else {
                TransformComponent transform = world.getMapper(TransformComponent.class).get(entityId);
                bounds.include(transform.x, transform.y);
            }
        }
        if (!bounds.found) {
            throw new IllegalArgumentException("Selection has no authored bounds.");
        }
        return bounds;
    }

    private boolean writeEntityBounds(int entityId, float[] out) {
        OrientedBoundsComponent bounds = world.getMapper(OrientedBoundsComponent.class).getSafe(entityId, null);
        if (bounds != null) {
            OrientedBoundsHelper.toCorners(bounds, out);
            return true;
        }
        DimensionsComponent dimensions = world.getMapper(DimensionsComponent.class).getSafe(entityId, null);
        TransformComponent transform = world.getMapper(TransformComponent.class).getSafe(entityId, null);
        if (dimensions == null || transform == null) {
            return false;
        }
        out[0] = AuthoredGeometryTransform.worldX(transform, 0f, 0f);
        out[1] = AuthoredGeometryTransform.worldY(transform, 0f, 0f);
        out[2] = AuthoredGeometryTransform.worldX(transform, dimensions.width, 0f);
        out[3] = AuthoredGeometryTransform.worldY(transform, dimensions.width, 0f);
        out[4] = AuthoredGeometryTransform.worldX(transform, dimensions.width, dimensions.height);
        out[5] = AuthoredGeometryTransform.worldY(transform, dimensions.width, dimensions.height);
        out[6] = AuthoredGeometryTransform.worldX(transform, 0f, dimensions.height);
        out[7] = AuthoredGeometryTransform.worldY(transform, 0f, dimensions.height);
        return true;
    }

    public record ConversionPlan(LayerLogicalOrderService.LayerOrder order, IntArray selectedTopToBottom,
                                  float rootX, float rootY, float rootOriginX, float rootOriginY,
                                  IntArray hierarchy, IntArray joints) {
    }

    private static final class Bounds {
        private float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY;
        private float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
        private boolean found;

        private void include(float x, float y) {
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            maxX = Math.max(maxX, x);
            maxY = Math.max(maxY, y);
            found = true;
        }

        private void include(float[] corners) {
            for (int i = 0; i < 8; i += 2) {
                include(corners[i], corners[i + 1]);
            }
        }
    }

    void requireSupported(int entityId) {
        if (TiledEntityRole.of(world, entityId)
                != TiledEntityRole.NONE) {
            throw unsupported(entityId, "Tiled maps and layers");
        }
        if (world.getMapper(ParticleEmitterComponent.class).has(entityId)) {
            throw unsupported(entityId, "ParticleEmitter");
        }
        if (world.getMapper(PhysicsJointComponent.class).has(entityId)) {
            throw unsupported(entityId, "Physics joints");
        }
        requireNoSpatialLinkedPhysicsShapes(entityId);
        if (world.getMapper(SpatialBlocksComponent.class).has(entityId)
                || world.getMapper(SpatialShapesComponent.class).has(entityId)) {
            throw unsupported(entityId, "Scene-local Spatial structures");
        }
    }

    /** Classifies joints relative to this publication, leaving the source Scene untouched. */
    IntArray requireInternalJointClosure(IntMap<Integer> capturedEntityToLocal) {
        IntSet captured = new IntSet(capturedEntityToLocal.size);
        for (IntMap.Entry<Integer> entry : capturedEntityToLocal) {
            captured.add(entry.key);
        }
        return games.pixscape.studio.service.entitygraph.CompositionJointScope.classify(world, captured);
    }

    static IntMap<Integer> toLocalIds(IntArray entities) {
        IntMap<Integer> result = new IntMap<Integer>(entities.size);
        for (int i = 0; i < entities.size; i++) {
            result.put(entities.get(i), i + 1);
        }
        return result;
    }

    private void requireNoSpatialLinkedPhysicsShapes(int entityId) {
        PhysicsShapesComponent shapes = world.getMapper(PhysicsShapesComponent.class)
                .getSafe(entityId, null);
        if (shapes == null || shapes.shapes == null) {
            return;
        }
        for (int i = 0; i < shapes.shapes.size; i++) {
            PhysicsShapeData shape = shapes.shapes.get(i);
            if (shape != null && shape.spatialBlockId > 0) {
                throw new IllegalArgumentException(
                        "A group cannot contain Physics shapes linked to scene volumes.");
            }
        }
    }

    void requireConvertiblePhysicsHierarchy(IntArray hierarchy) {
        IntMap<Integer> entityByStableId = new IntMap<Integer>(hierarchy.size);
        ComponentMapper<PixscapeIdentityComponent> identities =
                world.getMapper(PixscapeIdentityComponent.class);
        ComponentMapper<GameObjectMemberComponent> members =
                world.getMapper(GameObjectMemberComponent.class);
        ComponentMapper<TransformComponent> transforms =
                world.getMapper(TransformComponent.class);
        for (int i = 0; i < hierarchy.size; i++) {
            int entityId = hierarchy.get(i);
            PixscapeIdentityComponent identity = identities.getSafe(entityId, null);
            if (identity == null || identity.stableId <= 0) {
                throw new IllegalArgumentException("Game Object hierarchy has malformed identity data.");
            }
            entityByStableId.put(identity.stableId, entityId);
        }
        for (int i = 0; i < hierarchy.size; i++) {
            int entityId = hierarchy.get(i);
            if (!world.getMapper(PhysicsBodyComponent.class).has(entityId)) {
                continue;
            }
            GameObjectMemberComponent member = members.getSafe(entityId, null);
            while (member != null) {
                Integer parentEntityId = entityByStableId.get(member.parentStableId);
                TransformComponent parent = parentEntityId != null
                        ? transforms.getSafe(parentEntityId, null) : null;
                if (parent == null || Float.compare(parent.scaleX, 1f) != 0
                        || Float.compare(parent.scaleY, 1f) != 0) {
                    throw new IllegalArgumentException(
                            "Physics in a Game Object hierarchy requires every ancestor scale to be (1,1).");
                }
                member = members.getSafe(parentEntityId, null);
            }
        }
    }

    private static IllegalArgumentException unsupported(int entityId, String domain) {
        return new IllegalArgumentException("Game Object entity " + entityId
                + " uses unsupported component domain " + domain + ".");
    }
}
