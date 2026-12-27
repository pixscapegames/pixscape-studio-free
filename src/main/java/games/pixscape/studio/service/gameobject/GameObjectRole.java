package games.pixscape.studio.service.gameobject;

import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.TextureRegionComponent;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.hierarchy.GameObjectCompositionState;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.component.EntityMetaComponent;

/** Authored capabilities are independent of the editor's kind after promotion. */
public record GameObjectRole(String kind, String visual, boolean composition, boolean member, String source) {
    public static GameObjectRole of(World world, int id) {
        var meta = world.getMapper(EntityMetaComponent.class).getSafe(id, null);
        var group = world.getMapper(GameObjectComponent.class).getSafe(id, null);
        boolean composition = group != null && TiledEntityRole.of(world, id) == TiledEntityRole.NONE;
        String source = composition && group.sourceAssetId != null && !group.sourceAssetId.isBlank()
                ? group.sourceAssetId : null;
        return new GameObjectRole(meta == null || meta.kind == null ? "UNKNOWN" : meta.kind.name(),
                visual(world.getMapper(AnimationComponent.class).has(id), world.getMapper(PointLightComponent.class).has(id),
                        world.getMapper(ConeLightComponent.class).has(id), world.getMapper(TextureRegionComponent.class).has(id)),
                composition, world.getMapper(GameObjectMemberComponent.class).has(id), source);
    }

    static String visual(boolean animation, boolean point, boolean cone, boolean sprite) {
        return animation ? "ANIMATION" : point ? "POINT_LIGHT" : cone ? "CONE_LIGHT" : sprite ? "SPRITE" : "NONE";
    }

    /** Runtime publishes back-to-front. Items and explicit inspections present frontmost first. */
    public static IntArray children(GameObjectCompositionState state, int parent) {
        IntArray result = new IntArray();
        int child = state.orderedFirstChildEntityId[parent];
        while (child >= 0) {
            if (child >= state.getEntityCapacity() || result.size >= state.getEntityCapacity()) {
                throw new IllegalStateException("Invalid published child list.");
            }
            result.add(child);
            child = state.orderedNextSiblingEntityId[child];
        }
        result.reverse();
        return result;
    }
}
