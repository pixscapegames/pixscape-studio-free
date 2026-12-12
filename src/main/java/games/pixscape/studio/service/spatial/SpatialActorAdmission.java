package games.pixscape.studio.service.spatial;

import com.artemis.Aspect;
import com.artemis.World;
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

    public static void requireLayer(World world, int layer) {
        String rejection = layerRejection(world, layer);
        if (rejection != null) {
            throw new IllegalArgumentException(rejection);
        }
    }

    public static void requireGraphDestination(World world, EntityGraph graph, int layer, EditorDocumentType documentType) {
        // Clipboard IDs may include zero. Resolve each path once, regardless of entry order.
        IntMap<EntityGraphEntry> entries = new IntMap<>();
        IntIntMap owners = new IntIntMap();
        IntArray path = new IntArray();
        boolean spatial = false;
        for (var entry : graph.entries()) {
            entries.put(entry.sourceEntityId(), entry);
        }
        for (var entry : graph.entries()) {
            int id = entry.sourceEntityId();
            while (id >= 0 && !owners.containsKey(id)) {
                if (path.size >= graph.size()) {
                    throw new IllegalArgumentException("Clipboard hierarchy contains a cycle.");
                }
                path.add(id);
                id = entries.get(id).parentSourceEntityId();
            }
            int owner = owners.get(id, -1);
            while (!path.isEmpty()) {
                id = path.pop();
                var initializer = entries.get(id).initializer();
                owner = GameObjectCompositionState.resolveSpatialOwner(id, initializer.hasFootprint(), owner);
                requireCompatible(initializer.lightingIncompatibility(owner), owner);
                owners.put(id, owner);
                spatial |= owner >= 0;
            }
        }
        if (spatial && documentType != EditorDocumentType.GAME_OBJECT) {
            requireLayer(world, layer);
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
        var surfaces = world.getMapper(SurfaceLightingComponent.class);
        var identities = world.getMapper(PixscapeIdentityComponent.class);
        var footprints = world.getMapper(SpatialFootprintComponent.class);
        IntArray pending = IntArray.with(root, owner);
        IntSet visited = new IntSet();
        while (!pending.isEmpty()) {
            int inherited = pending.pop();
            int entity = pending.pop();
            int effective = GameObjectCompositionState.resolveSpatialOwner(entity, footprints.has(entity), inherited);
            if (!visited.add(entity)) {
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
