package games.pixscape.studio.mcp;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.OrthographicCamera;
import com.badlogic.gdx.graphics.glutils.HdpiUtils;
import com.badlogic.gdx.math.Matrix4;
import com.badlogic.gdx.utils.viewport.Viewport;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

/** GL producer. The worker exclusively owns the returned bottom-up native ARGB words. */
record CanvasFrame(int[] pixels, Metadata metadata) {
    static final int MAX_PIXELS = 16 * 1024 * 1024;
    record Rect(int x, int y, int width, int height) {}
    record Camera(float x, float y, float zoom) {}
    record Affine(double a, double b, double c, double d, double e, double f) {}
    record Metadata(String sceneRef, long revision, long frameId, Rect viewport, int sourceWidth, int sourceHeight,
                    int pngWidth, int pngHeight, double hdpiX, double hdpiY, Camera camera,
                    Affine worldToPng, long readMicros) {}

    static Rect physical(Viewport viewport) {
        return new Rect(HdpiUtils.toBackBufferX(viewport.getScreenX()),
                HdpiUtils.toBackBufferY(viewport.getScreenY()), HdpiUtils.toBackBufferX(viewport.getScreenWidth()),
                HdpiUtils.toBackBufferY(viewport.getScreenHeight()));
    }

    static Rect verify(Rect actual, Rect expected, int width, int height) {
        if (!actual.equals(expected) || actual.x < 0 || actual.y < 0 || actual.width <= 0 || actual.height <= 0
                || actual.width > width - actual.x || actual.height > height - actual.y) {
            throw new Failure("VIEWPORT_UNAVAILABLE");
        }
        if ((long) actual.width * actual.height > MAX_PIXELS) {
            throw new Failure("CAPTURE_TOO_LARGE");
        }
        return actual;
    }

    static Rect fit(Rect source, int maxWidth, int maxHeight) {
        if (maxWidth < 1 || maxHeight < 1 || maxWidth > 2048 || maxHeight > 2048) {
            throw new Failure("INVALID_DIMENSIONS");
        }
        double scale = Math.min(1, Math.min((double) maxWidth / source.width, (double) maxHeight / source.height));
        return new Rect(0, 0, Math.max(1, (int) Math.round(source.width * scale)),
                Math.max(1, (int) Math.round(source.height * scale)));
    }

    static Affine projection(float[] m, Rect png) {
        // The GL window translation cancels when cropping to the full viewport. PNG rows start at the top.
        double x = png.width / 2.0;
        double y = png.height / 2.0;
        return new Affine(x * m[Matrix4.M00], x * m[Matrix4.M01], x * (1 + (double) m[Matrix4.M03]),
                -y * m[Matrix4.M10], -y * m[Matrix4.M11], y * (1 - (double) m[Matrix4.M13]));
    }

    static CanvasFrame read(Viewport viewport, String scene, long revision, int maxWidth, int maxHeight,
                            Runnable checkDeadline) {
        var graphics = Gdx.graphics;
        if (!(viewport.getCamera() instanceof OrthographicCamera camera)
                || graphics.getWidth() <= 0 || graphics.getHeight() <= 0
                || GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING) != 0
                || GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING) != 0) {
            throw new Failure("VIEWPORT_UNAVAILABLE");
        }
        int[] gl = new int[4];
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, gl);
        var rect = verify(new Rect(gl[0], gl[1], gl[2], gl[3]), physical(viewport),
                graphics.getBackBufferWidth(), graphics.getBackBufferHeight());
        var png = fit(rect, maxWidth, maxHeight);
        int[] pixels = new int[rect.width * rect.height];
        int buffer = GL11.glGetInteger(GL11.GL_READ_BUFFER);
        int pack = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
        int[] params = {GL11.GL_PACK_ALIGNMENT, GL11.GL_PACK_ROW_LENGTH, GL11.GL_PACK_SKIP_ROWS,
                GL11.GL_PACK_SKIP_PIXELS, GL11.GL_PACK_SWAP_BYTES};
        int[] previous = new int[params.length];
        for (int i = 0; i < params.length; i++) {
            previous[i] = GL11.glGetInteger(params[i]);
        }
        long micros;
        try {
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
            GL11.glReadBuffer(GL11.GL_BACK);
            for (int i = 0; i < params.length; i++) {
                GL11.glPixelStorei(params[i], i == 0 ? 4 : 0);
            }
            checkDeadline.run();
            long start = System.nanoTime();
            GL11.glReadPixels(rect.x, rect.y, rect.width, rect.height, GL12.GL_BGRA,
                    GL12.GL_UNSIGNED_INT_8_8_8_8_REV, pixels);
            micros = (System.nanoTime() - start) / 1000;
            if (GL11.glGetError() != GL11.GL_NO_ERROR) {
                throw new Failure("VIEWPORT_UNAVAILABLE");
            }
        } finally {
            for (int i = 0; i < params.length; i++) {
                GL11.glPixelStorei(params[i], previous[i]);
            }
            GL11.glReadBuffer(buffer);
            GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pack);
        }
        return new CanvasFrame(pixels, new Metadata(scene, revision, graphics.getFrameId(), rect,
                rect.width, rect.height, png.width, png.height,
                (double) graphics.getBackBufferWidth() / graphics.getWidth(),
                (double) graphics.getBackBufferHeight() / graphics.getHeight(),
                new Camera(camera.position.x, camera.position.y, camera.zoom),
                projection(camera.combined.val, png), micros));
    }
}
