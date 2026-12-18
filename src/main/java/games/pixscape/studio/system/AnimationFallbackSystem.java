package games.pixscape.studio.system;

import com.artemis.Aspect;
import com.artemis.ComponentMapper;
import com.artemis.systems.IteratingSystem;
import games.pixscape.runtime.animation.AnimationGeometry;
import games.pixscape.runtime.system.AnimationSystem;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.RenderMaterialComponent;
import games.pixscape.runtime.component.TextureRegionComponent;
import games.pixscape.runtime.profiling.ProfiledSystem;
import games.pixscape.runtime.profiling.SystemProfilePhases;
import games.pixscape.runtime.profiling.SystemProfiler;
import games.pixscape.runtime.profiling.SystemProfilers;
import games.pixscape.runtime.render.DynamicEntityRenderState;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AnimationClipMeta;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.service.asset.StudioAnimationPreviewRefresher;
import games.pixscape.studio.service.asset.StudioAssetVisual;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;

import java.util.function.IntFunction;

public final class AnimationFallbackSystem extends IteratingSystem implements ProfiledSystem, AnimationSystem.Fallback {

    private final DynamicEntityRenderState state;
    private final StudioAssetVisualResolver visualResolver;
    private IntFunction<AssetMeta> assetMetaLookup;

    private ComponentMapper<AnimationComponent> mAnim;
    @Override
    protected void initialize() {
        AnimationSystem playback = world.getSystem(AnimationSystem.class);
        if (playback != null) {
            playback.setFallback(this);
            // The Runtime pass now owns the only clock, including stale atlas reimports.
            setEnabled(false);
        }
    }

    private ComponentMapper<AssetRefComponent> mSrc;

    private SystemProfiler profiler = SystemProfilers.DISABLED;
    private boolean profiling;
    private long profileStartNs;

    public AnimationFallbackSystem(DynamicEntityRenderState state,
                                   StudioAssetVisualResolver visualResolver,
                                   IntFunction<AssetMeta> assetMetaLookup) {
        super(Aspect.all(
                AnimationComponent.class,
                TextureRegionComponent.class,
                RenderMaterialComponent.class,
                AssetRefComponent.class
        ));
        this.state = state;
        this.visualResolver = visualResolver;
        this.assetMetaLookup = assetMetaLookup;
    }

    public void setAssetMetaLookup(IntFunction<AssetMeta> assetMetaLookup) {
        if (assetMetaLookup != null) this.assetMetaLookup = assetMetaLookup;
    }

    @Override
    protected void begin() {
        profiling = profiler.enabled();
        if (profiling) {
            profileStartNs = profiler.begin(SystemProfilePhases.ANIMATION_FALLBACK);
        }
    }

    @Override
    protected void process(int e) {
        applyStandalone(e);
    }

    @Override
    public boolean applyStandalone(int e) {
        AssetRefComponent src = mSrc.get(e);
        StudioAssetVisual firstVisual =
                visualResolver.resolveFirst(src.assetId, src.atlasTag);
        if (firstVisual != null
                && firstVisual.source() == StudioAssetVisual.Source.ATLAS) {
            return false;
        }
        AnimationComponent a = mAnim.get(e);
        AssetMeta rawMeta = assetMetaLookup.apply(src.assetId);
        if (!(rawMeta instanceof AnimationAssetMeta meta) || meta.clips == null || a.fps < 0f || !Float.isFinite(a.fps)) {
            return true;
        }
        AnimationClipMeta clip = meta.clips.get(a.currentClip);
        if (clip == null) {
            return true;
        }
        if (a.reference == null) {
            StudioAssetVisual first = visualResolver.resolveFrame(src.assetId, src.atlasTag, clip.start);
            if (first == null) {
                return true;
            }
            a.reference = AnimationGeometry.reference(null, first.pixelWidth(), first.pixelHeight(),
                    clip.anchorX, clip.anchorY, clip.flipX);
        }
        int index = AnimationGeometry.advance(a, clip.start, clip.end, world.getDelta());
        StudioAssetVisual visual = visualResolver.resolveFrame(src.assetId, src.atlasTag, index);
        if (visual != null && visual.source() == StudioAssetVisual.Source.STANDALONE) {
            a.frame = visual.frameIndex();
            StudioAnimationPreviewRefresher.applyFrame(world, e, clip, visual, state, src.atlasTag);
        }
        return true;
    }

    @Override
    protected void end() {
        if (profiling) {
            profiler.end(SystemProfilePhases.ANIMATION_FALLBACK, profileStartNs);
            profiling = false;
        }
    }

    @Override
    public void setSystemProfiler(SystemProfiler profiler) {
        this.profiler = SystemProfilers.orDisabled(profiler);
    }
}
