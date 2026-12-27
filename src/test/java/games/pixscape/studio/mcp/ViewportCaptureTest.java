package games.pixscape.studio.mcp;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.headless.mock.graphics.MockGraphics;
import com.badlogic.gdx.utils.viewport.Viewport;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.mcp.CanvasFrame.Rect;
import io.modelcontextprotocol.spec.McpSchema.ImageContent;
import games.pixscape.studio.service.CanvasView;
import org.junit.Test;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.Base64;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class ViewportCaptureTest {
    private Rect simulatedViewport(double density) {
        var previous = Gdx.graphics;
        try {
            Gdx.graphics = new MockGraphics() {
                public int getWidth() {
                    return 1200;
                }

                public int getHeight() {
                    return 800;
                }

                public int getBackBufferWidth() {
                    return (int) (1200 * density);
                }

                public int getBackBufferHeight() {
                    return (int) (800 * density);
                }
            };
            var viewport = new Viewport() {};
            viewport.setScreenBounds(101, 53, 800, 600);
            return CanvasFrame.physical(viewport);
        } finally {
            Gdx.graphics = previous;
        }
    }

    @Test
    public void physicalViewportAndTopLeftProjectionIncludeOnlyOneDensityConversion() {
        for (double density : new double[]{1, 1.25, 1.5, 2}) {
            int w = (int) (800 * density);
            int h = (int) (600 * density);
            var rect = new Rect((int) (101 * density), (int) (53 * density), w, h);
            assertSame(rect, CanvasFrame.verify(rect, simulatedViewport(density), w + rect.x(), h + rect.y()));
            var png = CanvasFrame.fit(rect, 640, 720);
            assertEquals(new Rect(0, 0, 640, 480), png);
            var m = new float[16];
            m[0] = 2f / 800;
            m[5] = 2f / 600;
            m[12] = -1;
            m[13] = -1;
            var affine = CanvasFrame.projection(m, png);
            assertEquals(80, affine.a() * 100 + affine.c(), .001);
            assertEquals(400, affine.e() * 100 + affine.f(), .001);
            assertThrows(Failure.class, () -> CanvasFrame.verify(rect, png, 4096, 4096));
            assertThrows(Failure.class, () -> CanvasFrame.verify(rect, rect, w, h));
        }
    }

    @Test
    public void reducedPngEdgesMatchLiveWorldBoundsAcrossDensities() {
        com.badlogic.gdx.utils.GdxNativesLoader.load();
        var camera = new com.badlogic.gdx.graphics.OrthographicCamera(800, 600);
        var viewport = new com.badlogic.gdx.utils.viewport.ScreenViewport(camera);
        viewport.setScreenBounds(101, 53, 800, 600);
        camera.zoom = .5f;
        camera.position.set(-170, 212, 0);
        camera.update();
        var view = new CanvasView(viewport, () -> new com.badlogic.gdx.math.Rectangle(130, 53, 450, 580),
                pose -> fail());
        var bounds = view.read().canvas().world();
        for (double density : new double[]{1, 1.25, 1.5, 2}) {
            var png = CanvasFrame.fit(simulatedViewport(density), 411, 320);
            var matrix = CanvasFrame.projection(camera.combined.val, png);
            for (int i = 0; i < 4; i++) {
                boolean right = (i & 1) != 0;
                boolean top = (i & 2) != 0;
                double x = right ? bounds.maxX() : bounds.minX();
                double y = top ? bounds.maxY() : bounds.minY();
                assertEquals(right ? png.width() : 0, matrix.a() * x + matrix.b() * y + matrix.c(), .0001);
                assertEquals(top ? 0 : png.height(), matrix.d() * x + matrix.e() * y + matrix.f(), .0001);
            }
        }
    }

    @Test
    public void inputAndReadbackLimitsAreCheckedBeforeAllocation() {
        var rect = new Rect(0, 0, 640, 300);
        assertEquals(rect, CanvasFrame.fit(rect, 1280, 720));
        assertThrows(Failure.class, () -> CanvasFrame.fit(rect, 0, 32));
        assertThrows(Failure.class, () -> CanvasFrame.fit(rect, 2048, 2049));
        var huge = new Rect(0, 0, 100000, 100000);
        assertEquals("CAPTURE_TOO_LARGE", assertThrows(Failure.class, () ->
                CanvasFrame.verify(huge, huge, 100000, 100000)).getMessage());
    }

    private CanvasFrame frame(int size) {
        var pixels = new Random(12).ints(size * size).toArray();
        return new CanvasFrame(pixels, new CanvasFrame.Metadata("s", 1, 2, new Rect(0, 0, size, size),
                size, size, size, size, 1, 1, new CanvasFrame.Camera(0, 0, 1),
                new CanvasFrame.Affine(1, 0, 0, 0, -1, size), 1));
    }

    @Test
    public void encoderFlipsRowsDiscardsAlphaAndRejectsOversizeNoise() throws Exception {
        var frame = frame(2);
        var result = ViewportCapture.encode(frame);
        var block = (ImageContent) result.content().getLast();
        var png = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(block.data())));
        assertEquals(0xff000000 | frame.pixels()[2], png.getRGB(0, 0));
        assertEquals(0xff000000 | frame.pixels()[1], png.getRGB(1, 1));
        assertEquals("CAPTURE_TOO_LARGE", assertThrows(Failure.class, () ->
                ViewportCapture.encode(frame(1100))).getMessage());
    }

    @Test
    public void timeoutDoesNotLeaveALateRead() {
        var calls = new AtomicInteger();
        try (var queue = new StudioQueue(Runnable::run, Duration.ofSeconds(1));
             var capture = new ViewportCapture(Duration.ofMillis(120))) {
            var failure = assertThrows(Failure.class, () ->
                    capture.capture(queue, "s", 1, 1, ctx -> calls.incrementAndGet()));
            assertEquals("CAPTURE_TIMEOUT", failure.getMessage());
            assertNull(capture.pending());
            assertEquals(1, calls.get());
        }
    }

    @Test
    public void interruptedPassCannotCompleteItsSuccessor() throws Exception {
        try (var queue = new StudioQueue(Runnable::run, Duration.ofSeconds(2));
             var capture = new ViewportCapture(Duration.ofSeconds(3))) {
            var checks = new AtomicInteger();
            Runnable attempt = () -> assertThrows(Failure.class, () ->
                    capture.capture(queue, "s", 1, 1, ctx -> checks.incrementAndGet()));
            var first = Thread.startVirtualThread(attempt);
            var old = armed(capture);
            first.interrupt();
            first.join(1000);
            assertFalse(first.isAlive());
            var second = Thread.startVirtualThread(attempt);
            var current = armed(capture);
            old.finish(null, null);
            assertSame(current, capture.pending());
            assertEquals(2, checks.get());
            current.finish(null, null);
            second.join(1000);
            assertFalse(second.isAlive());
            assertEquals(3, checks.get());
        }
    }

    private RenderCapture armed(ViewportCapture capture) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (capture.pending() == null && System.nanoTime() < end) {
            Thread.sleep(1);
        }
        assertNotNull(capture.pending());
        return capture.pending();
    }

    @Test
    public void concurrentRequestsShutdownAndInvalidationReturnNoImage() throws Exception {
        for (String code : new String[]{"INVALID_REFERENCE", "STALE_REVISION", "VIEWPORT_UNAVAILABLE"}) {
            try (var queue = new StudioQueue(Runnable::run, Duration.ofSeconds(2));
                 var capture = new ViewportCapture(Duration.ofSeconds(3));
                 var worker = java.util.concurrent.Executors.newSingleThreadExecutor()) {
                var checks = new AtomicInteger();
                var result = worker.submit(() -> assertThrows(Failure.class, () ->
                        capture.capture(queue, "s", 1, 1, ctx -> {
                            if (checks.incrementAndGet() > 1) {
                                throw new Failure(code);
                            }
                            return 1;
                        })));
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (capture.pending() == null && System.nanoTime() < until) {
                    Thread.sleep(1);
                }
                assertNotNull(capture.pending());
                assertEquals("BUSY", assertThrows(Failure.class, () ->
                        capture.capture(queue, "s", 1, 1, ctx -> 1)).getMessage());
                if (code.equals("VIEWPORT_UNAVAILABLE")) {
                    capture.close();
                    assertEquals(1, checks.get());
                } else {
                    capture.pending().finish(null, null);
                    assertEquals(2, checks.get());
                }
                assertEquals(code, result.get(1, TimeUnit.SECONDS).getMessage());
                assertNull(capture.pending());
            }
        }
    }
}
