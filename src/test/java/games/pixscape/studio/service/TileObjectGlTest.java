package games.pixscape.studio.service;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.OrthographicCamera;
import com.badlogic.gdx.graphics.Pixmap;
import games.pixscape.runtime.configuration.PlatformTarget;
import games.pixscape.runtime.engine.PixscapeEngine;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.ui.preview.PreviewWindow;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.Arrays;

import static org.junit.Assert.*;

public class TileObjectGlTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void previewAndDirectRuntimeRenderEveryFrameWithoutDeclarations() throws Exception {
        Assume.assumeTrue("1".equals(System.getenv("PIXSCAPE_DOCUMENT_GL_TEST")));
        var previous = ProjectConfig.getInstance();
        var config = new Lwjgl3ApplicationConfiguration();
        config.setInitialVisible(false);
        config.disableAudio(true);
        config.setWindowedMode(320, 240);
        config.setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL32, 3, 2);
        config.setBackBufferConfig(8, 8, 8, 8, 24, 8, 0);
        Throwable[] failure = new Throwable[1];
        try (var globals = new StudioGlTestScope()) {
            org.lwjgl.glfw.GLFW.nglfwSetErrorCallback(0L);
            new Lwjgl3Application(new ApplicationAdapter() {
                @Override
                public void render() {
                    try {
                        for (boolean animated : new boolean[]{false, true}) {
                            var p = new TileObjectProject(folder.newFolder());
                            p.importMap("Test", "0,0,0", "", animated ? 4 : 2);
                            p.clearDeclarations();
                            p.saveAndRepack();
                            assertFalse(SceneService.isRuntimeExportMissingOrUnusableForPreview(p.cfg));
                            preview(p, animated);
                            direct(p, animated);
                        }
                    } catch (Throwable ex) {
                        failure[0] = ex;
                    } finally {
                        Gdx.app.exit();
                    }
                }
            }, config);
        } finally {
            ProjectConfig.setInstance(previous);
        }
        if (failure[0] != null) throw new AssertionError(failure[0]);
    }

    private static void preview(TileObjectProject p, boolean animated) throws Exception {
        PreviewWindow window = new PreviewWindow(p.output, "Test", null, true);
        try {
            window.create();
            window.resize(320, 240);
            var state = PreviewWindow.class.getDeclaredField("startupState");
            state.setAccessible(true);
            boolean ready = false;
            for (int i = 0; i < 5000 && !"RUNNING".equals(state.get(window).toString()); i++) {
                window.render();
                ready |= "READY".equals(state.get(window).toString());
            }
            assertTrue(ready);
            assertEquals("RUNNING", state.get(window).toString());
            var field = PreviewWindow.class.getDeclaredField("engine");
            field.setAccessible(true);
            sample(p, animated, (PixscapeEngine) field.get(window), window);
        } finally {
            window.dispose();
        }
    }

    private static void direct(TileObjectProject p, boolean animated) throws Exception {
        var engine = new PixscapeEngine().setWorldCamera(new OrthographicCamera())
                .setPlatformTarget(PlatformTarget.DESKTOP_GL30);
        try {
            engine.loadProject(p.output);
            engine.resize(320, 240);
            var load = engine.beginLoadScene("Test");
            for (int i = 0; i < 10000 && !load.isReady() && !load.isFailed(); i++) {
                load.update();
            }
            assertTrue(load.isReady());
            sample(p, animated, engine, null);
        } finally {
            engine.dispose();
        }
    }

    private static void sample(TileObjectProject p, boolean animated, PixscapeEngine engine,
                               PreviewWindow window) throws Exception {
        var camera = engine.getCamera();
        camera.position.set(64, 48, 0);
        camera.zoom = 1;
        camera.update();
        var tiled = engine.api().tiled();
        for (int local : animated ? new int[]{3, 4, 5} : new int[]{1}) {
            var tile = p.tile(local);
            assertEquals(tile.id(), tiled.tile(tile.tilesetId, local).assetId());
            assertEquals(tile.id(), engine.api().assets().region(tile.id()).assetId());
        }
        if (animated) {
            var def = tiled.animations().get(p.animation(3).name);
            assertEquals(2, def.frameCount());
            for (int i = 0; i < 2; i++) {
                assertEquals(p.tile(4 + i).id(), def.frameAssetId(i));
                assertEquals(250, def.frameDurationMs(i));
            }
        }
        // Drive the real Preview frame with a deterministic delta, independent of monitor refresh.
        var renderFrame = PreviewWindow.class.getDeclaredMethod("renderFrame", float.class);
        renderFrame.setAccessible(true);
        int[] rgb = new int[12];
        int changes = 0;
        for (int i = 0; i < rgb.length; i++) {
            if (window != null) {
                renderFrame.invoke(window, 0.1f);
            } else {
                Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT);
                engine.update(0.1f);
                engine.render();
            }
            Pixmap pixel = Pixmap.createFromFrameBuffer(112, 120, 1, 1);
            try {
                rgb[i] = pixel.getPixel(0, 0) >>> 8;
            } finally {
                pixel.dispose();
            }
        }
        System.out.println((window == null ? "Runtime" : "Preview") + " READY " + Arrays.toString(rgb));
        int previous = -1;
        for (int color : rgb) {
            if (animated) {
                int frame = matches(color, 0xffff00) ? 4 : matches(color, 0x00ffff) ? 5 : -1;
                assertTrue(Integer.toHexString(color), frame > 0);
                if (previous > 0 && frame != previous) changes++;
                previous = frame;
            } else {
                assertTrue(Integer.toHexString(color), matches(color, 0x20f020));
            }
        }
        if (animated) assertTrue(changes >= 4);
        assertEquals(GL20.GL_NO_ERROR, Gdx.gl.glGetError());
    }

    private static boolean matches(int actual, int expected) {
        for (int shift = 0; shift <= 16; shift += 8) {
            if (Math.abs(((actual >> shift) & 255) - ((expected >> shift) & 255)) > 1) return false;
        }
        return true;
    }
}
