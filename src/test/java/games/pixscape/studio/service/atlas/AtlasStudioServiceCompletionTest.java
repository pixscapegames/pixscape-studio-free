package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.headless.HeadlessApplication;
import com.badlogic.gdx.backends.headless.HeadlessApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class AtlasStudioServiceCompletionTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @BeforeClass
    public static void app() {
        if (Gdx.app == null) new HeadlessApplication(new ApplicationAdapter() {
        },
                new HeadlessApplicationConfiguration());
    }

    @Test
    public void unloadingRejectsLatePacksAndReleasesUnclaimedResultsWithoutStoppingTheExecutor() throws Exception {
        ControlledAtlasExecutor executor = new ControlledAtlasExecutor();
        FileHandle root = new FileHandle(temporaryFolder.newFolder("packs"));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        AtlasStudioService service = new AtlasStudioService(null, (tag, generation, reason) -> {
            FileHandle output = root.child(".tmp/gen" + generation);
            output.mkdirs();
            if (generation == 1) {
                started.countDown();
                try {
                    finish.await();
                } catch (InterruptedException ignored) {
                    // A packer may consume the interrupt and still return a result.
                }
            }
            return new AtlasStudioService.ScenePrepared(tag, output, null, null);
        }, executor, () -> 0L);
        try {
            service.inputService().select(root, "scene1", java.util.Set.of("walk.png"),
                    new games.pixscape.studio.asset.AssetMetaDatabase());
            service.requestAsyncPack("scene1");
            service.updateAsyncPack();
            Thread worker = executor.startNext();
            assertTrue(started.await(10, TimeUnit.SECONDS));
            service.unloadAll();
            finish.countDown();
            ControlledAtlasExecutor.join(worker);
            assertFalse(root.child(".tmp/gen1").exists());
            assertFalse(service.hasAsyncPackQueuedOrRunningFor(null));
            assertFalse(service.isPublicationPending("scene1"));
            assertTrue(service.inputService().capture(root, "scene1").sources().isEmpty());

            service.requestAsyncPack("scene1");
            service.updateAsyncPack();
            executor.runNext();
            FileHandle ready = root.child(".tmp/gen" + service.currentPackGeneration());
            assertTrue(ready.exists());
            service.unloadAll();
            assertFalse(ready.exists());
            assertFalse(service.hasAsyncPackQueuedOrRunningFor(null));
            assertNull(service.currentPackSceneTag());
        } finally {
            finish.countDown();
            service.disposeAsyncPack();
        }
    }

    @Test
    public void workerAndInvalidPublicationFailuresNeverBecomeSuccessOrRepackLoops()
            throws Exception {
        ControlledAtlasExecutor executor = new ControlledAtlasExecutor();
        FileHandle output = new FileHandle(temporaryFolder.newFolder("output"));
        AtlasStudioService service = new AtlasStudioService(null, (tag, generation, reason) -> {
            if (generation == 1 || generation == 4) {
                throw new IllegalStateException("worker failed");
            }
            return new AtlasStudioService.ScenePrepared(tag, output.child("gen" + generation),
                    null, null);
        }, executor, () -> 0L);
        try {
            for (long generation = 1; generation <= 2; generation++) {
                assertEquals(generation, service.requestAsyncPack("scene",
                        AsyncAtlasRepackCoordinator.RepackReason.SAVE));
                service.updateAsyncPack();
                executor.runNext();
                service.applyIfPackReady();
                assertEquals(generation, service.lastPackCompletion().generation());
                assertNotNull(service.lastPackCompletion().failure());
                assertFalse(service.hasAsyncPackQueuedOrRunningFor("scene"));
            }

            assertEquals(3, service.requestAsyncPack("scene",
                    AsyncAtlasRepackCoordinator.RepackReason.SAVE));
            service.updateAsyncPack();
            executor.runNext();
            service.requestAsyncPack("scene");
            service.applyIfPackReady();
            assertEquals(4, service.currentPackGeneration());
            assertTrue(service.hasAsyncPackQueuedOrRunningFor("scene"));
            assertEquals(2, service.lastPackCompletion().generation());
            service.updateAsyncPack();
            executor.runNext();
            service.applyIfPackReady();
            assertEquals(4, service.lastPackCompletion().generation());
            assertNotNull(service.lastPackCompletion().failure());
            assertFalse(service.hasAsyncPackQueuedOrRunningFor("scene"));
            assertEquals(0, executor.queued());
        } finally {
            service.disposeAsyncPack();
        }
    }
}
