package games.pixscape.studio.service;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntIntMap;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.render.DirtyBits;
import games.pixscape.runtime.render.batch.MetricsBatch;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.runtime.service.TextureRegistry;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.ImageAssetMeta;
import games.pixscape.studio.helper.RenderRebindHelper;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;
import games.pixscape.studio.service.asset.VisualResolverTestSupport;
import games.pixscape.studio.service.atlas.AsyncAtlasRepackCoordinator;
import games.pixscape.studio.service.atlas.ControlledAtlasExecutor;
import games.pixscape.studio.ui.main.WorldCanvas;
import org.junit.After;
import org.junit.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/** Exercises the production rebind and snapshot manager with no OpenGL context. */
public class DndSnapshotContractTest {
    @After
    public void clearRegistry() {
        TextureRegistry.clear();
    }

    @Test
    public void standaloneDropKeepsPublishedBundleForAnyPageCount() throws Exception {
        for (int pages : new int[]{1, 5, 10}) {
            try (Fixture f = new Fixture(pages)) {
                f.publish();
                var previous = f.snapshots.activeSnapshot("scene");
                int entity = f.entity(false);
                assertEquals("standalone", f.rebind(entity));
                f.snapshots.syncIfDirty("scene");
                f.assertUnchanged(previous, 1);
                assertTrue(f.world.getMapper(TextureRegionComponent.class).get(entity).valid);
                assertTrue(f.world.getSystem(DirtyTrackerSystem.class).isDirty(entity, DirtyBits.MATERIAL));
                assertTrue(f.world.getSystem(DirtyTrackerSystem.class).isDirty(entity, DirtyBits.ORDER));
            }
        }
    }

    @Test
    public void successiveDropsKeepBundleDuringDebouncePackingAndFailure() throws Exception {
        for (int pages : new int[]{1, 5, 10}) {
            try (Fixture f = new Fixture(pages)) {
                f.publish();
                var previous = f.snapshots.activeSnapshot("scene");
                AtomicLong clock = new AtomicLong();
                ControlledAtlasExecutor executor = new ControlledAtlasExecutor();
                long delay = AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS;
                var coordinator = new AsyncAtlasRepackCoordinator<AutoCloseable>((tag, gen, reason) -> {
                    throw new IllegalStateException("Controlled pack failure");
                }, executor, clock::get, delay);
                try {
                    for (int drop = 0; drop < 24; drop++) {
                        int entity = f.entity(drop % 2 == 0);
                        f.rebind(entity);
                        // Targeted composite/history rebind must obey the same contract.
                        RenderRebindHelper.rebindEntitiesAfterAtlasChange(f.canvas, "scene", f.resolver,
                                IntArray.with(entity));
                        coordinator.requestAsyncPack("scene", AsyncAtlasRepackCoordinator.RepackReason.DROP);
                        coordinator.update();
                        assertTrue(coordinator.isAsyncPackRequested());
                        assertFalse(coordinator.isAsyncPackRunning());
                        for (int frame = 0; frame < 3; frame++) {
                            f.snapshots.syncIfDirty("scene");
                            f.assertUnchanged(previous, 1);
                        }
                        clock.addAndGet(delay);
                        coordinator.update();
                        assertTrue(coordinator.isAsyncPackRunning());
                        f.snapshots.syncIfDirty("scene");
                        f.assertUnchanged(previous, 1);
                        // The next drop supersedes this blocked worker before any publication.
                    }
                    while (executor.queued() > 0) {
                        executor.runNext();
                    }
                    assertNotNull(coordinator.pollFailure());
                    assertFalse(coordinator.hasQueuedOrRunningFor("scene"));
                    for (int frame = 0; frame < 5; frame++) {
                        f.snapshots.syncIfDirty("scene");
                        f.assertUnchanged(previous, 1);
                    }
                    f.publish();
                    assertNotSame(previous, f.snapshots.activeSnapshot("scene"));
                    assertEquals(2, f.snapshots.rebuildCount());
                } finally {
                    coordinator.dispose();
                }
            }
        }
    }

    @Test
    public void targetedSkippedParticleDoesNotInvalidateSnapshot() throws Exception {
        try (Fixture f = new Fixture(5)) {
            f.publish();
            var previous = f.snapshots.activeSnapshot("scene");
            int particle = f.world.create();
            f.world.getMapper(ParticleEmitterComponent.class).create(particle);
            assertEquals("skipped", f.rebind(particle));
            RenderRebindHelper.rebindEntitiesAfterAtlasChange(f.canvas, "scene", f.resolver,
                    IntArray.with(particle));
            f.snapshots.syncIfDirty("scene");
            f.assertUnchanged(previous, 1);
        }
    }

    @Test
    public void missingSnapshotAndWrongBoundSceneStillInitialize() throws Exception {
        try (Fixture f = new Fixture(1)) {
            f.rebind(f.entity(false));
            f.snapshots.syncIfDirty("scene");
            assertEquals(1, f.snapshots.rebuildCount());
            f.snapshots.bindActiveSnapshot("other-scene");
            f.rebind(f.entity(false));
            f.snapshots.syncIfDirty("scene");
            assertEquals(2, f.snapshots.rebuildCount());
        }
    }

    @Test
    public void globalRebindAndExplicitInvalidationArePreserved() throws Exception {
        try (Fixture f = new Fixture(1)) {
            f.publish();
            int entity = f.entity(false);
            f.world.process();
            RenderRebindHelper.rebindAfterAtlasChange(f.canvas, "scene", f.resolver);
            f.snapshots.syncIfDirty("scene");
            assertEquals(2, f.snapshots.rebuildCount());
            f.snapshots.markDirty("scene", "required-atlas-reload");
            f.rebind(entity);
            f.snapshots.syncIfDirty("scene");
            assertEquals(3, f.snapshots.rebuildCount());
        }
    }

    @Test
    public void atlasHandleMustBelongToCurrentlyBoundBundle() throws Exception {
        try (Fixture f = new Fixture(1)) {
            f.publish();
            int entity = f.entity(false);
            f.atlas.publish(new TextureAtlas(), VisualResolverTestSupport.binding(7, "hero", f.texture));
            f.resolver.invalidateAtlasTag("scene");
            assertEquals("atlas", f.rebind(entity));
            f.snapshots.syncIfDirty("scene");
            assertEquals(2, f.snapshots.rebuildCount());
            f.snapshots.activeSnapshot("scene").handle2layer.put(TextureRegistry.handleOf(f.texture), 0);
            f.rebind(entity);
            f.snapshots.syncIfDirty("scene");
            assertEquals(2, f.snapshots.rebuildCount());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final World world = new World(new WorldConfiguration().setSystem(new DirtyTrackerSystem(32)));
        final Texture texture = VisualResolverTestSupport.texture(32, 48);
        final VisualResolverTestSupport.TrackingAtlasService atlas =
                new VisualResolverTestSupport.TrackingAtlasService("scene");
        final StudioAssetVisualResolver resolver;
        final GpuSnapshotManager snapshots;
        final WorldCanvas canvas;
        int builds;

        Fixture(int pages) throws Exception {
            var meta = new ImageAssetMeta(7, "hero", "orig/images/hero.png", AssetMeta.AssetScope.USER);
            resolver = new StudioAssetVisualResolver(atlas, id -> meta,
                    new StudioAssetVisualResolver.StandaloneAssetAccess() {
                        public Texture resolveTexture(String path) {
                            return texture;
                        }
                        public String[] listPngFramePaths(String path) {
                            return new String[0];
                        }
                    });
            MetricsBatch batch = (MetricsBatch) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{MetricsBatch.class}, (proxy, method, args) -> null);
            snapshots = new GpuSnapshotManager(null, batch, (tag, diagnostics) -> {
                builds++;
                IntIntMap handles = new IntIntMap();
                for (int page = 0; page < pages; page++) {
                    handles.put(10000 + page, page);
                }
                return new SnapshotBuilder.BuildResult(new AtlasRuntimeService.TextureArrayBundle(null, handles),
                        pages, pages, 0, 0, 0, 0, 0, 0);
            }, false, 0, message -> {});
            Field access = Unsafe.class.getDeclaredField("theUnsafe");
            access.setAccessible(true);
            Unsafe unsafe = (Unsafe) access.get(null);
            canvas = (WorldCanvas) unsafe.allocateInstance(WorldCanvas.class);
            var context = (SceneEditorContext) unsafe.allocateInstance(SceneEditorContext.class);
            set(context, "world", world);
            set(canvas, "sceneEditorContext", context);
            set(canvas, "gpuSnapshotManager", snapshots);
        }

        int entity(boolean animation) {
            int entity = world.create();
            var ref = world.getMapper(AssetRefComponent.class).create(entity);
            ref.assetId = 7;
            ref.atlasTag = "scene";
            world.getMapper(TextureRegionComponent.class).create(entity);
            world.getMapper(RenderMaterialComponent.class).create(entity);
            world.getMapper(OrientedBoundsComponent.class).create(entity);
            world.getMapper(EntityIndexComponent.class).create(entity);
            world.getMapper(VisibilityComponent.class).create(entity);
            if (animation) {
                world.getMapper(AnimationComponent.class).create(entity);
            }
            return entity;
        }

        String rebind(int entity) {
            return RenderRebindHelper.rebindHistoryEntityRenderAssets(canvas, "scene", resolver, entity);
        }

        void publish() {
            snapshots.markDirty("scene", "explicit-publication");
            snapshots.syncIfDirty("scene");
        }

        void assertUnchanged(AtlasRuntimeService.TextureArrayBundle expected, int count) {
            assertEquals("No unnecessary snapshot build", count, snapshots.rebuildCount());
            assertEquals(count, snapshots.rebuildCount("scene"));
            assertEquals(count, builds);
            assertSame("Keep the published bundle", expected, snapshots.activeSnapshot("scene"));
            assertEquals(0, snapshots.deferredDisposalCount());
        }

        public void close() {
            world.dispose();
            snapshots.disposeAll();
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
