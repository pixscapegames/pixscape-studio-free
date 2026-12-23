package games.pixscape.studio.ui.asset;

import com.badlogic.gdx.scenes.scene2d.Stage;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.asset.StudioAnimationAssets;
import games.pixscape.studio.ui.main.StudioApplicationAdapter;
import games.pixscape.studio.ui.modal.StudioDialog;
import games.pixscape.studio.ui.property.entityproperties.AnimationClipsDialog;

import java.util.Objects;
import java.util.function.Consumer;

/**
 * Shared entry point for the browser and Inspector's copy-based clip editor.
 */
public final class AnimationAssetClipsEditor {
    private AnimationAssetClipsEditor() {
    }

    public static void show(StudioApplicationAdapter app, int assetId, Stage stage) {
        if (app == null || stage == null) return;
        var service = app.getSceneService();
        var database = service.getAssetMetaDatabase();
        if (database == null || !(database.findById(assetId) instanceof AnimationAssetMeta animation)) return;
        String source = animation.sourceRelPath();
        if (source == null || source.isBlank()) return;
        var project = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance());
        var resolver = app.getCanvas().getAssetVisualResolver();
        int frameCount = resolver.standaloneAnimationFrameCount(assetId);
        create(animation, frameCount, edited -> {
            if (!project.equals(StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()))
                    || service.getAssetMetaDatabase() != database) {
                new StudioDialog("Edit clips")
                        .text("The asset catalog has changed. Reopen the clip editor.")
                        .button("OK").show(stage);
                return;
            }
            service.saveAnimationAssetClips(source, edited, frameCount);
        }).withFrames(resolver, service.getAnimationAssetMetas()).show(stage);
    }

    static AnimationClipsDialog create(AnimationAssetMeta animation, int frameCount,
                                       Consumer<AnimationAssetMeta> save) {
        AnimationAssetMeta edited = StudioAnimationAssets.copyOf(animation);
        return new AnimationClipsDialog(edited, () -> {
            if (frameCount > animation.frameCount || !sameClips(animation, edited)) {
                save.accept(edited);
            }
        }, Math.max(0, frameCount - 1));
    }

    private static boolean sameClips(AnimationAssetMeta original, AnimationAssetMeta edited) {
        if (edited.renamedClips.size != 0 || original.fps != edited.fps || !Objects.equals(original.currentClip, edited.currentClip)
                || original.clips == null || original.clips.size != edited.clips.size) {
            return false;
        }
        for (var entry : edited.clips) {
            var a = original.clips.get(entry.key);
            var b = entry.value;
            if (a == null || b == null || a.start != b.start || a.end != b.end || a.flipX != b.flipX
                    || !Objects.equals(a.anchorX, b.anchorX) || !Objects.equals(a.anchorY, b.anchorY)) {
                return false;
            }
        }
        return true;
    }
}
