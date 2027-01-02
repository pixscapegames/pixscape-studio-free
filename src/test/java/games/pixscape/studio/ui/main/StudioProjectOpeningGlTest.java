package games.pixscape.studio.ui.main;

import games.pixscape.runtime.configuration.AtlasFilter;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.studio.ui.config.ProjectSettingsWindow;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.math.Rectangle;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.ui.SelectBox;
import com.badlogic.gdx.scenes.scene2d.ui.Window;
import com.badlogic.gdx.utils.BufferUtils;
import com.kotcrab.vis.ui.widget.VisProgressBar;
import games.pixscape.studio.configuration.EditorSettings;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.service.StartupDiagnostics;
import games.pixscape.studio.service.StudioGlTestScope;
import games.pixscape.studio.service.atlas.ControlledAtlasExecutor;
import org.junit.Test;

import java.nio.file.Files;

import static games.pixscape.studio.service.AtlasFilterGlCheck.checkFilter;
import static org.junit.Assert.*;

/** Uses the real backend loop, including buffer swaps. No render-thread sleeps, joins or manual render pumping. */
public class StudioProjectOpeningGlTest {
    @Test
    public void firstFrameAfterSceneReactivationContainsThePreparedHudPixels() throws Exception {
        String oldHome = System.getProperty("user.home");
        ProjectConfig previous = ProjectConfig.getInstance();
        FileHandle root = new FileHandle(Files.createTempDirectory("studio-hud-switch").toFile());
        Throwable[] failure = {null};
        try (var scope = new StudioGlTestScope()) {
            System.setProperty("user.home", root.child("home").path());
            ProjectConfig.setInstance(new ProjectConfig());
            com.badlogic.gdx.utils.GdxNativesLoader.load();
            FileHandle project = root.child("fixture/project.json");
            StudioStartupBenchmark.generate(project, 0);
            ProjectConfig cfg = ProjectConfig.ProjectIO.loadProject(project);
            cfg.getCurrentSceneMeta().defaultHudScreenId = "hud/game";
            cfg.createSceneMeta("Other");
            project.parent().child("scenes/scene1.json").copyTo(project.parent().child("scenes/scene2.json"));
            cfg.setCurrentSceneByName("Scene");
            ProjectConfig.ProjectIO.saveProject(cfg, project);
            writeLabelHud(project);
            var config = new Lwjgl3ApplicationConfiguration();
            config.setWindowedMode(1200, 800);
            config.setInitialVisible(false);
            config.disableAudio(true);
            config.useVsync(false);
            config.setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL30, 3, 3);
            org.lwjgl.glfw.GLFW.nglfwSetErrorCallback(0L);
            new Lwjgl3Application(new StudioApplicationAdapter() {
                int frames;
                int state;
                byte[] visible;
                byte[] hidden;
                Object view;

                @Override
                public void create() {
                    super.create();
                    getSceneService().tryOpenProject(project, "test").ifPresent(error -> {
                        throw new AssertionError(error.message(), error.cause());
                    });
                }

                @Override
                public void render() {
                    try {
                        super.render();
                        assertTrue("HUD publication stalled", ++frames < 20000);
                        switch (state) {
                            case 0 -> {
                                view = activeHudView(this);
                                if (view == null) {
                                    return;
                                }
                                visible = hudPixels(this);
                                setSceneHudCompositionVisible("scene1", false);
                            }
                            case 1 -> {
                                hidden = hudPixels(this);
                                setSceneHudCompositionVisible("scene1", true);
                                getSceneService().changeSceneNow("Other");
                            }
                            case 2 -> {
                                assertNull(activeHudView(this));
                                getSceneService().changeSceneNow("Scene");
                            }
                            case 3 -> {
                                byte[] first = hudPixels(this);
                                int changed = 0;
                                for (int i = 0; i < visible.length; i++) {
                                    if (visible[i] != hidden[i]) {
                                        assertEquals("Missing first-frame HUD channel " + i, visible[i], first[i]);
                                        changed++;
                                    }
                                }
                                assertTrue("Label must change visible pixels", changed > 100);
                                assertSame(view, activeHudView(this));
                                setPreviewActive(true);
                            }
                            case 4 -> setPreviewActive(false);
                            case 5 -> {
                                assertSame(view, activeHudView(this));
                                assertArrayEquals(visible, hudPixels(this));
                                var resources = get(view, "resources");
                                var bundle = (AtlasRuntimeService.TextureArrayBundle) get(resources, "textureArrayBundle");
                                int handle = bundle.textureArray.getTextureObjectHandle();
                                assertTrue(Gdx.gl.glIsTexture(handle));
                                assertTrue(getEditorDocumentManager().closeNow(getEditorDocumentManager().activeDocument().key()));
                                assertFalse(Gdx.gl.glIsTexture(handle));
                                Gdx.app.exit();
                            }
                        }
                        state++;
                    } catch (Throwable ex) {
                        failure[0] = ex;
                        Gdx.app.exit();
                    }
                }
            }, config);
        } finally {
            org.lwjgl.glfw.GLFW.nglfwSetErrorCallback(0L);
            ProjectConfig.setInstance(previous);
            System.setProperty("user.home", oldHome);
            root.deleteDirectory();
        }
        if (failure[0] != null) {
            throw new AssertionError("HUD reactivation failed", failure[0]);
        }
    }

    private static byte[] hudPixels(StudioApplicationAdapter studio) throws Exception {
        Rectangle bounds = (Rectangle) get(studio, "sceneHudBoundsLogical");
        return com.badlogic.gdx.utils.ScreenUtils.getFrameBufferPixels(
                (int) bounds.x, (int) bounds.y, (int) bounds.width, (int) bounds.height, false);
    }

    private static Object activeHudView(StudioApplicationAdapter studio) throws Exception {
        Object active = get(get(studio, "sceneHudCompositionRenderer"), "active");
        return active == null ? null : get(active, "view");
    }

    private static void writeLabelHud(FileHandle project) {
        project.parent().child("hud/game.hudscreen").writeString(
                "{\"schemaVersion\":1,\"documentId\":\"hud/game.json\"}", false);
        project.parent().child("hud/game.json").writeString("""
                {"schemaVersion":2,"root":{"id":"title","kind":"LABEL",
                 "actor":{"width":220,"height":48},"label":{"text":"Pixscape 012345"}}}
                """, false);
    }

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
        var initialConfig = ProjectConfig.ProjectIO.loadProject(project);
        initialConfig.sceneAtlasMagFilter = AtlasFilter.Nearest;
        initialConfig.hudAtlasMinFilter = AtlasFilter.Nearest;
        initialConfig.getCurrentSceneMeta().defaultHudScreenId = "hud/game";
        writeLabelHud(project);
        ProjectConfig.ProjectIO.saveProject(initialConfig, project);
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
                            if (activeHudView(this) == null && settled == 0) {
                                return; // Wait for the asynchronously prepared HUD.
                            }
                            exerciseSettings(settled);
                            if (++settled == 19) {
                                // Exercise Recent Projects through its actual menu continuation.
                                assertFalse("Startup must leave all documents clean", hasDirtyEditorDocuments());
                                assertEquals("The fixture has no runtime export",
                                        games.pixscape.studio.service.SceneService.PreviewAction.EXPORT,
                                        getSceneService().previewDecision().action());
                                lastProgress = 0;
                                Object menu = get(this, "topMenuBar");
                                var method = TopMenuBar.class.getDeclaredMethod("openRecentProject", String.class);
                                method.setAccessible(true);
                                method.invoke(menu, project.path());
                                assertTrue("A missing preview export must not block switching clean projects",
                                        getSceneService().isOpeningProject());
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

                private int initialArray;
                private int expected = 6;
                private Object initialHud;
                private Object initialSession;

                private AtlasFilter axis(int mask, int bit) {
                    return (mask & bit) == 0 ? AtlasFilter.Linear : AtlasFilter.Nearest;
                }

                private void checkProject(ProjectConfig cfg) {
                    assertEquals(axis(expected, 8), cfg.sceneAtlasMinFilter);
                    assertEquals(axis(expected, 4), cfg.sceneAtlasMagFilter);
                    assertEquals(axis(expected, 2), cfg.hudAtlasMinFilter);
                    assertEquals(axis(expected, 1), cfg.hudAtlasMagFilter);
                }

                @SuppressWarnings("unchecked")
                private void exerciseSettings(int step) throws Exception {
                    var gpu = getCanvas().getGpuSnapshotManager();
                    var bundle = (AtlasRuntimeService.TextureArrayBundle) get(gpu, "boundSnapshot");
                    var view = activeHudView(this);
                    var resources = get(view, "resources");
                    var hud = (AtlasRuntimeService.TextureArrayBundle) get(resources, "textureArrayBundle");
                    if (step == 0) {
                        initialArray = bundle.textureArray.getTextureObjectHandle();
                        initialHud = hud;
                        initialSession = get(view, "session");
                    }
                    assertEquals(initialArray, bundle.textureArray.getTextureObjectHandle());
                    assertSame(initialHud, hud);
                    assertSame(initialSession, get(view, "session"));
                    checkFilter(hud.textureArray, axis(expected, 2), axis(expected, 1));
                    var pages = (com.badlogic.gdx.utils.Array<com.badlogic.gdx.graphics.Texture>) get(resources, "orderedPages");
                    assertTrue(pages.size > 0);
                    for (var page : pages) {
                        checkFilter(page, axis(expected, 2), axis(expected, 1));
                    }
                    if (step == 18) {
                        return;
                    }
                    var window = new ProjectSettingsWindow(this);
                    getUiStage().addActor(window);
                    // Cancel, failed write, unchanged OK, then a Gray-code walk from LN/NL.
                    int index = step - 2;
                    int next = step < 2 ? 9 : 6 ^ index ^ (index >> 1);
                    String[] keys = {"sceneAtlasMinFilter", "sceneAtlasMagFilter", "hudAtlasMinFilter", "hudAtlasMagFilter"};
                    for (int i = 0; i < keys.length; i++) {
                        var box = (SelectBox<AtlasFilter>) get(window, keys[i]);
                        assertEquals(axis(expected, 8 >> i), box.getSelected());
                        if (axis(next, 8 >> i) != box.getSelected()) {
                            box.setSelected(axis(next, 8 >> i));
                        }
                    }
                    for (int i = 0; i < keys.length; i++) {
                        assertEquals(axis(next, 8 >> i), ((SelectBox<?>) get(window, keys[i])).getSelected());
                    }
                    if (step == 0) {
                        var last = (SelectBox<?>) get(window, "hudAtlasMagFilter");
                        window.validate();
                        last.showScrollPane();
                        var list = last.getScrollPane();
                        assertTrue(list.getY() >= 0);
                        assertTrue(list.getY() + list.getHeight() <= getUiStage().getHeight());
                        assertFalse(list.isScrollY());
                        last.hideScrollPane();
                        window.remove();
                        checkProject(ProjectConfig.getInstance());
                        checkProject(ProjectConfig.ProjectIO.loadProject(project));
                        return;
                    }
                    FileHandle blocked = project.sibling(".project.json.tmp");
                    if (step == 1) {
                        blocked.child("block").writeString("force atomic write failure", false);
                    }
                    var apply = ProjectSettingsWindow.class.getDeclaredMethod("applyAndClose");
                    apply.setAccessible(true);
                    apply.invoke(window);
                    if (step == 1) {
                        blocked.deleteDirectory();
                        assertNotNull(window.getStage());
                        for (Actor actor : getUiStage().getActors().toArray(Actor.class)) {
                            if (actor instanceof Window && actor != window && actor.getZIndex() > window.getZIndex()) {
                                actor.remove();
                            }
                        }
                        window.remove();
                    } else {
                        assertNull(window.getStage());
                        expected = next;
                    }
                    checkProject(ProjectConfig.getInstance());
                    checkProject(ProjectConfig.ProjectIO.loadProject(project));
                }

                private void assertLoadedOnce() throws Exception {
                    assertNotNull(getEditorDocumentManager().activeDocument());
                    assertNull(loadingDialog(this));
                    assertEquals(5, getCanvas().getAtlasService().getAtlas("scene1").getTextures().size);
                    Object gpu = getCanvas().getGpuSnapshotManager();
                    checkProject(ProjectConfig.getInstance());
                    var bundle = (AtlasRuntimeService.TextureArrayBundle) get(gpu, "boundSnapshot");
                    checkFilter(bundle.textureArray, axis(expected, 8), axis(expected, 4));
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
                        checkFilter(texture, axis(expected, 8), axis(expected, 4));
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
