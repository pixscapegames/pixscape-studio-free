package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.headless.HeadlessApplication;
import com.badlogic.gdx.backends.headless.HeadlessApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.image.BufferedImage;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/** Real filesystem preparation and coordinator cancellation, without any OpenGL context. */
public class AsyncAnimationInputsTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @BeforeClass
    public static void headless() {
        if (Gdx.app == null) {
            new HeadlessApplication(new ApplicationAdapter() { }, new HeadlessApplicationConfiguration());
        }
    }

    private static final String WALK = "orig/walk/walk__a1_0.png";

    private final AssetMetaDatabase catalog = new AssetMetaDatabase();
    private final SceneAtlasInputService inputs = new SceneAtlasInputService();

    private FileHandle project() throws Exception {
        FileHandle root = new FileHandle(temporary.newFolder());
        var animation = (games.pixscape.studio.asset.AnimationAssetMeta) catalog.registerIfAbsent(
                AssetType.ANIMATION, "walk", "orig/walk", AssetMeta.AssetScope.USER);
        animation.frameCount = 1;
        png(root.child(WALK));
        inputs.select(root, "scene", Set.of(WALK), catalog);
        return root;
    }

    @Test
    public void deferredWorkerReadsOnlyCapturedReferencesAndHonorsDebounce() throws Exception {
        var root = project();
        var executor = new ControlledAtlasExecutor();
        var clock = new AtomicLong();
        var caller = Thread.currentThread();
        var request = inputs.capture(root, "scene");
        var coordinator = new AsyncAtlasRepackCoordinator<AtlasStudioService.ScenePrepared>((tag, generation, reason) -> {
            assertNotSame(caller, Thread.currentThread());
            return AtlasStudioService.packAsyncToTemp(request, generation, false, new AtlasPackProgress());
        }, executor, clock::get, AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
        try {
            coordinator.requestAsyncPack("scene", AsyncAtlasRepackCoordinator.RepackReason.DROP);
            clock.set(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS - 1);
            coordinator.update();
            assertEquals(0, executor.queued());
            clock.incrementAndGet();
            coordinator.update();
            assertEquals(1, executor.queued());
            assertFalse(root.child("atlases/.tmp").exists());
            executor.runNext();
            try (var ready = coordinator.pollReadyAsyncPack(); var prepared = ready.takePayload()) {
                var atlas = prepared.outputDir().child("scene.atlas");
                assertTrue(atlas.readString().contains("walk__a1"));
                assertFalse(root.child("atlases/input").exists());
            }
            assertFalse(root.child("atlases/.tmp/scene-gen1").exists());
        } finally {
            coordinator.dispose();
        }
    }

    @Test
    public void cancellationDoesNotReleaseSourcesUntilTheReaderActuallyLeaves() throws Exception {
        var root = project();
        var executor = new ControlledAtlasExecutor();
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var request = inputs.capture(root, "scene");
        var service = new AtlasStudioService(null, (tag, generation, reason) -> {
            if (generation == 1) {
                reading.countDown();
                while (release.getCount() != 0) {
                    try {
                        release.await();
                    } catch (InterruptedException cancelled) {
                        // Model an image decoder that finishes reading despite cancellation.
                    }
                }
            }
            return AtlasStudioService.packAsyncToTemp(request, generation, false, new AtlasPackProgress());
        }, executor, () -> 0L);
        try {
            service.requestAsyncPack("scene");
            service.updateAsyncPack();
            var old = executor.startNext();
            assertTrue(reading.await(10, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, service::beginImport);
            service.requestAsyncPack("scene");
            assertThrows(IllegalStateException.class, service::requireWritableSources);
            release.countDown();
            ControlledAtlasExecutor.join(old);
            assertFalse(root.child("atlases/.tmp/scene-gen1").exists());
            service.applyIfPackReady();
            assertNull(service.lastPackCompletion());
            service.requireWritableSources();
        } finally {
            release.countDown();
            service.disposeAsyncPack();
        }
    }

    @Test
    public void packRequestedDuringImportStartsOnlyAfterReleaseAndFailureAllowsRetry() throws Exception {
        var executor = new ControlledAtlasExecutor();
        var service = new AtlasStudioService(null, (tag, generation, reason) -> {
            throw new IllegalStateException("read failed");
        }, executor, () -> 0L);
        try {
            service.beginImport();
            service.requestAsyncPack("scene");
            service.updateAsyncPack();
            assertTrue(service.isPackRequested());
            assertEquals(0, executor.queued());
            service.endImport();
            service.updateAsyncPack();
            assertEquals(1, executor.queued());
            executor.runNext();
            service.applyIfPackReady();
            assertEquals("read failed", service.lastPackCompletion().failure().getMessage());
            service.beginImport();
            service.endImport();
        } finally {
            service.disposeAsyncPack();
        }
    }

    @Test
    public void authoritativeMembershipKeepsEquivalentRequestsAndSupersedesUndoEvenWhenReady() throws Exception {
        var root = project();
        var request = inputs.capture(root, "scene");
        assertFalse(inputs.select(root, "scene", Set.of(WALK), catalog));
        assertTrue(inputs.isCurrent(request));
        try (var prepared = AtlasStudioService.packAsyncToTemp(request, 1, false, new AtlasPackProgress())) {
            assertTrue(prepared.outputDir().child("scene.atlas").exists());
            assertFalse(inputs.select(root, "scene", Set.of(WALK), catalog));
            assertTrue(inputs.isCurrent(request));
            assertTrue(inputs.select(root, "scene", Set.of(), catalog));
            assertFalse(inputs.isCurrent(request));
            assertTrue(inputs.capture(root, "scene").sources().isEmpty());
        }
        assertFalse(root.child("atlases/.tmp/scene-gen1").exists());
    }

    @Test
    public void missingFrameRetainsMarkerAndOriginalRequestUntilRetry() throws Exception {
        var root = project();
        var request = inputs.capture(root, "scene");
        assertTrue(root.child(WALK).delete());
        var failure = assertThrows(IllegalStateException.class, () ->
                AtlasStudioService.packAsyncToTemp(request, 1, false, new AtlasPackProgress()));
        assertTrue(failure.getMessage(), failure.getMessage().contains("walk__a1_0.png"));
        assertTrue(AtlasStudioService.isRepackRequired(root, "scene"));
        assertFalse(root.child("atlases/.tmp/scene-gen1").exists());
        assertTrue(inputs.isCurrent(request));
        png(root.child(WALK));
        SceneAtlasLoaderService.packSceneAtlas(null, "scene", root, inputs);
        assertFalse(AtlasStudioService.isRepackRequired(root, "scene"));
        assertFalse(inputs.isCurrent(request));
        assertFalse(root.child("atlases/input").exists());
    }

    @Test
    public void animationProjectionRejectsAmbiguousIndicesAndExcludesNestedFiles() throws Exception {
        var root = project();
        png(root.child("orig/walk/nested/extra.png"));
        var paths = new java.util.HashSet<String>();
        SceneAtlasInputService.addSource(root, catalog.findById(1), paths, 1);
        assertEquals(Set.of(WALK), paths);
        png(root.child("orig/walk/walk__a1_0000.PNG"));
        assertThrows(IllegalArgumentException.class, () -> SceneAtlasInputService.addSource(root, catalog.findById(1), paths, 1));
    }

    @Test
    public void projectsAndScenesDoNotShareReferences() throws Exception {
        var root = project();
        assertTrue(inputs.capture(root, "other").sources().isEmpty());
        assertTrue(inputs.capture(new FileHandle(temporary.newFolder()), "scene").sources().isEmpty());
        assertEquals(1, inputs.capture(root, "scene").sources().size());
    }

    private static void png(FileHandle file) throws Exception {
        file.parent().mkdirs();
        javax.imageio.ImageIO.write(new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB), "png", file.file());
    }
}
