package games.pixscape.studio.mcp;

import com.badlogic.gdx.utils.viewport.Viewport;
import games.pixscape.studio.automation.HudReads;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.service.hud.HudAuthoringSession;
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
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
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

    private abstract class Request implements RenderCapture {
        final long deadline = System.nanoTime() + timeout;
        final CompletableFuture<CanvasFrame> frame = new CompletableFuture<>();
        final BooleanSupplier active;
        final int width;
        final int height;
        volatile boolean armed;

        Request(int width, int height, BooleanSupplier active) {
            this.active = active;
            this.width = width;
            this.height = height;
        }

        abstract void prepare();

        void check() {
            if (closed || !active.getAsBoolean() || slot.get() != this || frame.isCancelled()) {
                throw new Failure("VIEWPORT_UNAVAILABLE");
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new Failure("CAPTURE_TIMEOUT");
            }
        }

        final void produce(Supplier<CanvasFrame> read) {
            if (frame.isDone()) {
                return;
            }
            try {
                check();
                frame.complete(read.get());
            } catch (RuntimeException failed) {
                frame.completeExceptionally(failed);
            }
        }
    }

    CallToolResult capture(StudioQueue queue, String scene, int width, int height,
                           ToLongFunction<SceneEditorContext> validate) {
        return capture(queue, scene, width, height, validate, () -> true);
    }

    CallToolResult capture(StudioQueue queue, String scene, int width, int height,
                           ToLongFunction<SceneEditorContext> validate, BooleanSupplier active) {
        return await(queue, new Request(width, height, active) {
            @Override
            void prepare() {
                validate.applyAsLong(null);
            }

            @Override
            public void finish(SceneEditorContext context, Viewport viewport) {
                produce(() -> {
                    long revision = validate.applyAsLong(context);
                    if (context == null || viewport == null) {
                        throw new Failure("VIEWPORT_UNAVAILABLE");
                    }
                    return CanvasFrame.read(viewport, scene, revision, width, height, this::check);
                });
            }
        });
    }

    CallToolResult captureHud(StudioQueue queue, HudReads.Capture query, int width, int height,
                              Supplier<HudReads> client, BooleanSupplier live) {
        return await(queue, new Request(width, height, live) {
            private HudReads.Source armedSource;

            @Override
            void prepare() {
                armedSource = client.get().captureSource(query, null);
            }

            @Override
            public Consumer<HudAuthoringSession> hud() {
                return drawn -> produce(() -> {
                    var reads = client.get();
                    var source = reads.captureSource(query, drawn);
                    if (!armedSource.equals(source)) {
                        throw new Failure("HUD_RESOURCES_UNAVAILABLE");
                    }
                    var geometry = reads.geometry(query, source, drawn);
                    return CanvasFrame.readHud(drawn, query, geometry, width, height, this::check);
                });
            }

            @Override
            public void finish(SceneEditorContext context, Viewport viewport) {
                if (!frame.isDone()) {
                    // A skipped author pass can also mean a tab switch, Test, or a stale reference.
                    produce(() -> {
                        client.get().captureSource(query, null);
                        throw new Failure("VIEWPORT_UNAVAILABLE");
                    });
                }
            }
        });
    }

    private CallToolResult await(StudioQueue queue, Request request) {
        if (!slot.compareAndSet(null, request)) {
            throw new Failure("BUSY");
        }
        try {
            request.check();
            queue.call(() -> {
                request.check();
                request.prepare();
                request.check();
                request.armed = true;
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

    RenderCapture pending() {
        var request = slot.get();
        return request != null && request.armed && !request.frame.isDone() ? request : null;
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
            if (m instanceof CanvasFrame.Hud && text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 512 * 1024) {
                throw new Failure("DATA_LIMIT");
            }
            return CallToolResult.builder().structuredContent(m).addTextContent(text)
                    .addContent(ImageContent.builder(Base64.getEncoder().encodeToString(bytes.toByteArray()),
                            "image/png").build()).build();
        } catch (IOException failed) {
            throw new Failure("VIEWPORT_UNAVAILABLE");
        }
    }
}
