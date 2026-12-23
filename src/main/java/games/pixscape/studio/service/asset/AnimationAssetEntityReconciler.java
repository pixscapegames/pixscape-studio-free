package games.pixscape.studio.service.asset;

import com.artemis.Aspect;
import com.artemis.ComponentMapper;
import com.artemis.World;
import com.artemis.utils.IntBag;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.render.DirtyBits;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.spatial.ActorSpatialRectangleData;
import com.badlogic.gdx.utils.ObjectMap;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetMeta;

import java.util.Objects;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/**
 * Repairs missing clips while preserving each entity's playback speed.
 */
public final class AnimationAssetEntityReconciler {
    private AnimationAssetEntityReconciler() {
    }

    public static int reconcile(World world,
                                int editedAssetId,
                                AnimationAssetMeta editedAsset,
                                IntConsumer previewRefresh,
                                IntConsumer changeNotification) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(editedAsset, "editedAsset");

        ComponentMapper<AnimationComponent> animations =
                world.getMapper(AnimationComponent.class);
        ComponentMapper<AssetRefComponent> assetRefs =
                world.getMapper(AssetRefComponent.class);
        IntBag entities = world.getAspectSubscriptionManager()
                .get(Aspect.all(AnimationComponent.class, AssetRefComponent.class))
                .getEntities();
        int[] ids = entities.getData();
        int reconciled = 0;

        for (int i = 0; i < entities.size(); i++) {
            int entityId = ids[i];
            AssetRefComponent assetRef = assetRefs.get(entityId);
            AnimationComponent animation = animations.get(entityId);
            if (animation.animationAssetIds != null && animation.animationAssetIds.contains(editedAssetId)) {
                reconcileRectangles(world, entityId, editedAssetId, editedAsset);
            }
            if (assetRef.assetId != editedAssetId) {
                continue;
            }
            String renamed = animation.currentClip == null ? null : editedAsset.renamedClips.get(animation.currentClip);
            if (renamed != null) {
                animation.currentClip = renamed;
                if (previewRefresh != null) {
                    previewRefresh.accept(entityId);
                }
                if (changeNotification != null) {
                    changeNotification.accept(entityId);
                }
                reconciled++;
                continue;
            }
            if (reconcileEntity(world, entityId, animation, assetRef, editedAsset,
                    previewRefresh, changeNotification)) reconciled++;
        }
        return reconciled;
    }

    /** Cold edit. Preserve authored variants across simultaneous renames, including swaps. */
    private static void reconcileRectangles(World world, int entity, int asset, AnimationAssetMeta edited) {
        var representation = world.getMapper(SpatialRepresentationComponent.class).getSafe(entity, null);
        if (representation == null || representation.rectangles == null || edited.clips == null) {
            return;
        }
        var rectangles = representation.rectangles;
        var previous = rectangles.clips.get(asset);
        ObjectMap<String, ActorSpatialRectangleData> next = new ObjectMap<>();
        if (previous != null) {
            for (var entry : previous) {
                String name = edited.renamedClips.get(entry.key, entry.key);
                if (edited.clips.containsKey(name) && (!next.containsKey(name) || !name.equals(entry.key))) {
                    next.put(name, entry.value);
                }
            }
        }
        if (rectangles.referenceAssetId == asset) {
            String renamed = edited.renamedClips.get(rectangles.referenceClip, rectangles.referenceClip);
            if (next.containsKey(renamed) && previous != null
                    && next.get(renamed) == previous.get(rectangles.referenceClip)) {
                rectangles.referenceClip = renamed;
            } else {
                rectangles.referenceAssetId = -1;
                rectangles.referenceClip = null;
            }
        }
        if (next.size > 0) {
            rectangles.clips.put(asset, next);
        } else {
            rectangles.clips.remove(asset);
        }
    }

    /**
     * Checks active clip references after scene activation.
     */
    public static int reconcileAll(World world,
                                   IntFunction<AssetMeta> assetMetaLookup,
                                   IntConsumer previewRefresh,
                                   IntConsumer changeNotification) {
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(assetMetaLookup, "assetMetaLookup");

        ComponentMapper<AnimationComponent> animations =
                world.getMapper(AnimationComponent.class);
        ComponentMapper<AssetRefComponent> assetRefs =
                world.getMapper(AssetRefComponent.class);
        IntBag entities = world.getAspectSubscriptionManager()
                .get(Aspect.all(AnimationComponent.class, AssetRefComponent.class))
                .getEntities();
        int[] ids = entities.getData();
        int reconciled = 0;
        for (int i = 0; i < entities.size(); i++) {
            int entityId = ids[i];
            AssetRefComponent assetRef = assetRefs.get(entityId);
            AssetMeta rawMeta = assetMetaLookup.apply(assetRef.assetId);
            if (!(rawMeta instanceof AnimationAssetMeta animationMeta)) {
                throw new IllegalStateException(
                        "Active animation asset metadata is missing: " + assetRef.assetId);
            }
            if (reconcileEntity(world, entityId, animations.get(entityId), assetRef,
                    animationMeta, previewRefresh, changeNotification)) reconciled++;
        }
        return reconciled;
    }

    private static boolean reconcileEntity(World world,
                                           int entityId,
                                           AnimationComponent animation,
                                           AssetRefComponent assetRef,
                                           AnimationAssetMeta authored,
                                           IntConsumer previewRefresh,
                                           IntConsumer changeNotification) {
        if (animation.animationAssetIds == null
                || !animation.animationAssetIds.contains(assetRef.assetId)) {
            throw new IllegalStateException(
                    "Active animation asset is not owned by entity " + entityId + ": "
                            + assetRef.assetId);
        }

        if (animation.currentClip != null && authored.clips != null
                && authored.clips.get(animation.currentClip) != null) {
            return false;
        }

        String replacement = StudioAnimationAssets.initialClip(authored);
        if (replacement == null) {
            throw new IllegalArgumentException(
                    "Animation asset has no valid authored clip: " + authored.id());
        }
        animation.currentClip = replacement;
        animation.stateTime = 0f;
        animation.frame = -1;

        DirtyTrackerSystem dirty = world.getSystem(DirtyTrackerSystem.class);
        if (dirty != null) dirty.mark(entityId, DirtyBits.MATERIAL);
        if (previewRefresh != null) previewRefresh.accept(entityId);
        if (changeNotification != null) changeNotification.accept(entityId);
        return true;
    }
}
