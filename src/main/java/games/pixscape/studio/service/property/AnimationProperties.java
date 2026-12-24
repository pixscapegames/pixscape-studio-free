package games.pixscape.studio.service.property;

import com.artemis.World;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetDisplayInfo;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.commands.EditAnimationCommand;
import games.pixscape.studio.history.commands.EditAnimationCommand.Snapshot;
import games.pixscape.studio.service.asset.StudioAnimationAssets;
import games.pixscape.studio.service.property.EntityPropertyService.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/** Authoring changes affect the instance only. Asset associations belong to the add/remove UI. */
public final class AnimationProperties {
    public static final Key<Integer> ASSET = new Scalar<>("animation.asset", Integer.class);
    public static final Key<String> CLIP = new Scalar<>("animation.clip", String.class);
    public static final Key<Float> FPS = new Scalar<>("animation.fps", Float.class);
    public static final Key<Boolean> PLAYING = new Scalar<>("animation.playing", Boolean.class);
    public static final Key<Boolean> LOOP = new Scalar<>("animation.loop", Boolean.class);
    public static final Key<Float> SUPPORT_X = new Scalar<>("animation.supportX", Float.class, "animation.support");
    public static final Key<Float> SUPPORT_Y = new Scalar<>("animation.supportY", Float.class, "animation.support");
    public static final Key<Float> WIDTH = new Scalar<>("animation.nativeWidth", Float.class);
    public static final Key<Float> HEIGHT = new Scalar<>("animation.nativeHeight", Float.class);

    static final List<Key<?>> KEYS = List.of(ASSET, CLIP, FPS, PLAYING, LOOP, SUPPORT_X, SUPPORT_Y, WIDTH, HEIGHT);
    private IntFunction<AssetMeta> lookup = id -> null;
    private IntConsumer refresh;

    void bind(IntFunction<AssetMeta> lookup, IntConsumer refresh) {
        this.lookup = lookup;
        this.refresh = refresh;
    }

    private AnimationAssetMeta meta(int id) {
        return lookup.apply(id) instanceof AnimationAssetMeta asset ? asset : null;
    }

    static <T> Description<T> describe(World world, int id, Key<T> key) {
        var animation = world.getMapper(AnimationComponent.class).getSafe(id, null);
        var source = world.getMapper(AssetRefComponent.class).getSafe(id, null);
        if (animation == null || source == null || source.assetId <= 0 || animation.animationAssetIds == null
                || animation.animationAssetIds.size == 0) {
            return EntityPropertyService.unavailable(key, Reason.NOT_APPLICABLE);
        }
        if (key == ASSET) {
            return new Description<>(key, key.type().cast(source.assetId), Unit.ANIMATION_ASSET, Constraint.ASSOCIATED, null);
        }
        if (key == CLIP) {
            return new Description<>(key, key.type().cast(animation.currentClip == null ? "" : animation.currentClip),
                    Unit.CLIP_NAME, Constraint.CLIP, null);
        }
        if (key == FPS) {
            return new Description<>(key, key.type().cast(animation.fps), Unit.FRAMES_PER_SECOND, Constraint.FPS, null);
        }
        if (key == PLAYING || key == LOOP) {
            return new Description<>(key, key.type().cast(key == PLAYING ? animation.playing : animation.loop),
                    Unit.SWITCH, Constraint.NONE, null);
        }
        var ref = animation.reference;
        if (ref == null) {
            return EntityPropertyService.unavailable(key, Reason.NOT_APPLICABLE);
        }
        if (key == WIDTH || key == HEIGHT) {
            float size = key == WIDTH ? ref.width : ref.height;
            return new Description<>(key, key.type().cast(size), Unit.PIXELS, Constraint.NONE, Reason.READ_ONLY);
        }
        return new Description<>(key, key.type().cast(key == SUPPORT_X ? ref.x : ref.y),
                Unit.LOCAL_PIXELS, Constraint.FINITE, null);
    }

    List<Choice> choices(World world, int entity, Key<?> key) {
        var choices = new ArrayList<Choice>();
        if (key == ASSET) {
            var ids = world.getMapper(AnimationComponent.class).get(entity).animationAssetIds;
            for (int i = 0; i < ids.size; i++) {
                var asset = meta(ids.get(i));
                if (asset != null && StudioAnimationAssets.initialClip(asset) != null) {
                    choices.add(new Choice(asset.id(), AssetDisplayInfo.from(asset).displayName(), false));
                }
            }
        } else if (key == CLIP) {
            var source = world.getMapper(AssetRefComponent.class).get(entity);
            for (String name : StudioAnimationAssets.orderedClipNames(meta(source.assetId))) {
                choices.add(new Choice(name, name, false));
            }
        }
        return List.copyOf(choices);
    }

    public static void initializeFromAsset(Snapshot after, AnimationAssetMeta asset) {
        String clip = StudioAnimationAssets.initialClip(asset);
        if (clip == null) {
            throw new IllegalArgumentException("Animation asset has no authored clips.");
        }
        after.activeAssetId = asset.id();
        selectClip(after, clip);
    }

    private static void selectClip(Snapshot after, String clip) {
        after.currentClip = clip;
        after.stateTime = 0;
        after.frame = -1;
        after.manualFrame = -1;
    }

    /** Resolve at commit time, never from a cached menu or a previously published catalog. */
    boolean accepts(World world, int entity, Key<?> key, Object value) {
        if (key == ASSET) {
            int id = (Integer) value;
            var animation = world.getMapper(AnimationComponent.class).get(entity);
            return animation.animationAssetIds.contains(id) && StudioAnimationAssets.initialClip(meta(id)) != null;
        }
        if (key == CLIP) {
            var asset = meta(world.getMapper(AssetRefComponent.class).get(entity).assetId);
            String clip = (String) value;
            return asset != null && asset.clips != null && !clip.isBlank() && asset.clips.get(clip) != null;
        }
        return true;
    }

    EditAnimationCommand command(World world, HistoryIdRegistry ids, int entity, Map<Key<?>, ?> values) {
        var animation = world.getMapper(AnimationComponent.class).get(entity);
        var source = world.getMapper(AssetRefComponent.class).get(entity);
        var before = Snapshot.capture(animation, source);
        var after = before.copy();
        for (var entry : values.entrySet()) {
            var key = entry.getKey();
            Object value = entry.getValue();
            if (key == ASSET) {
                initializeFromAsset(after, meta((Integer) value));
            } else if (key == CLIP) {
                selectClip(after, (String) value);
            } else if (key == FPS) {
                after.fps = (Float) value;
            } else if (key == PLAYING) {
                after.playing = (Boolean) value;
            } else if (key == LOOP) {
                after.loop = (Boolean) value;
            } else if (key == SUPPORT_X) {
                after.reference.x = (Float) value;
            } else if (key == SUPPORT_Y) {
                after.reference.y = (Float) value;
            }
        }
        // History owns the dirty state of this reversible, instance-only edit.
        return new EditAnimationCommand(world, ids, entity, before, after, refresh, null);
    }
}
