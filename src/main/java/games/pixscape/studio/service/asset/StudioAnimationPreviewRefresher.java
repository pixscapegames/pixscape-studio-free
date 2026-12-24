package games.pixscape.studio.service.asset;

import games.pixscape.runtime.service.TextureRegistry;
import com.artemis.ComponentMapper;
import com.artemis.World;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.system.AnimationSystem;
import games.pixscape.runtime.render.DynamicEntityRenderState;
import games.pixscape.runtime.render.SortKey64;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AnimationClipMeta;
import games.pixscape.studio.asset.AssetMeta;

import java.util.Objects;
import java.util.function.IntFunction;

/**
 * Applies the selected clip's first frame for immediate editor feedback.
 */
public final class StudioAnimationPreviewRefresher {
    private final DynamicEntityRenderState state;
    private final StudioAssetVisualResolver visualResolver;
    private IntFunction<AssetMeta> assetMetaLookup;
    private World world;

    public StudioAnimationPreviewRefresher(DynamicEntityRenderState state,
                                           StudioAssetVisualResolver visualResolver,
                                           IntFunction<AssetMeta> assetMetaLookup) {
        this.state = Objects.requireNonNull(state, "state");
        this.visualResolver = Objects.requireNonNull(visualResolver, "visualResolver");
        this.assetMetaLookup = Objects.requireNonNull(assetMetaLookup, "assetMetaLookup");
    }

    public void bindWorld(World world) {
        this.world = Objects.requireNonNull(world, "world");
    }

    public void setAssetMetaLookup(IntFunction<AssetMeta> assetMetaLookup) {
        this.assetMetaLookup = Objects.requireNonNull(assetMetaLookup, "assetMetaLookup");
    }

    /** Always use the current publication, including after a catalog replacement. */
    public AssetMeta assetMeta(int id) {
        return assetMetaLookup.apply(id);
    }

    public void refreshSelectedFrame(int entityId) {
        if (world == null || entityId < 0 || !world.getEntityManager().isActive(entityId)) return;
        ComponentMapper<AnimationComponent> mAnimation = world.getMapper(AnimationComponent.class);
        ComponentMapper<AssetRefComponent> mAssetRef = world.getMapper(AssetRefComponent.class);
        AnimationComponent animation = mAnimation.getSafe(entityId, null);
        AssetRefComponent assetRef = mAssetRef.getSafe(entityId, null);
        if (animation == null || assetRef == null) return;

        AssetMeta rawMeta = assetMetaLookup.apply(assetRef.assetId);
        if (!(rawMeta instanceof AnimationAssetMeta meta) || meta.clips == null) return;
        AnimationClipMeta clip = meta.clips.get(animation.currentClip);
        if (clip == null) return;

        int frameIndex = animation.frame >= 0 ? animation.frame : clip.start;
        StudioAssetVisual visual = visualResolver.resolveFrame(
                assetRef.assetId, assetRef.atlasTag, frameIndex);
        if (visual == null) return;
        animation.frame = visual.frameIndex();
        applyFrame(world, entityId, clip, visual, state, assetRef.atlasTag);
    }

    public static void applyFrame(World world,
                                  int entityId,
                                  AnimationClipMeta clip,
                                  StudioAssetVisual visual,
                                  DynamicEntityRenderState state,
                                  String atlasTag) {
        ComponentMapper<TextureRegionComponent> mTextureRegion =
                world.getMapper(TextureRegionComponent.class);
        ComponentMapper<RenderMaterialComponent> mMaterial =
                world.getMapper(RenderMaterialComponent.class);
        TextureRegionComponent textureRegion = mTextureRegion.getSafe(entityId, null);
        RenderMaterialComponent material = mMaterial.getSafe(entityId, null);
        if (textureRegion == null || material == null) return;

        AnimationComponent animation = world.getMapper(AnimationComponent.class).getSafe(entityId, null);
        if (animation == null) {
            return;
        }
        boolean changed = AnimationSystem.publish(entityId, animation, textureRegion, material,
                world.getSystem(DirtyTrackerSystem.class), visual.frame, visual.pixelWidth(), visual.pixelHeight(),
                visual.u1(), visual.v1(), visual.u2(), visual.v2(), visual.textureHandle(),
                clip.anchorX, clip.anchorY, clip.flipX, false);
        material.debugAtlasTag = atlasTag;
        if (changed && world.getSystem(games.pixscape.runtime.system.RenderSpriteSyncSystem.class) == null) {
            applyFrameToDynamicState(state, entityId, material, material.textureHandle,
                    textureRegion.u1, textureRegion.v1, textureRegion.u2, textureRegion.v2);
        }
    }

    private static void applyFrameToDynamicState(DynamicEntityRenderState state,
                                                 int entityId,
                                                 RenderMaterialComponent material,
                                                 int textureHandle,
                                                 float u1,
                                                 float v1,
                                                 float u2,
                                                 float v2) {
        if (state == null) return;
        int renderSlot = state.renderSlotForEntity(entityId);
        if (renderSlot == DynamicEntityRenderState.NO_SLOT) return;
        state.textureHandle[renderSlot] = textureHandle;
        state.u1[renderSlot] = u1;
        state.v1[renderSlot] = v1;
        state.u2[renderSlot] = u2;
        state.v2[renderSlot] = v2;

        // A frame-only preview preserves the published composition order. A member
        // may still serialize a historical layer and a parent-relative Z index.
        int layerIndex = state.layerIndex[renderSlot];
        int z = state.z[renderSlot];
        TextureRegistry.checkHandleRange(state.textureHandle[renderSlot]);
        state.sortKey[renderSlot] = SortKey64.packLocalForBlend(
                material.getShaderIdx(), material.getBlendModeId(),
                layerIndex, z, state.runtimeOrder[renderSlot]);
    }
}
