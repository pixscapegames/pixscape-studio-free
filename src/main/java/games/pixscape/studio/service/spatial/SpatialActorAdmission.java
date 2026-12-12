package games.pixscape.studio.service.spatial;

import com.artemis.Aspect;
import com.artemis.World;
import com.artemis.utils.IntBag;
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntMap;
import com.badlogic.gdx.utils.IntIntMap;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.PixscapeIdentityComponent;
import games.pixscape.runtime.component.SurfaceLightingComponent;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.hierarchy.GameObjectCompositionState;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.service.SpatialScenePolicy;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.history.initializer.GenericEntityInitializer;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphEntry;
import games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations;

/** Cold editing admission. Dormant representations do not make spatial actors. */
public final class SpatialActorAdmission {
    private SpatialActorAdmission() {
    }

    public static String layerRejection(World world, int layer) {
        int actorLayer = SpatialScenePolicy.actorLayerIndex(world,
                world.getAspectSubscriptionManager().get(Aspect.all(LayerComponent.class)).getEntities());
        return layer >= 0 && layer == actorLayer ? null
                : "Spatial actors require the Spatial actor layer. Choose that layer before pasting or moving this object.";
    }

    public static int insertionLayer(World world, int layer, EditorDocumentType type) {
        if (type == EditorDocumentType.GAME_OBJECT) return -1;
        var layers = world.getAspectSubscriptionManager().get(Aspect.all(LayerComponent.class)).getEntities();
        for (int i = 0; i < layers.size(); i++) {
            int id = layers.get(i);
            if (world.getMapper(LayerComponent.class).get(id).layerIndex != layer) continue;
            var meta = world.getMapper(games.pixscape.studio.component.LayerMetaComponent.class).getSafe(id, null);
            if (meta != null && meta.locked) throw new IllegalArgumentException("The destination layer is locked.");
            return IdentityRegistry.boundTo(world).getStableId(id);
        }
        throw new IllegalArgumentException("The destination layer is missing.");
    }

    public static void requireLayer(World world, int layer) {
        String rejection = layerRejection(world, layer);
        if (rejection != null) {
            throw new IllegalArgumentException(rejection);
        }
    }

    public static void requireGraphDestination(World world, EntityGraph graph, int layer, EditorDocumentType documentType) {
        var owners = graphOwners(graph, -1);
        boolean spatial = false;
        for (var entry : graph.entries()) {
            int owner = owners.get(entry.sourceEntityId(), -1);
            requireCompatible(entry.initializer().lightingIncompatibility(owner), owner);
            spatial |= owner >= 0;
        }
        if (spatial && documentType != EditorDocumentType.GAME_OBJECT) {
            requireLayer(world, layer);
        }
    }

    /** Resolve the complete detached hierarchy. Source ID zero is valid. */
    public static IntIntMap graphOwners(EntityGraph graph, int inherited) {
        IntMap<EntityGraphEntry> entries = new IntMap<>();
        IntArray ids = new IntArray(graph.size());
        for (var entry : graph.entries()) {
            entries.put(entry.sourceEntityId(), entry);
            ids.add(entry.sourceEntityId());
        }
        return resolveOwners(ids, inherited, id -> entries.get(id).parentSourceEntityId(),
                id -> entries.get(id).initializer().hasFootprint());
    }

    /** Memoized parent walks also handle children serialized before their parents. */
    private static IntIntMap resolveOwners(IntArray ids, int inherited, IntUnaryOperator parent, IntPredicate own) {
        IntIntMap owners = new IntIntMap();
        IntArray path = new IntArray();
        for (int i = 0; i < ids.size; i++) {
            int id = ids.get(i);
            while (id >= 0 && !owners.containsKey(id)) {
                if (path.size >= ids.size) {
                    throw new IllegalArgumentException("Lighting hierarchy contains a cycle.");
                }
                path.add(id);
                id = parent.applyAsInt(id);
            }
            int owner = owners.get(id, inherited);
            while (!path.isEmpty()) {
                id = path.pop();
                owner = GameObjectCompositionState.resolveSpatialOwner(id, own.test(id), owner);
                owners.put(id, owner);
            }
        }
        return owners;
    }

    /** Cold save boundary. Validate the actual serialized set, including worlds without an editor registry. */
    public static void requireCurrentLighting(World world) {
        var registry = IdentityRegistry.boundTo(world);
        var entities = world.getAspectSubscriptionManager().get(Aspect.all()).getEntities();
        if (registry == null) {
            requireSceneLighting(world, entities);
            return;
        }
        IntArray indexed = new IntArray();
        registry.collectIndexedEntityIds(indexed);
        IntBag current = new IntBag();
        IntSet seen = new IntSet();
        for (int i = 0; i < entities.size(); i++) {
            if (seen.add(entities.get(i))) current.add(entities.get(i));
        }
        for (int i = 0; i < indexed.size; i++) {
            if (seen.add(indexed.get(i))) current.add(indexed.get(i));
        }
        requireSceneLighting(world, current);
    }

    public static void requireSceneLighting(World world, IntBag entities) {
        var surfaces = world.getMapper(SurfaceLightingComponent.class);
        var members = world.getMapper(GameObjectMemberComponent.class);
        var identities = world.getMapper(PixscapeIdentityComponent.class);
        var footprints = world.getMapper(SpatialFootprintComponent.class);
        IntIntMap index = new IntIntMap();
        IntArray ids = new IntArray(entities.size());
        boolean lighting = false;
        for (int i = 0; i < entities.size(); i++) {
            int id = entities.get(i);
            if (!world.getEntityManager().isActive(id)) {
                continue;
            }
            ids.add(id);
            lighting |= surfaces.has(id);
            var identity = identities.getSafe(id, null);
            if (identity != null && identity.stableId > 0) {
                index.put(identity.stableId, id);
            }
        }
        if (!lighting) {
            return;
        }
        var owners = resolveOwners(ids, -1, id -> {
            var member = members.getSafe(id, null);
            if (member == null) {
                return -1;
            }
            int parent = index.get(member.parentStableId, -1);
            if (parent < 0) {
                throw new IllegalArgumentException("Missing lighting parent #" + member.parentStableId);
            }
            return parent;
        }, footprints::has);
        for (int i = 0; i < ids.size; i++) {
            int id = ids.get(i);
            var surface = surfaces.getSafe(id, null);
            String error = surface == null ? null : surface.incompatibility(owners.get(id, -1));
            if (error != null) {
                var identity = identities.getSafe(id, null);
                throw new IllegalArgumentException("Invalid lighting on "
                        + (identity == null ? "entity " + id : identity.name + " #" + identity.stableId) + ". " + error);
            }
        }
    }

    public static void requireAssetDestination(World world, GameObjectAsset asset, int layer, EditorDocumentType documentType) {
        if (documentType == EditorDocumentType.GAME_OBJECT) {
            return;
        }
        for (var entity : asset.entities) {
            if (entity.spatialFootprint != null) {
                requireLayer(world, layer);
                return;
            }
        }
    }

    public static boolean hasFootprintOwner(World world, int entity) {
        return authoredOwner(world, entity) >= 0;
    }

    /** Command boundary. Includes pending authored links before the next Artemis publication. */
    public static int authoredOwner(World world, int entity) {
        var footprints = world.getMapper(SpatialFootprintComponent.class);
        var members = world.getMapper(GameObjectMemberComponent.class);
        var identities = IdentityRegistry.boundTo(world);
        IntSet visited = null;
        while (entity >= 0) {
            int owner = GameObjectCompositionState.resolveSpatialOwner(entity, footprints.has(entity), -1);
            var member = members.getSafe(entity, null);
            if (owner >= 0 || member == null) {
                return owner;
            }
            if (visited == null) {
                visited = new IntSet();
            }
            if (!visited.add(entity)) {
                throw new IllegalArgumentException("Game Object hierarchy contains a cycle.");
            }
            entity = identities == null ? -1 : identities.findByStableId(member.parentStableId);
            if (entity < 0) {
                throw new IllegalArgumentException("Game Object parent is unavailable.");
            }
        }
        return -1;
    }

    private static void requireCompatible(String error, int owner) {
        if (error != null) {
            throw new IllegalArgumentException(owner >= 0
                    ? "Ground lighting is incompatible with Spatial ownership. Change the affected images to Sprite first."
                    : error);
        }
    }

    /** Every descendant of the proposed actor has an owner, including nested actors. */
    public static void requireLightingSubtree(World world, int root, int owner, IntMap<IntArray> children) {
        if (owner < 0) {
            return;
        }
        requireLighting(world, IntArray.with(root, owner), children, false);
    }

    public static void requireRestoredOwners(World world, int[] owners) {
        var registry = IdentityRegistry.boundTo(world);
        var children = registry == null ? null
                : CurrentGameObjectRelations.collectCurrentChildrenByParentStableId(world, registry);
        IntArray pending = new IntArray();
        for (int root : owners) pending.add(root, root);
        requireLighting(world, pending, children, true);
    }

    private static void requireLighting(World world, IntArray pending, IntMap<IntArray> children, boolean overlap) {
        var surfaces = world.getMapper(SurfaceLightingComponent.class);
        var identities = world.getMapper(PixscapeIdentityComponent.class);
        var footprints = world.getMapper(SpatialFootprintComponent.class);
        IntSet visited = new IntSet();
        while (!pending.isEmpty()) {
            int inherited = pending.pop();
            int entity = pending.pop();
            int effective = GameObjectCompositionState.resolveSpatialOwner(entity, footprints.has(entity), inherited);
            if (!visited.add(entity)) {
                if (overlap) continue;
                throw new IllegalArgumentException("Game Object hierarchy contains a cycle.");
            }
            var surface = surfaces.getSafe(entity, null);
            if (surface != null) {
                requireCompatible(surface.incompatibility(effective), effective);
            }
            var identity = identities.getSafe(entity, null);
            var descendants = identity == null || children == null ? null : children.get(identity.stableId);
            if (descendants != null) {
                for (int i = 0; i < descendants.size; i++) {
                    pending.add(descendants.get(i), effective);
                }
            }
        }
    }

    public static void requireFootprintLighting(World world, int root) {
        var identities = IdentityRegistry.boundTo(world);
        var children = identities == null || !world.getMapper(GameObjectComponent.class).has(root)
                ? null : CurrentGameObjectRelations.collectCurrentChildrenByParentStableId(world, identities);
        requireLightingSubtree(world, root, root, children);
    }

    public static void requireChildLighting(World world, int parent,
            GenericEntityInitializer child) {
        // The detached child has no ECS ID yet. Zero is a valid candidate owner.
        int owner = GameObjectCompositionState.resolveSpatialOwner(0, child.hasFootprint(), authoredOwner(world, parent));
        requireCompatible(child.lightingIncompatibility(owner), owner);
    }

    /** Evaluate ownership after reparenting: the old parent's footprint is irrelevant. */
    public static void requireMoveDestination(World world, int root, int newParent, int layer,
                                             IntMap<IntArray> children) {
        requireMoveDestination(world, root, newParent, layer, children, EditorDocumentType.SCENE);
    }

    public static void requireMoveDestination(World world, int root, int newParent, int layer,
                                             IntMap<IntArray> children, EditorDocumentType documentType) {
        if (documentType == EditorDocumentType.GAME_OBJECT) {
            return;
        }
        if (hasFootprintOwner(world, newParent)) {
            requireLayer(world, layer);
            return;
        }
        IntArray pending = IntArray.with(root);
        IntSet visited = new IntSet();
        var identities = world.getMapper(PixscapeIdentityComponent.class);
        var footprints = world.getMapper(SpatialFootprintComponent.class);
        while (pending.size > 0) {
            int entity = pending.pop();
            if (!visited.add(entity)) {
                throw new IllegalArgumentException("Game Object hierarchy contains a cycle.");
            }
            if (footprints.has(entity)) {
                requireLayer(world, layer);
                return;
            }
            var identity = identities.getSafe(entity, null);
            var descendants = identity == null ? null : children.get(identity.stableId);
            if (descendants != null) {
                pending.addAll(descendants);
            }
        }
    }
}
