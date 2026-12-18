package games.pixscape.studio.system;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.RenderMaterialComponent;
import games.pixscape.runtime.component.TextureRegionComponent;
import games.pixscape.runtime.render.DynamicEntityRenderState;
import games.pixscape.runtime.service.TextureRegistry;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AnimationClipMeta;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.service.asset.StudioAnimationPreviewRefresher;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;
import games.pixscape.studio.service.asset.VisualResolverTestSupport;
import org.junit.After;
import org.junit.Test;

import static games.pixscape.studio.service.asset.VisualResolverTestSupport.binding;
import static games.pixscape.studio.service.asset.VisualResolverTestSupport.texture;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class AnimationFallbackSystemVisualResolverTest {

    @Test
    public void standaloneAnimationKeepsAdvancingAtSavedDemoTimeAndHighFrameRate() {
        AnimationAssetMeta meta = animationMeta();
        StudioAssetVisualResolver resolver = new StudioAssetVisualResolver(
                new VisualResolverTestSupport.TrackingAtlasService("main"),
                id -> meta, new TrackingStandaloneAccess(texture(10, 11), texture(20, 21)));
        World world = new World(new WorldConfiguration().setSystem(
                new AnimationFallbackSystem(null, resolver, id -> meta)));
        try {
            int entity = createAnimationEntity(world, meta.id());
            AnimationComponent animation = world.getMapper(AnimationComponent.class).get(entity);
            animation.stateTime = 100344.64f;
            double initialTime = animation.stateTime;
            world.setDelta(0.0025f);
            int changes = 0;
            for (int i = 0; i < 400; i++) {
                int previousFrame = animation.frame;
                world.process();
                if (animation.frame != previousFrame) changes++;
            }
            assertEquals(initialTime + 400 * (double) world.getDelta(),
                    animation.stateTime, 0.000001);
            assertTrue("Standalone playback must keep changing frames", changes >= 10);
        } finally {
            world.dispose();
        }
    }

    @After
    public void clearTextureRegistry() {
        TextureRegistry.clear();
    }

    @Test
    public void standaloneAnimationUsesFrameAwareResolver() {
        Texture first = texture(10, 11);
        Texture second = texture(20, 21);
        AnimationAssetMeta meta = animationMeta();
        TrackingStandaloneAccess standalone =
                new TrackingStandaloneAccess(first, second);
        StudioAssetVisualResolver resolver = new StudioAssetVisualResolver(
                new VisualResolverTestSupport.TrackingAtlasService("main"),
                id -> id == meta.id() ? meta : null,
                standalone
        );
        AnimationFallbackSystem system =
                new AnimationFallbackSystem(null, resolver, id -> meta);
        World world = new World(new WorldConfiguration().setSystem(system));
        try {
            int entityId = createAnimationEntity(world, meta.id());
            world.setDelta(0.11f);
            world.process();

            AnimationComponent animation =
                    world.getMapper(AnimationComponent.class).get(entityId);
            TextureRegionComponent region =
                    world.getMapper(TextureRegionComponent.class).get(entityId);
            RenderMaterialComponent material =
                    world.getMapper(RenderMaterialComponent.class).get(entityId);
            assertEquals(1, animation.frame);
            assertTrue(region.valid);
            assertEquals(20, region.pixW);
            assertEquals(21, region.pixH);
            assertEquals(TextureRegistry.handleOf(second), material.textureHandle);
            assertEquals(1, standalone.listAttempts);
            assertEquals(2, standalone.textureAttempts);
        } finally {
            world.dispose();
        }
    }

    @Test
    public void atlasBindingLeavesFallbackPlaybackStateUntouched() {
        AnimationAssetMeta meta = animationMeta();
        VisualResolverTestSupport.TrackingAtlasService atlas =
                new VisualResolverTestSupport.TrackingAtlasService("main");
        atlas.publish(
                new TextureAtlas(),
                binding(meta.id(), "run__a" + meta.id(), texture(10, 10), texture(10, 10))
        );
        TrackingStandaloneAccess standalone =
                new TrackingStandaloneAccess(texture(10, 10), texture(10, 10));
        StudioAssetVisualResolver resolver =
                new StudioAssetVisualResolver(atlas, id -> meta, standalone);
        World world = new World(new WorldConfiguration().setSystem(
                new AnimationFallbackSystem(null, resolver, id -> meta)
        ));
        try {
            int entityId = createAnimationEntity(world, meta.id());
            AnimationComponent animation =
                    world.getMapper(AnimationComponent.class).get(entityId);
            world.setDelta(1f);
            world.process();

            assertEquals(0f, animation.stateTime, 0f);
            assertEquals(0, standalone.listAttempts);
            assertEquals(0, standalone.textureAttempts);
        } finally {
            world.dispose();
        }
    }

    @Test
    public void pausedAnimationRefreshesSelectedClipImmediately() {
        Texture first = texture(10, 11);
        Texture second = texture(20, 21);
        AnimationAssetMeta meta = animationMeta();
        meta.clips.put("second", new AnimationClipMeta(1, 1));
        StudioAssetVisualResolver resolver = new StudioAssetVisualResolver(
                new VisualResolverTestSupport.TrackingAtlasService("main"),
                id -> meta,
                new TrackingStandaloneAccess(first, second)
        );
        World world = new World(new WorldConfiguration());
        try {
            int entityId = createAnimationEntity(world, meta.id());
            AnimationComponent animation = world.getMapper(AnimationComponent.class).get(entityId);
            animation.currentClip = "second";
            animation.playing = false;
            animation.frame = -1;
            var state = new DynamicEntityRenderState();
            int slot = state.acquireSlotForEntity(entityId);
            state.layerIndex[slot] = 3;
            state.z[slot] = 17;
            state.runtimeOrder[slot] = 2;
            var index = world.getMapper(games.pixscape.runtime.component.EntityIndexComponent.class).create(entityId);
            index.layerIndex = 0; // Historical member data must not replace published composition order.
            index.zIndex = 1;
            StudioAnimationPreviewRefresher refresher = new StudioAnimationPreviewRefresher(
                    state, resolver, id -> meta);
            refresher.bindWorld(world);

            refresher.refreshSelectedFrame(entityId);

            var material = world.getMapper(RenderMaterialComponent.class).get(entityId);
            assertEquals(games.pixscape.runtime.render.SortKey64.packLocalForBlend(
                    material.getShaderIdx(), material.getBlendModeId(),
                    3, 17, 2), state.sortKey[slot]);
            assertEquals(0, index.layerIndex);
            assertEquals(1, animation.frame);
            assertEquals(TextureRegistry.handleOf(second),
                    world.getMapper(RenderMaterialComponent.class).get(entityId).textureHandle);
        } finally {
            world.dispose();
        }
    }

    @Test
    public void metadataRebindingMovesPreviewResolutionToPublishedDefinition() {
        Texture first = texture(10, 11);
        Texture second = texture(20, 21);
        AnimationAssetMeta previous = animationMeta();
        AnimationAssetMeta published = animationMeta();
        published.currentClip = "second";
        published.clips.put("second", new AnimationClipMeta(1, 1));
        StudioAssetVisualResolver resolver = new StudioAssetVisualResolver(
                new VisualResolverTestSupport.TrackingAtlasService("main"),
                id -> previous,
                new TrackingStandaloneAccess(first, second)
        );
        World world = new World(new WorldConfiguration());
        try {
            int entityId = createAnimationEntity(world, previous.id());
            AnimationComponent animation = world.getMapper(AnimationComponent.class).get(entityId);
            animation.currentClip = "second";
            animation.playing = false;
            animation.frame = -1;
            StudioAnimationPreviewRefresher refresher = new StudioAnimationPreviewRefresher(
                    new DynamicEntityRenderState(), resolver, id -> previous);
            refresher.bindWorld(world);

            refresher.refreshSelectedFrame(entityId);
            assertEquals(-1, animation.frame);

            resolver.setAssetMetaLookup(id -> published);
            refresher.setAssetMetaLookup(id -> published);
            refresher.refreshSelectedFrame(entityId);

            assertEquals(1, animation.frame);
            assertEquals(TextureRegistry.handleOf(second),
                    world.getMapper(RenderMaterialComponent.class).get(entityId).textureHandle);
        } finally {
            world.dispose();
        }
    }

    @Test
    public void standaloneAndAtlasShareOneClockAndReactToPausedAnchorEdit() {
        AnimationAssetMeta meta = animationMeta();
        var atlas = new VisualResolverTestSupport.TrackingAtlasService("main");
        var resolver = new StudioAssetVisualResolver(atlas, id -> meta,
                new TrackingStandaloneAccess(texture(128, 170), texture(384, 192)));
        var registry = new games.pixscape.runtime.service.AnimationRegistry();
        registry.put(games.pixscape.studio.service.asset.StudioAnimationAssets.toRuntimeData(meta));
        var world = new World(new com.artemis.WorldConfigurationBuilder().with(
                new games.pixscape.runtime.system.DirtyTrackerSystem(16),
                new games.pixscape.runtime.system.AnimationSystem(registry, atlas),
                new games.pixscape.runtime.system.UpdateWorldGeometrySystem(),
                new AnimationFallbackSystem(null, resolver, id -> meta)).build());
        try {
            int id = createAnimationEntity(world, meta.id());
            AnimationComponent animation = world.getMapper(AnimationComponent.class).get(id);
            world.setDelta(.11f);
            world.process();
            assertEquals(.11, animation.stateTime, .0001);
            assertEquals(1, animation.frame);
            assertEquals(3, animation.visual.width, 0);
            assertEquals(128, animation.reference.width);
            animation.playing = false;
            var clip = meta.clips.get("default");
            clip.anchorX = 160f;
            clip.anchorY = 12f;
            world.process();
            assertEquals(-96, animation.visual.left * 128, 0);
            var second = texture(384, 192);
            registry.clear();
            registry.put(games.pixscape.studio.service.asset.StudioAnimationAssets.toRuntimeData(meta));
            atlas.publish(new TextureAtlas(), binding(meta.id(), "run__a7", texture(128, 170), second));
            world.process();
            assertEquals(-96, animation.visual.left * 128, 0);
            assertEquals(.11, animation.stateTime, .0001);
            clip.flipX = true;
            registry.clear();
            registry.put(games.pixscape.studio.service.asset.StudioAnimationAssets.toRuntimeData(meta));
            world.process();
            assertEquals(-160, animation.visual.left * 128, 0);
            assertEquals(128, animation.reference.width);
            assertEquals(.11, animation.stateTime, .0001);
        } finally {
            world.dispose();
        }
    }

    @Test
    public void frozenSelectionPublishesBeforeAndAfterAtlasHandoff() {
        AnimationAssetMeta meta = animationMeta();
        var reverse = new AnimationClipMeta(1, 0);
        reverse.anchorX = 160f;
        reverse.anchorY = 12f;
        meta.clips.put("reverse", reverse);
        var atlas = new VisualResolverTestSupport.TrackingAtlasService("main");
        var fallback = new TrackingStandaloneAccess(texture(128, 170), texture(384, 192));
        var resolver = new StudioAssetVisualResolver(atlas, id -> meta, fallback);
        var registry = new games.pixscape.runtime.service.AnimationRegistry();
        registry.put(games.pixscape.studio.service.asset.StudioAnimationAssets.toRuntimeData(meta));
        var world = new World(new com.artemis.WorldConfigurationBuilder().with(
                new games.pixscape.runtime.system.DirtyTrackerSystem(16),
                new games.pixscape.runtime.system.AnimationSystem(registry, atlas),
                new AnimationFallbackSystem(null, resolver, id -> meta)).build());
        try {
            int id = createAnimationEntity(world, meta.id());
            AnimationComponent a = world.getMapper(AnimationComponent.class).get(id);
            TextureRegionComponent region = world.getMapper(TextureRegionComponent.class).get(id);
            world.setDelta(.02f);
            world.process();
            assertEquals(0, a.frame);
            a.fps = 0f;
            for (int pass = 0; pass < 2; pass++) {
                if (pass == 1) {
                    atlas.publish(new TextureAtlas(), binding(meta.id(), "run__a7",
                            texture(128, 170), texture(384, 192)));
                    world.process();
                    assertEquals(1, a.frame);
                    assertEquals(384, region.pixW);
                    a.currentClip = "default";
                    a.frame = -1;
                    world.process();
                    assertEquals(0, a.frame);
                    assertEquals(128, region.pixW);
                }
                a.currentClip = "reverse";
                a.stateTime = 0;
                a.frame = -1;
                for (int tick = 0; tick < 7; tick++) {
                    world.process();
                    assertEquals(1, a.frame);
                    assertEquals(0, a.stateTime, 0);
                    assertEquals(384, region.pixW);
                    assertEquals(-96, a.visual.left * 128, 0);
                }
            }
            assertEquals(1, fallback.listAttempts);
        } finally {
            world.dispose();
        }
    }

    private static int createAnimationEntity(World world, int assetId) {
        int entityId = world.create();
        AssetRefComponent assetRef =
                world.getMapper(AssetRefComponent.class).create(entityId);
        assetRef.assetId = assetId;
        assetRef.atlasTag = "main";
        world.getMapper(TextureRegionComponent.class).create(entityId);
        world.getMapper(RenderMaterialComponent.class).create(entityId);
        AnimationComponent animation =
                world.getMapper(AnimationComponent.class).create(entityId);
        animation.animationAssetIds.add(assetId);
        animation.fps = 10f;
        animation.playing = true;
        animation.loop = true;
        animation.currentClip = "default";
        return entityId;
    }

    private static AnimationAssetMeta animationMeta() {
        AnimationAssetMeta meta = new AnimationAssetMeta(
                7,
                "animations/run",
                "orig/animations/run",
                AssetMeta.AssetScope.USER
        );
        meta.frameCount = 2;
        meta.fps = 10f;
        meta.currentClip = "default";
        meta.clips.put("default", new AnimationClipMeta(0, 1));
        return meta;
    }

    private static final class TrackingStandaloneAccess
            implements StudioAssetVisualResolver.StandaloneAssetAccess {
        private final Texture first;
        private final Texture second;
        int listAttempts;
        int textureAttempts;

        TrackingStandaloneAccess(Texture first, Texture second) {
            this.first = first;
            this.second = second;
        }

        @Override
        public Texture resolveTexture(String projectRelativePath) {
            textureAttempts++;
            return projectRelativePath.endsWith("01.png") ? first : second;
        }

        @Override
        public String[] listPngFramePaths(String projectRelativeDirectory) {
            listAttempts++;
            return new String[]{
                    projectRelativeDirectory + "/01.png",
                    projectRelativeDirectory + "/02.png"
            };
        }
    }
}
