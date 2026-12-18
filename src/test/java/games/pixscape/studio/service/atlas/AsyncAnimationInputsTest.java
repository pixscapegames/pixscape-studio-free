package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.headless.HeadlessApplication;
import com.badlogic.gdx.backends.headless.HeadlessApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.image.BufferedImage;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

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

    @Test
    public void requestAndProductionDebounceDoNoCopiesAndWorkerOwnsPreparation() throws Exception {
        FileHandle project = project("project");
        var inputs = new SceneAtlasInputService();
        inputs.deferAnimationInput(project, "scene", "orig/walk");
        var clock = new AtomicLong();
        var executor = new ControlledAtlasExecutor();
        Thread caller = Thread.currentThread();
        var worker = new AtomicReference<Thread>();
        var coordinator = coordinator(inputs, project, executor, clock, worker);
        try {
            coordinator.requestAsyncPack("scene", AsyncAtlasRepackCoordinator.RepackReason.DROP);
            assertFalse(live(project).child("walk__a1_0.png").exists());
            clock.set(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS - 1);
            coordinator.update();
            assertEquals(0, executor.queued());
            clock.incrementAndGet();
            coordinator.update();
            assertNull(worker.get());
            executor.runNext();
            assertNotSame(caller, worker.get());
            try (var ready = coordinator.pollReadyAsyncPack(); var prepared = ready.takePayload()) {
                assertTrue(prepared.candidate.child("walk__a1_0.png").exists());
                assertFalse(live(project).child("walk__a1_0.png").exists());
            }
        } finally {
            coordinator.dispose();
        }
    }

    @Test
    public void cancelledWorkerCannotTouchSuccessorInputsEvenIfItIgnoresInterrupt() throws Exception {
        FileHandle project = project("project");
        var inputs = new SceneAtlasInputService();
        inputs.deferAnimationInput(project, "scene", "orig/walk");
        var executor = new ControlledAtlasExecutor();
        var clock = new AtomicLong();
        var oldReady = new CountDownLatch(1);
        var releaseOld = new CountDownLatch(1);
        var oldCandidate = new AtomicReference<FileHandle>();
        var coordinator = new AsyncAtlasRepackCoordinator<SceneAtlasInputService.PreparedInputs>(
                new AsyncAtlasRepackCoordinator.PackRunner<>() {
                    public AsyncAtlasRepackCoordinator.PackRunner<SceneAtlasInputService.PreparedInputs> capture(String tag, long requestedGeneration) {
                        var request = inputs.capture(project, tag);
                        return (target, generation, reason) -> {
                            var prepared = SceneAtlasInputService.prepare(request);
                            if (generation == 1) {
                                oldCandidate.set(prepared.candidate);
                                oldReady.countDown();
                                boolean released = false;
                                while (!released) {
                                    try {
                                        released = releaseOld.await(10, TimeUnit.SECONDS);
                                        if (!released) throw new IllegalStateException("Test worker timed out");
                                    } catch (InterruptedException ignored) {
                                        // Simulate a packer that finishes CPU work after cancellation.
                                    }
                                }
                            }
                            return prepared;
                        };
                    }
                    public SceneAtlasInputService.PreparedInputs pack(String tag, long generation, AsyncAtlasRepackCoordinator.RepackReason reason) {
                        throw new AssertionError("Uncaptured request");
                    }
                }, executor, clock::get, 0);
        Thread old = null;
        try {
            coordinator.requestAsyncPack("scene", AsyncAtlasRepackCoordinator.RepackReason.DROP);
            coordinator.update();
            old = executor.startNext();
            assertTrue(oldReady.await(10, TimeUnit.SECONDS));
            inputs.deferAnimationInput(project, "scene", "orig/run");
            coordinator.requestAsyncPack("scene", AsyncAtlasRepackCoordinator.RepackReason.DROP);
            coordinator.update();
            executor.runNext();
            releaseOld.countDown();
            old.join(10000);
            assertFalse(old.isAlive());
            assertFalse(oldCandidate.get().exists());
            try (var ready = coordinator.pollReadyAsyncPack(); var prepared = ready.takePayload()) {
                assertEquals(2, ready.generation());
                assertTrue(prepared.candidate.child("walk__a1_0.png").exists());
                assertTrue(prepared.candidate.child("run__a2_0.png").exists());
                assertFalse(live(project).child("run__a2_0.png").exists());
            }
        } finally {
            releaseOld.countDown();
            if (old != null) old.join(10000);
            coordinator.dispose();
        }
    }

    @Test
    public void unchangedSaveKeepsQueuedRunningAndReadyInputsCurrent() throws Exception {
        FileHandle project = project("unchanged");
        var inputs = new SceneAtlasInputService();
        var cfg = new ProjectConfig();
        var required = Set.of("orig/walk/walk__a1_0.png");
        inputs.syncSceneAtlasInput(cfg, "scene", project, required, null);
        var request = inputs.capture(project, "scene");
        assertFalse(inputs.syncSceneAtlasInput(cfg, "scene", project, required, null).changed());
        assertTrue(inputs.isCurrent(request));
        try (var prepared = SceneAtlasInputService.prepare(request)) {
            assertFalse(inputs.syncSceneAtlasInput(cfg, "scene", project, required, null).changed());
            assertTrue(inputs.isCurrent(request));
            assertTrue(prepared.filesCurrent());

            var source = project.child(required.iterator().next());
            long stamp = source.lastModified();
            byte[] replacement = source.readBytes();
            replacement[replacement.length - 1] ^= 1;
            source.writeBytes(replacement, false);
            assertTrue(source.file().setLastModified(stamp));
            assertTrue(inputs.syncSceneAtlasInput(cfg, "scene", project, required, null).changed());
            assertFalse(inputs.isCurrent(request));
            var changed = inputs.capture(project, "scene");
            assertFalse(inputs.syncSceneAtlasInput(cfg, "scene", project, required, null).changed());
            assertTrue(inputs.isCurrent(changed));
            assertTrue(inputs.syncSceneAtlasInput(cfg, "scene", project, Set.of(), null).changed());
            assertFalse(inputs.isCurrent(changed));
        }
    }

    @Test
    public void savePreservesCapturedAnimationButRejectsAdditionalRequestsAndUndo() throws Exception {
        FileHandle project = project("deferred");
        var inputs = new SceneAtlasInputService();
        var cfg = new ProjectConfig();
        inputs.syncSceneAtlasInput(cfg, "scene", project, Set.of(), null);
        inputs.deferAnimationInput(project, "scene", "orig/walk");
        var request = inputs.capture(project, "scene");
        try (var prepared = SceneAtlasInputService.prepare(request)) {
            var required = Set.of("orig/walk/walk__a1_0.png");
            assertFalse(inputs.syncSceneAtlasInput(cfg, "scene", project, required, null, request).changed());
            assertTrue(inputs.isCurrent(request));
            assertTrue(prepared.filesCurrent());
            assertTrue(prepared.candidate.child("walk__a1_0.png").exists());
            assertFalse(live(project).child("walk__a1_0.png").exists());
            var frame = project.child("orig/walk/walk__a1_0.png");
            long stamp = frame.lastModified();
            byte[] replacement = frame.readBytes();
            replacement[replacement.length - 1] ^= 1;
            frame.writeBytes(replacement, false);
            assertTrue(frame.file().setLastModified(stamp));
            assertFalse(prepared.filesCurrent());
            assertTrue(inputs.deferAnimationInput(project, "scene", "orig/run"));
            assertFalse(inputs.isCurrent(request));
            var next = inputs.capture(project, "scene");
            assertTrue(inputs.syncSceneAtlasInput(cfg, "scene", project, required, null, next).changed());
            assertFalse(inputs.isCurrent(next));
            assertTrue(live(project).child("walk__a1_0.png").exists());
            assertTrue(inputs.capture(project, "scene").animations().isEmpty());
        }
    }

    @Test
    public void normalPixelsAndManifestInvalidateOnceWithoutChangingColorCount() throws Exception {
        FileHandle project = project("normal");
        var inputs = new SceneAtlasInputService();
        var cfg = new ProjectConfig();
        var db = new AssetMetaDatabase();
        var tile = (TileAssetMeta) db.registerIfAbsent(AssetType.TILE, "tiles/tile", "tile.png", AssetMeta.AssetScope.USER);
        tile.normalSourceRelPath = "normal.png";
        png(project.child("tile.png"));
        png(project.child("normal.png"));
        var required = Set.of("tile.png");
        inputs.syncSceneAtlasInput(cfg, "scene", project, required, db);
        var request = inputs.capture(project, "scene");
        var image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(1, 1, 0xff8080ff);
        javax.imageio.ImageIO.write(image, "png", project.child("normal.png").file());
        assertTrue(inputs.syncSceneAtlasInput(cfg, "scene", project, required, db).changed());
        assertFalse(inputs.isCurrent(request));
        var refreshed = inputs.capture(project, "scene");
        assertFalse(inputs.syncSceneAtlasInput(cfg, "scene", project, required, db).changed());
        assertTrue(inputs.isCurrent(refreshed));
        NormalAtlasPackingService.input(live(project)).child("sources.tsv").writeString("stale", false);
        assertTrue(inputs.syncSceneAtlasInput(cfg, "scene", project, required, db).changed());
        assertFalse(inputs.isCurrent(refreshed));
        assertFalse(inputs.syncSceneAtlasInput(cfg, "scene", project, required, db).changed());
    }

    @Test
    public void authoritativeMembershipSupersedesDeferredInputs() throws Exception {
        FileHandle project = project("project");
        var inputs = new SceneAtlasInputService();
        inputs.deferAnimationInput(project, "scene", "orig/walk");
        var request = inputs.capture(project, "scene");
        try (var obsolete = SceneAtlasInputService.prepare(request)) {
            // Authoritative Save/Preview collection after Undo excludes the removed animation.
            var result = inputs.syncSceneAtlasInput(new ProjectConfig(), "scene", project, Set.of(), null);
            assertTrue("Save must supersede a pending pack even if no live frames needed deletion", result.changed());
            assertFalse(inputs.isCurrent(request));
            try (var current = SceneAtlasInputService.prepare(inputs.capture(project, "scene"))) {
                assertFalse(current.candidate.child("walk__a1_0.png").exists());
            }
        }
    }

    @Test
    public void animationInputsExcludeNestedPngsAndPreserveRootFrames() throws Exception {
        FileHandle project = project("project");
        FileHandle rootFrame = project.child("orig/walk/walk__a1_0.png");
        FileHandle nestedFrame = project.child("orig/walk/zz-backup/walk__a1_0.png");
        nestedFrame.parent().mkdirs();
        nestedFrame.writeString("must not be read as an animation frame", false);
        png(project.child("orig/walk/zz-backup/extra.png"));
        FileHandle upperCase = project.child("orig/walk/walk__a1_1.PNG");
        png(upperCase);
        var inputs = new SceneAtlasInputService();
        inputs.deferAnimationInput(project, "scene", "orig/walk");
        try (var prepared = SceneAtlasInputService.prepare(inputs.capture(project, "scene"))) {
            assertArrayEquals(rootFrame.readBytes(), prepared.candidate.child(rootFrame.name()).readBytes());
            assertArrayEquals(upperCase.readBytes(), prepared.candidate.child(upperCase.name()).readBytes());
            assertFalse(prepared.candidate.child("extra.png").exists());
            nestedFrame.writeString("ignored edit", false);
            assertTrue("Ignored subdirectories cannot invalidate an animation generation", prepared.filesCurrent());
            png(project.child("orig/walk/walk__a1_2.png"));
            assertFalse("A new direct frame must invalidate the captured generation", prepared.filesCurrent());
        }
    }

    @Test
    public void publicationRollbackAndPackFailurePreserveLiveInputsAndRetryRequests() throws Exception {
        FileHandle project = project("project");
        var inputs = new SceneAtlasInputService();
        inputs.deferAnimationInput(project, "scene", "orig/walk");
        var request = inputs.capture(project, "scene");
        try (var prepared = SceneAtlasInputService.prepare(request)) {
            try (var publication = prepared.publish()) {
                assertTrue(live(project).child("walk__a1_0.png").exists());
                // Failed atlas/GPU acceptance closes without committing.
            }
            assertFalse(live(project).child("walk__a1_0.png").exists());
        }
        assertEquals(Set.of("orig/walk"), inputs.capture(project, "scene").animations());
        try (var retry = SceneAtlasInputService.prepare(request); var publication = retry.publish()) {
            publication.commit();
            inputs.published(request);
        }
        assertTrue(live(project).child("walk__a1_0.png").exists());
        assertTrue(inputs.capture(project, "scene").animations().isEmpty());
    }

    @Test
    public void missingAnimationCleansCandidateAndRetainsRequestForRetry() throws Exception {
        FileHandle project = project("project");
        var inputs = new SceneAtlasInputService();
        inputs.deferAnimationInput(project, "scene", "orig/missing");
        assertThrows(IllegalStateException.class, () -> SceneAtlasInputService.prepare(inputs.capture(project, "scene")));
        assertEquals(0, live(project).parent().child(".tmp").list().length);
        assertEquals(Set.of("orig/missing"), inputs.capture(project, "scene").animations());
        assertFalse(live(project).child("walk__a1_0.png").exists());
    }

    @Test
    public void projectsAndScenesDoNotShareDeferredRequests() throws Exception {
        FileHandle first = project("first"), second = project("second");
        var inputs = new SceneAtlasInputService();
        inputs.deferAnimationInput(first, "scene", "orig/walk");
        assertTrue(inputs.capture(second, "scene").animations().isEmpty());
        assertTrue(inputs.capture(first, "another").animations().isEmpty());
        assertEquals(Set.of("orig/walk"), inputs.capture(first, "scene").animations());
    }

    @Test
    public void changesToSourcesOrLiveInputsRejectPreparedGeneration() throws Exception {
        FileHandle project = project("project");
        var inputs = new SceneAtlasInputService();
        inputs.deferAnimationInput(project, "scene", "orig/walk");
        try (var prepared = SceneAtlasInputService.prepare(inputs.capture(project, "scene"))) {
            assertTrue(prepared.filesCurrent());
            png(project.child("orig/walk/walk__a1_1.png"));
            assertFalse(prepared.filesCurrent());
        }
        try (var prepared = SceneAtlasInputService.prepare(inputs.capture(project, "scene"))) {
            png(live(project).child("new-image.png"));
            assertFalse(prepared.filesCurrent());
        }
    }

    private static AsyncAtlasRepackCoordinator<SceneAtlasInputService.PreparedInputs> coordinator(
            SceneAtlasInputService inputs, FileHandle project, ControlledAtlasExecutor executor,
            AtomicLong clock, AtomicReference<Thread> worker) {
        return new AsyncAtlasRepackCoordinator<>(new AsyncAtlasRepackCoordinator.PackRunner<>() {
            public AsyncAtlasRepackCoordinator.PackRunner<SceneAtlasInputService.PreparedInputs> capture(String tag, long requestedGeneration) {
                var request = inputs.capture(project, tag);
                return (target, generation, reason) -> {
                    worker.set(Thread.currentThread());
                    return SceneAtlasInputService.prepare(request);
                };
            }
            public SceneAtlasInputService.PreparedInputs pack(String tag, long generation, AsyncAtlasRepackCoordinator.RepackReason reason) {
                throw new AssertionError("Uncaptured request");
            }
        }, executor, clock::get, AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
    }

    private FileHandle project(String name) throws Exception {
        FileHandle project = new FileHandle(temporary.newFolder(name));
        live(project).mkdirs();
        AtlasInputFileSync.ensureInternalWhitePixel(live(project));
        png(project.child("orig/walk/walk__a1_0.png"));
        png(project.child("orig/run/run__a2_0.png"));
        return project;
    }

    private static FileHandle live(FileHandle project) {
        return project.child("atlases/input/scene");
    }

    private static void png(FileHandle file) throws Exception {
        file.parent().mkdirs();
        javax.imageio.ImageIO.write(new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB), "png", file.file());
    }
}
