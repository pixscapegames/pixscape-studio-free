package games.pixscape.studio.mcp;

import com.badlogic.gdx.utils.viewport.Viewport;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.scene.SceneEditorContext;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ImageContent;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.awt.image.DirectColorModel;
import java.awt.image.Raster;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.ToLongFunction;

/** One slot covers dispatch, render, compression and encoding. Only the SDK worker waits. */
final class ViewportCapture implements AutoCloseable {
    static final int PNG_LIMIT = 3 * 1024 * 1024;
    private final AtomicReference<Request> slot = new AtomicReference<>();
    private final long timeout;
    private volatile boolean closed;

    ViewportCapture(Duration timeout) {
        this.timeout = timeout.toNanos();
    }

    private final class Request {
        final long deadline = System.nanoTime() + timeout;
        final CompletableFuture<CanvasFrame> frame = new CompletableFuture<>();
        final String scene;
        final java.util.function.BooleanSupplier active;
        final int width;
        final int height;
        volatile ToLongFunction<SceneEditorContext> armed;

        Request(String scene, int width, int height, java.util.function.BooleanSupplier active) {
            this.active = active;
            this.scene = scene;
            this.width = width;
            this.height = height;
        }

        void check() {
            if (closed || !active.getAsBoolean() || slot.get() != this || frame.isCancelled()) {
                throw new Failure("VIEWPORT_UNAVAILABLE");
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new Failure("CAPTURE_TIMEOUT");
            }
        }
    }

    CallToolResult capture(StudioQueue queue, String scene, int width, int height,
                           ToLongFunction<SceneEditorContext> validate) {
        return capture(queue, scene, width, height, validate, () -> true);
    }

    CallToolResult capture(StudioQueue queue, String scene, int width, int height,
                           ToLongFunction<SceneEditorContext> validate, java.util.function.BooleanSupplier active) {
        var request = new Request(scene, width, height, active);
        if (!slot.compareAndSet(null, request)) {
            throw new Failure("BUSY");
        }
        try {
            request.check();
            queue.call(() -> {
                request.check();
                validate.applyAsLong(null);
                request.armed = validate;
                return null;
            });
            var frame = request.frame.get(request.deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            request.check();
            var response = encode(frame);
            request.check();
            return response;
        } catch (TimeoutException expired) {
            throw new Failure("CAPTURE_TIMEOUT");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Failure("VIEWPORT_UNAVAILABLE");
        } catch (ExecutionException failed) {
            throw failed.getCause() instanceof Failure failure ? failure : new Failure("VIEWPORT_UNAVAILABLE");
        } catch (Failure failed) {
            request.check();
            throw failed;
        } finally {
            request.frame.cancel(false);
            slot.compareAndSet(request, null);
        }
    }

    boolean pending() {
        var request = slot.get();
        return request != null && request.armed != null && !request.frame.isDone();
    }

    void rendered(SceneEditorContext context, Viewport viewport) {
        var request = slot.get();
        if (request == null || request.armed == null || request.frame.isDone()) {
            return;
        }
        try {
            request.check();
            long revision = request.armed.applyAsLong(context);
            if (context == null || viewport == null) {
                throw new Failure("VIEWPORT_UNAVAILABLE");
            }
            request.frame.complete(CanvasFrame.read(viewport, request.scene, revision,
                    request.width, request.height, request::check));
        } catch (RuntimeException failed) {
            request.frame.completeExceptionally(failed);
        }
    }

    void cancelExpired() {
        var request = slot.get();
        if (request != null && !request.active.getAsBoolean()) {
            request.frame.completeExceptionally(new Failure("VIEWPORT_UNAVAILABLE"));
        }
    }

    @Override
    public void close() {
        closed = true;
        var request = slot.get();
        if (request != null) {
            request.frame.completeExceptionally(new Failure("VIEWPORT_UNAVAILABLE"));
        }
    }

    static CallToolResult encode(CanvasFrame frame) {
        var m = frame.metadata();
        // Wrap the owned source in place. Only the bounded output needs a second raster.
        var colors = new DirectColorModel(24, 0xff0000, 0xff00, 0xff);
        var data = new DataBufferInt(frame.pixels(), frame.pixels().length);
        var raster = Raster.createPackedRaster(data, m.sourceWidth(), m.sourceHeight(),
                m.sourceWidth(), colors.getMasks(), null);
        var source = new BufferedImage(colors, raster, false, null);
        var image = new BufferedImage(m.pngWidth(), m.pngHeight(), BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(source, 0, m.pngHeight(), m.pngWidth(), -m.pngHeight(), null);
        } finally {
            graphics.dispose();
        }
        var bytes = new ByteArrayOutputStream();
        try {
            try (var stream = new MemoryCacheImageOutputStream(bytes)) {
                if (!ImageIO.write(image, "png", stream)) {
                    throw new Failure("VIEWPORT_UNAVAILABLE");
                }
            }
            if (bytes.size() > PNG_LIMIT) {
                throw new Failure("CAPTURE_TOO_LARGE");
            }
            String text = McpJsonDefaults.getMapper().writeValueAsString(m);
            return CallToolResult.builder().structuredContent(m).addTextContent(text)
                    .addContent(ImageContent.builder(Base64.getEncoder().encodeToString(bytes.toByteArray()),
                            "image/png").build()).build();
        } catch (IOException failed) {
            throw new Failure("VIEWPORT_UNAVAILABLE");
        }
    }
}
