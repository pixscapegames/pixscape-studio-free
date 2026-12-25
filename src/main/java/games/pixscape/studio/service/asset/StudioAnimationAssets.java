package games.pixscape.studio.service.asset;

import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.utils.Array;
import games.pixscape.studio.io.StudioFs;
import java.util.Locale;
import com.badlogic.gdx.utils.IntSet;
import com.badlogic.gdx.utils.ObjectMap;
import com.badlogic.gdx.utils.ObjectSet;
import games.pixscape.runtime.animation.AnimationClipDefData;
import games.pixscape.runtime.animation.AnimationDef;
import games.pixscape.runtime.animation.AnimationDefData;
import games.pixscape.runtime.helper.RuntimeFs;
import games.pixscape.runtime.service.AnimationRegistry;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AnimationClipMeta;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;

public final class StudioAnimationAssets {
    private StudioAnimationAssets() {
    }

    public static String frameFileName(String prefix, int index) {
        if (prefix == null || prefix.isBlank()) {
            return index + StudioFs.EXT_PNG;
        }
        return prefix + "_" + String.format(Locale.ROOT, "%04d", index) + StudioFs.EXT_PNG;
    }

    public static Pixmap gridFrame(Pixmap source, int width, int height, int index) {
        int columns = source.getWidth() / width;
        var tile = new Pixmap(width, height, source.getFormat());
        try {
            tile.drawPixmap(source, 0, 0, index % columns * width, index / columns * height, width, height);
            return tile;
        } catch (RuntimeException failure) {
            tile.dispose();
            throw failure;
        }
    }

    public static String normalizeClipName(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        return raw.trim().replace(" ", "");
    }

    public static void initializeImportedFrames(AnimationAssetMeta animation, int frameCount) {
        animation.frameCount = frameCount;
        animation.fps = animation.fps > 0f ? animation.fps : 12f;
        if (animation.clips == null) animation.clips = new ObjectMap<>();
        if (animation.clips.size == 0) {
            animation.currentClip = "default";
            animation.clips.put("default", new AnimationClipMeta(0, frameCount - 1));
        }
    }

    public static AnimationRegistry buildRegistry(AssetMetaDatabase database) {
        AnimationRegistry registry = new AnimationRegistry();
        reloadRegistry(registry, database);
        return registry;
    }

    public static void reloadRegistry(AnimationRegistry registry, AssetMetaDatabase database) {
        if (registry == null) throw new IllegalArgumentException("registry must not be null");
        Array<AnimationDef> prepared = new Array<>();
        IntSet assetIds = new IntSet();
        ObjectSet<String> names = new ObjectSet<>();
        if (database != null) {
            for (int i = 0; i < database.size(); i++) {
                AssetMeta asset = database.assetAt(i);
                if (asset instanceof AnimationAssetMeta animation) {
                    AnimationDef definition = new AnimationDef(toRuntimeData(animation));
                    if (!assetIds.add(definition.assetId())) {
                        throw new IllegalArgumentException(
                                "Duplicate Animation asset id: " + definition.assetId());
                    }
                    if (!names.add(definition.name())) {
                        throw new IllegalArgumentException(
                                "Duplicate Animation name: " + definition.name());
                    }
                    prepared.add(definition);
                }
            }
        }
        registry.clear();
        for (AnimationDef definition : prepared) registry.put(definition);
    }

    public static AnimationDefData toRuntimeData(AnimationAssetMeta animation) {
        if (animation == null) throw new IllegalArgumentException("animation must not be null");
        AnimationDefData data = new AnimationDefData();
        data.assetId = animation.id();
        String baseName = RuntimeFs.baseName(animation.logicalPath());
        data.name = baseName != null && !baseName.isBlank()
                ? baseName
                : "animation_" + animation.id();
        data.fps = animation.fps;
        data.currentClip = animation.currentClip;
        data.frameCount = animation.frameCount;
        for (String clipName : orderedClipNames(animation)) {
            AnimationClipMeta clip = animation.clips.get(clipName);
            AnimationClipDefData clipData = new AnimationClipDefData();
            clipData.name = clipName;
            clipData.start = clip.start;
            clipData.end = clip.end;
            clipData.flipX = clip.flipX;
            clipData.anchorX = clip.anchorX;
            clipData.anchorY = clip.anchorY;
            data.clips.add(clipData);
        }
        return data;
    }

    public static void validate(AnimationAssetMeta animation) {
        new AnimationDef(toRuntimeData(animation));
    }

    public static AnimationAssetMeta copyOf(AnimationAssetMeta source) {
        if (source == null) throw new IllegalArgumentException("source must not be null");
        AnimationAssetMeta copy = new AnimationAssetMeta(
                source.id(),
                source.logicalPath(),
                source.sourceRelPath(),
                source.scope
        );
        copy.frameCount = source.frameCount;
        copy.fps = source.fps;
        copy.currentClip = source.currentClip;
        copy.clips = new ObjectMap<>();
        if (source.clips != null) {
            for (ObjectMap.Entry<String, AnimationClipMeta> entry : source.clips) {
                copy.clips.put(entry.key, entry.value != null ? entry.value.copy() : null);
            }
        }
        return copy;
    }

    public static String initialClip(AnimationAssetMeta animation) {
        if (animation == null || animation.clips == null || animation.clips.size == 0) return null;
        if (animation.currentClip != null
                && !animation.currentClip.isBlank()
                && animation.clips.get(animation.currentClip) != null) {
            return animation.currentClip;
        }
        Array<String> names = orderedClipNames(animation);
        return names.size > 0 ? names.first() : null;
    }

    public static Array<String> orderedClipNames(AnimationAssetMeta animation) {
        Array<String> names = new Array<>();
        if (animation == null || animation.clips == null) return names;
        for (String name : animation.clips.keys()) {
            if (name != null && !name.isBlank() && animation.clips.get(name) != null) {
                names.add(name);
            }
        }
        names.sort();
        return names;
    }
}
