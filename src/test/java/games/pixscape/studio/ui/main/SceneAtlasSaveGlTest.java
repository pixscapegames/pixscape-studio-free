package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.scenes.scene2d.ui.Label;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.studio.configuration.EditorSettings;
import games.pixscape.studio.service.atlas.AsyncAtlasRepackCoordinator;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

/** Real save steps, worker and GL publication, with the application runnable queue driven one frame at a time. */
public class SceneAtlasSaveGlTest {
    private enum Arrival {
        QUEUED, ACTIVE, READY, PUBLISHED_DURING_SAVE, DISABLED, FAILED
    }

    @Test
    public void saveJoinsEachStageAndReportsWorkerFailureOnce() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("atlas-save"));
            var db = games.pixscape.studio.asset.AssetMetaDatabase.load(file.parent().child("assets.json"));
            String region = "leaf__a" + db.nextId();
            addImage(file.parent(), region, 20, 20);
            open(studio, file);
            var canvas = studio.getCanvas();
            int sprite = canvas.getEditorOps().createStandaloneSprite(region + ".png", 30, 50);
            SceneClipboardGlTest.awaitAtlas(studio);
            studio.getSceneEditorContext().selectionService().selectOnly(sprite);
            assertTrue(canvas.getClipboardService().copySelection());
            studio.getSceneService().createNewScene("Destination");
            var context = studio.getSceneEditorContext();
            int object = studio.getCanvas().getEditorOps().createGameObject(50, 80);
            studio.getSceneService().saveProjectAndCurrentScene();
            for (Arrival arrival : Arrival.values()) {
                var atlas = studio.getCanvas().getAtlasService();
                String tag = context.sceneIdentity();
                long revision = atlas.publicationRevision(tag);
                long before = atlas.currentPackGeneration();
                if (arrival == Arrival.ACTIVE) {
                    assertTrue(canvas.getClipboardService().paste());
                    studio.render(); // Clipboard visuals are published after ECS subscriptions settle.
                } else if (arrival != Arrival.DISABLED) {
                    atlas.requestAsyncPack(tag, AsyncAtlasRepackCoordinator.RepackReason.DROP);
                }
                long generation = atlas.currentPackGeneration();
                boolean disabled = arrival == Arrival.DISABLED;
                assertEquals(disabled ? before : before + 1, generation);
                var coordinator = (AsyncAtlasRepackCoordinator<?>) field(atlas, "repackCoordinator");
                var release = new CountDownLatch(arrival == Arrival.ACTIVE ? 1 : 0);
                var prepared = new CountDownLatch(1);
                var executions = new AtomicInteger();
                if (!disabled) {
                    intercept(coordinator, prepared, release, executions, arrival);
                }
                var position = context.world().getMapper(TransformComponent.class).get(object);
                position.x = 12345 + arrival.ordinal();
                var calls = new ConcurrentLinkedQueue<Runnable>();
                Application app = Gdx.app;
                boolean autoRepack = EditorSettings.get().autoRepackAtlases;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
                try {
                    EditorSettings.get().autoRepackAtlases = !disabled;
                    Gdx.app = (Application) Proxy.newProxyInstance(Application.class.getClassLoader(),
                            new Class<?>[]{Application.class}, (proxy, method, args) -> {
                                if (method.getName().equals("postRunnable")) {
                                    calls.add((Runnable) args[0]);
                                    return null;
                                }
                                return method.invoke(app, args);
                            });
                    if (arrival == Arrival.READY || arrival == Arrival.ACTIVE || arrival == Arrival.PUBLISHED_DURING_SAVE) {
                        do {
                            atlas.updateAsyncPack();
                            studio.getUiStage().act(.016f);
                            assertTrue("Preparation timed out", System.nanoTime() < deadline);
                        } while (prepared.getCount() != 0 || (arrival != Arrival.ACTIVE && atlas.isPackInProgress()));
                    }
                    var success = new AtomicInteger();
                    var failure = new AtomicReference<Throwable>();
                    studio.getSceneService().saveProjectAndCurrentSceneWithProgress(studio.getUiStage(),
                            success::incrementAndGet, error -> assertTrue(failure.compareAndSet(null, error)));
                    if (arrival == Arrival.PUBLISHED_DURING_SAVE) {
                        atlas.applyIfPackReady();
                        assertEquals(revision + 1, atlas.publicationRevision(tag));
                    }
                    boolean observed = false;
                    do {
                        for (int count = calls.size(); count > 0; count--) {
                            calls.remove().run();
                        }
                        studio.getUiStage().act(.016f);
                        for (var actor : studio.getUiStage().getActors()) {
                            if (actor instanceof SaveProgressDialog dialog) {
                                var message = ((Label) field(dialog, "messageLabel")).getText().toString();
                                if (message.equals("Publishing atlas...")) {
                                    observed = true;
                                    release.countDown();
                                }
                                if (disabled && message.equals("Atlas packing skipped")) {
                                    observed = true;
                                }
                            }
                        }
                        assertTrue("Save timed out at " + arrival, System.nanoTime() < deadline);
                    } while (success.get() == 0 && failure.get() == null);
                    assertEquals(disabled ? 0 : 1, executions.get());
                    assertEquals(generation, atlas.currentPackGeneration());
                    assertNull(atlas.packProgress(context, generation));
                    if (arrival == Arrival.FAILED) {
                        assertNotNull(failure.get());
                        assertEquals(0, success.get());
                        assertEquals(revision, atlas.publicationRevision(tag));
                    } else {
                        assertNull(failure.get());
                        assertEquals(1, success.get());
                        assertEquals(disabled ? revision : revision + 1, atlas.publicationRevision(tag));
                        assertEquals(generation, atlas.lastPackCompletion().generation());
                        assertTrue(file.parent().child("scenes/" + tag + ".json").readString().contains(
                                Integer.toString((int) position.x)));
                    }
                    if (arrival == Arrival.ACTIVE) {
                        assertTrue("No further worker callback was available", observed);
                    }
                    if (disabled) {
                        assertTrue("Expected disabled atlas step", observed);
                    }
                } finally {
                    release.countDown();
                    EditorSettings.get().autoRepackAtlases = autoRepack;
                    Gdx.app = app;
                }
            }
        });
    }

    // Wrap the actual captured runner in the test only. The worker can pause after its last
    // progress update, before the coordinator makes the artifact available to GL.
    @SuppressWarnings("unchecked")
    private static <T extends AutoCloseable> void intercept(AsyncAtlasRepackCoordinator<T> coordinator,
                                                          CountDownLatch prepared, CountDownLatch release,
                                                          AtomicInteger executions, Arrival arrival) throws Exception {
        var runner = (AsyncAtlasRepackCoordinator.PackRunner<T>) field(coordinator, "requestedRunner");
        var slot = coordinator.getClass().getDeclaredField("requestedRunner");
        slot.setAccessible(true);
        slot.set(coordinator, (AsyncAtlasRepackCoordinator.PackRunner<T>) (tag, generation, reason) -> {
            executions.incrementAndGet();
            if (arrival == Arrival.FAILED) {
                throw new IllegalStateException("Controlled packing failure");
            }
            T artifact = runner.pack(tag, generation, reason);
            prepared.countDown();
            if (!release.await(30, TimeUnit.SECONDS)) {
                artifact.close();
                throw new IllegalStateException("Save failed to observe progress");
            }
            return artifact;
        });
    }
}
