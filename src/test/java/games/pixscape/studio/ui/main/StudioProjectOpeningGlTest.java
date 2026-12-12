package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.ui.Window;
import com.badlogic.gdx.utils.BufferUtils;
import com.kotcrab.vis.ui.widget.VisProgressBar;
import games.pixscape.studio.configuration.EditorSettings;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.service.StartupDiagnostics;
import games.pixscape.studio.service.StudioGlTestScope;
import games.pixscape.studio.service.atlas.ControlledAtlasExecutor;
import org.junit.Test;

import java.nio.file.Files;

import static org.junit.Assert.*;

/** Uses the real backend loop, including buffer swaps. No render-thread sleeps, joins or manual render pumping. */
public class StudioProjectOpeningGlTest {
    @Test
    public void startupRemainsVisibleThenPublishesOnceAndHandlesReopenFailureAndClose() throws Exception {
        String oldHome = System.getProperty("user.home");
        String oldDiagnostics = System.getProperty(StartupDiagnostics.PROPERTY);
        ProjectConfig previous = ProjectConfig.getInstance();
        FileHandle root = new FileHandle(Files.createTempDirectory("studio-opening-gl").toFile());
        System.setProperty("user.home", root.child("home").path());
        System.setProperty(StartupDiagnostics.PROPERTY, "true");
        ProjectConfig.setInstance(new ProjectConfig());
        com.badlogic.gdx.utils.GdxNativesLoader.load();
        FileHandle project = root.child("fixture/project.json");
        StudioStartupBenchmark.generate(project, 5);
        EditorSettings.load();
        EditorSettings.get().lastProjectPath = project.path();
        EditorSettings.save();
        Throwable[] failure = {null};
        ControlledAtlasExecutor executor = new ControlledAtlasExecutor();
        var config = new Lwjgl3ApplicationConfiguration();
        config.setWindowedMode(1200, 800);
        config.setInitialVisible(false);
        config.disableAudio(true);
        config.useVsync(false);
        config.setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL30, 3, 3);
        try (var scope = new StudioGlTestScope()) {
            org.lwjgl.glfw.GLFW.nglfwSetErrorCallback(0L);
            new Lwjgl3Application(new StudioApplicationAdapter() {
                int frames;
                int blockedFrames;
                int state;
                int settled;
                float lastProgress;
                boolean completed;
                boolean expectedFailure;
                byte[] originalPage;
                com.badlogic.gdx.graphics.GL30 originalGl;
                com.badlogic.gdx.Application originalApp;
                final java.util.concurrent.ConcurrentLinkedQueue<Runnable> lateCallbacks = new java.util.concurrent.ConcurrentLinkedQueue<>();
                final int[] activationFrames = new int[4];
                int cancellationPhase;
                String originalScene;

                @Override
                public void create() {
                    try {
                        super.create();
                        set(getSceneService(), "projectOpenExecutor", executor);
                        assertFalse(getSceneService().isOpeningProject());
                        assertNull(getEditorDocumentManager().activeDocument());
                    } catch (Throwable ex) {
                        failAndExit(ex);
                    }
                }

                @Override
                public void render() {
                    try {
                        super.render();
                        frames++;
                        assertTrue("Scenario must finish, state=" + state, frames < 20000);
                        Window loading = loadingDialog(this);
                        if (state == 1 && getSceneService().isOpeningProject()) {
                            Object request = get(getSceneService(), "opening");
                            Object activation = get(request, "activation");
                            if (activation != null && get(activation, "candidate") != null) {
                                if (activationFrames[0] == 0) {
                                    activationFrames[0] = frames;
                                }
                                if (get(get(request, "prepared"), "uploaded") == null && activationFrames[1] == 0) {
                                    activationFrames[1] = frames;
                                }
                                if (getEditorDocumentManager().activeDocument() != null && activationFrames[2] == 0) {
                                    activationFrames[2] = frames;
                                }
                                if (getSceneService().isProjectSceneReadyForRendering() && activationFrames[3] == 0) {
                                    activationFrames[3] = frames;
                                }
                                if (!getSceneService().isProjectSceneReadyForRendering()) {
                                    assertUiPixels();
                                }
                            }
                        }
                        if (loading != null) {
                            VisProgressBar bar = (VisProgressBar) get(loading, "progressBar");
                            assertTrue("Progress is monotone", bar.getValue() >= lastProgress);
                            lastProgress = bar.getValue();
                            if (getEditorDocumentManager().activeDocument() == null) {
                                assertTrue("No premature 100%", lastProgress < 1);
                            }
                        }
                        if (state == 0 && executor.queued() > 0) {
                            assertNotNull("Loading is visible while CPU work is blocked", loading);
                            assertNull(getEditorDocumentManager().activeDocument());
                            assertUiPixels();
                            var key = new com.badlogic.gdx.scenes.scene2d.InputEvent();
                            key.setType(com.badlogic.gdx.scenes.scene2d.InputEvent.Type.keyDown);
                            key.setKeyCode(com.badlogic.gdx.Input.Keys.ESCAPE);
                            getUiStage().getRoot().fire(key);
                            assertTrue("Commands are intercepted during loading", key.isStopped());
                            assertNotNull(loadingDialog(this));
                            if (++blockedFrames == 12) {
                                executor.startNext();
                                state = 1;
                            }
                        } else if (state == 1 && !getSceneService().isOpeningProject()) {
                            assertLoadedOnce();
                            assertTrue(activationFrames[0] > 0);
                            for (int i = 1; i < activationFrames.length; i++) {
                                assertTrue("Actual UI frames separate context, scene preparation, document and rendering",
                                        activationFrames[i] > activationFrames[i - 1]);
                            }
                            if (++settled == 8) {
                                // Exercise Recent Projects through its actual menu continuation.
                                lastProgress = 0;
                                Object menu = get(this, "topMenuBar");
                                var method = TopMenuBar.class.getDeclaredMethod("openRecentProject", String.class);
                                method.setAccessible(true);
                                method.invoke(menu, project.path());
                                for (Actor actor : getUiStage().getActors()) {
                                    if (actor instanceof com.badlogic.gdx.scenes.scene2d.ui.Dialog dialog
                                            && "Unsaved changes".contentEquals(dialog.getTitleLabel().getText())) {
                                        for (Actor child : dialog.getButtonTable().getChildren()) {
                                            if (child instanceof com.badlogic.gdx.scenes.scene2d.ui.TextButton button
                                                    && "No".contentEquals(button.getText())) {
                                                button.fire(new com.badlogic.gdx.scenes.scene2d.utils.ChangeListener.ChangeEvent());
                                                dialog.remove();
                                                break;
                                            }
                                        }
                                        break;
                                    }
                                }
                                state = 2;
                            }
                        } else if (state == 2 && executor.queued() > 0) {
                            executor.startNext();
                            state = 3;
                        } else if (state == 3 && !getSceneService().isOpeningProject()) {
                            assertLoadedOnce();
                            originalPage = project.parent().child("atlases/scene1-0.png").readBytes();
                            project.parent().child("atlases/scene1-0.png").writeString("broken", false);
                            open();
                            state = 4;
                        } else if (state == 4 && executor.queued() > 0) {
                            executor.startNext();
                            state = 5;
                        } else if (state == 5 && expectedFailure) {
                            assertNull(loading);
                            assertNull(getEditorDocumentManager().activeDocument());
                            assertNull(ProjectConfig.getInstance().projectFileName);
                            project.parent().child("atlases/scene1-0.png").writeBytes(originalPage, false);
                            open();
                            state = 6;
                        } else if (state == 6 && executor.queued() > 0) {
                            executor.startNext();
                            state = 7;
                        } else if (state == 7 && completed) {
                            assertLoadedOnce();
                            originalGl = Gdx.gl30;
                            Gdx.gl30 = (com.badlogic.gdx.graphics.GL30) java.lang.reflect.Proxy.newProxyInstance(
                                    getClass().getClassLoader(), new Class<?>[]{com.badlogic.gdx.graphics.GL30.class},
                                    (proxy, method, args) -> {
                                        if (method.getName().equals("glTexSubImage3D")) {
                                            throw new IllegalStateException("Injected upload failure");
                                        }
                                        return method.invoke(originalGl, args);
                                    });
                            open();
                            state = 8;
                        } else if (state == 8 && executor.queued() > 0) {
                            executor.startNext();
                            state = 9;
                        } else if (state == 9 && expectedFailure) {
                            Gdx.gl30 = originalGl;
                            originalGl = null;
                            assertNull(getEditorDocumentManager().activeDocument());
                            assertNull(loadingDialog(this));
                            open();
                            state = 10;
                        } else if (state == 10 && executor.queued() > 0) {
                            originalApp = Gdx.app;
                            Gdx.app = (com.badlogic.gdx.Application) java.lang.reflect.Proxy.newProxyInstance(
                                    getClass().getClassLoader(), new Class<?>[]{com.badlogic.gdx.Application.class},
                                    (proxy, method, args) -> {
                                        if (method.getName().equals("postRunnable")
                                                && Thread.currentThread().getName().equals("controlled-atlas-worker")) {
                                            lateCallbacks.add((Runnable) args[0]);
                                            return null;
                                        }
                                        return method.invoke(originalApp, args);
                                    });
                            executor.startNext();
                            state = 11;
                        } else if (state == 11) {
                            Object request = get(getSceneService(), "opening");
                            Object prepared = get(request, "prepared");
                            if (prepared != null && !lateCallbacks.isEmpty()) {
                                var atlas = (games.pixscape.studio.service.PreparedAtlasPublication) get(prepared, "atlas");
                                getSceneService().cancelProjectOpening();
                                assertEquals("Cancelled request releases its prepared native pixels", true, get(atlas, "disposed"));
                                Gdx.app = originalApp;
                                originalApp = null;
                                open();
                                state = 12;
                            }
                        } else if (state == 12 && executor.queued() > 0) {
                            executor.startNext();
                            state = 13;
                        } else if (state == 13 && completed) {
                            assertLoadedOnce();
                            Object active = getEditorDocumentManager().activeDocument();
                            Runnable callback;
                            while ((callback = lateCallbacks.poll()) != null) {
                                callback.run();
                            }
                            assertSame("Stale callbacks cannot replace the active document", active,
                                    getEditorDocumentManager().activeDocument());
                            assertFalse(getSceneService().isOpeningProject());
                            assertNull(loadingDialog(this));
                            open();
                            state = 14;
                        } else if (state == 14 && executor.queued() > 0) {
                            executor.startNext();
                            state = 15;
                        } else if (state == 15) {
                            Object request = get(getSceneService(), "opening");
                            Object activation = get(request, "activation");
                            if (activation != null && get(activation, "candidate") != null) {
                                boolean loaded = get(get(request, "prepared"), "uploaded") == null;
                                boolean published = getEditorDocumentManager().activeDocument() != null;
                                boolean cancelNow = cancellationPhase == 0
                                        || (cancellationPhase == 1 && lastProgress >= .94f && !loaded)
                                        || (cancellationPhase == 2 && loaded)
                                        || (cancellationPhase == 3 && published);
                                if (cancelNow) {
                                    var candidate = (games.pixscape.studio.scene.SceneEditorContext) get(activation, "candidate");
                                    getSceneService().cancelProjectOpening();
                                    assertTrue("Partially activated context is disposed on cancellation", candidate.isDisposed());
                                    assertNull(getEditorDocumentManager().activeDocument());
                                    assertNull(loadingDialog(this));
                                    assertNull(ProjectConfig.getInstance().projectFileName);
                                    if (++cancellationPhase < 4) {
                                        open();
                                        state = 14;
                                    } else {
                                        originalScene = project.parent().child("scenes/scene1.json").readString("UTF-8");
                                        project.parent().child("scenes/scene1.json").writeString("{\"entities\":[}", false);
                                        open();
                                        state = 16;
                                    }
                                }
                            }
                        } else if (state == 16 && executor.queued() > 0) {
                            executor.startNext();
                            state = 17;
                        } else if (state == 17 && expectedFailure) {
                            assertNull(getEditorDocumentManager().activeDocument());
                            assertNull(loadingDialog(this));
                            project.parent().child("scenes/scene1.json").writeString(originalScene, false, "UTF-8");
                            open();
                            state = 18;
                        } else if (state == 18 && executor.queued() > 0) {
                            executor.startNext();
                            state = 19;
                        } else if (state == 19 && completed) {
                            assertLoadedOnce();
                            open();
                            state = 20;
                        } else if (state == 20 && executor.queued() > 0) {
                            assertTrue(closeRequested());
                            assertFalse(getSceneService().isOpeningProject());
                            assertNull(loadingDialog(this));
                            state = 21;
                        }
                    } catch (Throwable ex) {
                        failAndExit(ex);
                    }
                }

                private void open() {
                    completed = expectedFailure = false;
                    lastProgress = 0;
                    getSceneService().openProjectWithProgress(project, "regression", () -> completed = true,
                            error -> expectedFailure = true);
                }

                private void assertLoadedOnce() throws Exception {
                    assertNotNull(getEditorDocumentManager().activeDocument());
                    assertNull(loadingDialog(this));
                    assertEquals(5, getCanvas().getAtlasService().getAtlas("scene1").getTextures().size);
                    Object gpu = getCanvas().getGpuSnapshotManager();
                    var method = gpu.getClass().getDeclaredMethod("rebuildCount", String.class);
                    method.setAccessible(true);
                    assertEquals("One publication, no second rebuild in later frames", 1, method.invoke(gpu, "scene1"));
                    assertFalse(getCanvas().getAtlasService().hasAsyncPackQueuedOrRunningFor("scene1"));
                    var counters = StartupDiagnostics.class.getDeclaredField("COUNTS");
                    counters.setAccessible(true);
                    var counts = (java.util.Map<?, ?>) counters.get(null);
                    assertEquals(5L, counts.get("atlas-page-decode"));
                    assertEquals(1L, counts.get("texture-array-allocation"));
                    assertEquals(1L, counts.get("prepared-snapshot-publication"));
                    assertEquals(1L, counts.get("asset-browser-rebuild"));
                    for (var texture : getCanvas().getAtlasService().getAtlas("scene1").getTextures()) {
                        assertTrue(Gdx.gl.glIsTexture(texture.getTextureObjectHandle()));
                    }
                }

                private void failAndExit(Throwable ex) {
                    failure[0] = ex;
                    Gdx.app.exit();
                }

                @Override
                public void dispose() {
                    try {
                        if (originalGl != null) {
                            Gdx.gl30 = originalGl;
                        }
                        if (originalApp != null) {
                            Gdx.app = originalApp;
                        }
                        super.dispose();
                        if (failure[0] == null) {
                            assertEquals(21, state);
                            assertTrue(executor.isShutdown());
                        }
                    } catch (Throwable ex) {
                        failure[0] = ex;
                    }
                }
            }, config);
        } finally {
            org.lwjgl.glfw.GLFW.nglfwSetErrorCallback(0L);
            ProjectConfig.setInstance(previous);
            System.setProperty("user.home", oldHome);
            if (oldDiagnostics == null) {
                System.clearProperty(StartupDiagnostics.PROPERTY);
            } else {
                System.setProperty(StartupDiagnostics.PROPERTY, oldDiagnostics);
            }
            root.deleteDirectory();
        }
        if (failure[0] != null) {
            throw new AssertionError("Project opening regression", failure[0]);
        }
    }

    private static void assertUiPixels() {
        var bytes = BufferUtils.newByteBuffer(Gdx.graphics.getWidth() * 40 * 4);
        Gdx.gl.glReadPixels(0, Gdx.graphics.getHeight() - 40, Gdx.graphics.getWidth(), 40,
                GL20.GL_RGBA, GL20.GL_UNSIGNED_BYTE, bytes);
        int first = bytes.getInt(0);
        boolean different = false;
        for (int i = 4; i < bytes.capacity(); i += 4) {
            different |= bytes.getInt(i) != first;
        }
        assertTrue("Toolbar/menu pixels must be present, not a blank window", different);
    }

    private static Window loadingDialog(StudioApplicationAdapter studio) {
        Window result = null;
        for (Actor actor : studio.getUiStage().getActors()) {
            if (actor instanceof Window window && "Loading project".contentEquals(window.getTitleLabel().getText())) {
                assertNull("Only one loading dialog", result);
                result = window;
            }
        }
        return result;
    }

    static Object get(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                var field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
