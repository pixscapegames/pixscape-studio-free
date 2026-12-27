package games.pixscape.studio.mcp;

import com.badlogic.gdx.utils.viewport.Viewport;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.asset.ImageImportSource;
import games.pixscape.studio.automation.StudioAutomation;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.eclipse.jetty.ee11.servlet.FilterHolder;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.ee11.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.thread.QueuedThreadPool;

import java.net.BindException;
import java.time.Duration;
import java.util.EnumSet;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Optional desktop endpoint. Startup and shutdown belong to the Studio application lifecycle. */
public final class StudioMcpServer implements McpEndpoint {
    private static final String ENDPOINT = "/mcp";
    private static final int MAX_BYTES = 65536;
    private final Server jetty = new Server(new QueuedThreadPool(16, 3));
    private final McpAccess access;
    private final StudioQueue queue;
    private final StudioTools tools;
    private final EventFlow.Listener<EventFlow.GameObjectSaved> saved = event -> {
        if (event.appliesTo(ProjectConfig.getInstance().projectDirectoryPath)) {
            invalidateModels();
        }
    };
    private final EventFlow.Listener<EventFlow.GameObjectsChanged> changed = event -> {
        if (!event.saved()) {
            invalidateModels();
        }
    };

    private void invalidateModels() {
        tools.models.invalidate();
    }

    @Override
    public void releaseProject() {
        tools.models.release();
    }
    private McpSyncServer server;

    private StudioMcpServer(Consumer<Runnable> post, Supplier<StudioAutomation> factory, McpAccess access) {
        this.access = access;
        queue = new StudioQueue(post, Duration.ofSeconds(5), access::live);
        tools = new StudioTools(queue, factory, access);
    }

    public static McpController controller(Consumer<Runnable> post, Supplier<StudioAutomation> automation,
                                           Consumer<String> log, String project) {
        EndpointFactory factory = (port, input, rights, messages) -> rights == null
                ? start(post, automation, messages, project)
                : listen(port, post, automation, messages, input, rights);
        return new McpController(post, factory, log, project);
    }

    public static StudioMcpServer start(Consumer<Runnable> post, Supplier<StudioAutomation> factory,
                                        Consumer<String> log) {
        return start(post, factory, log, ProjectConfig.getInstance().projectDirectoryPath);
    }

    static StudioMcpServer start(Consumer<Runnable> post, Supplier<StudioAutomation> factory,
                                 Consumer<String> log, String project) {
        return start(Boolean.parseBoolean(System.getenv("PIXSCAPE_MCP_ENABLED")),
                System.getenv("PIXSCAPE_MCP_TOKEN"), 37651, post, factory, log,
                System.getenv("PIXSCAPE_MCP_IMPORT_DIR"), project);
    }

    static StudioMcpServer start(boolean enabled, String token, int port, Consumer<Runnable> post,
                                 Supplier<StudioAutomation> factory, Consumer<String> log) {
        return start(enabled, token, port, post, factory, log, null);
    }

    static StudioMcpServer start(boolean enabled, String token, int port, Consumer<Runnable> post,
                                 Supplier<StudioAutomation> factory, Consumer<String> log, String input) {
        return start(enabled, token, port, post, factory, log, input, ProjectConfig.getInstance().projectDirectoryPath);
    }

    private static StudioMcpServer start(boolean enabled, String token, int port, Consumer<Runnable> post,
                                          Supplier<StudioAutomation> factory, Consumer<String> log, String input, String project) {
        if (!enabled) {
            return null;
        }
        if (token == null || !token.matches("[A-Za-z0-9._~+/-]{32,}={0,2}")) {
            log.accept("MCP disabled. Set PIXSCAPE_MCP_TOKEN to a random bearer of at least 32 characters.");
            return null;
        }
        var access = new McpAccess(true, true, true);
        access.replace("environment", token);
        return listen(port, post, factory, log, importSource(input, log, project), access);
    }

    static StudioMcpServer listen(int port, Consumer<Runnable> post, Supplier<StudioAutomation> factory,
                                  Consumer<String> log, ImageImportSource input, McpAccess access) {
        var instance = new StudioMcpServer(post, factory, access);
        try {
            instance.listen(port, input);
            log.accept("MCP listening on IPv4 loopback port " + instance.port());
            return instance;
        } catch (Exception | LinkageError failure) {
            instance.close();
            Throwable cause = failure;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            log.accept("MCP disabled. " + (cause instanceof BindException
                    ? "Cannot bind loopback port " + port : cause.getClass().getSimpleName()));
            return null;
        }
    }

    private static ImageImportSource importSource(String input, Consumer<String> log, String project) {
        if (input == null || input.isBlank()) {
            log.accept("MCP image import disabled. No input directory configured.");
            return null;
        }
        try {
            var source = new ImageImportSource(java.nio.file.Path.of(input));
            if (project != null && !project.isBlank()) {
                source.checkProject(java.nio.file.Path.of(project).toRealPath());
            }
            return source;
        } catch (Exception | LinkageError unavailable) {
            log.accept("MCP image import disabled. Invalid or inaccessible local input directory.");
            return null;
        }
    }

    private void listen(int port, ImageImportSource input) throws Exception {
        var connector = new ServerConnector(jetty, 1, 1);
        connector.setHost("127.0.0.1");
        connector.setPort(port);
        connector.setReuseAddress(false);
        connector.setIdleTimeout(30000);
        jetty.addConnector(connector);
        var context = new ServletContextHandler();
        context.setContextPath("/");
        jetty.setHandler(context);
        var filter = new FilterHolder(guard());
        filter.setAsyncSupported(true);
        context.addFilter(filter, "/*", EnumSet.of(DispatcherType.REQUEST));

        var transport = HttpServletStreamableServerTransportProvider.builder()
                // SDK 2.2.1's periodic sweeper leaves its dedicated non-daemon scheduler alive.
                .mcpEndpoint(ENDPOINT).maxRequestSize(MAX_BYTES).sessionSweepInterval(null).build();
        var servlet = new ServletHolder(transport);
        servlet.setAsyncSupported(true);
        context.addServlet(servlet, ENDPOINT);
        var spec = McpServer.sync(transport);
        // The SDK servlet blocks on each handler. Use the bounded Jetty workers directly.
        spec.immediateExecution(true).serverInfo("pixscape-studio-free", "MCP1")
                .capabilities(ServerCapabilities.builder().tools(false).build());
        tools.register(spec, input);
        server = spec.build();
        EventFlow.i().subscribe(EventFlow.GameObjectSaved.class, saved);
        EventFlow.i().subscribe(EventFlow.GameObjectsChanged.class, changed);
        jetty.start();
    }

    private Filter guard() {
        return (request, response, chain) -> {
            var http = (HttpServletRequest) request;
            var reply = (HttpServletResponse) response;
            var headers = http.getHeaders("Authorization");
            String session = http.getHeader(McpAccess.SESSION);
            String bearer = headers.hasMoreElements() ? headers.nextElement() : null;
            byte[] key;
            if (http.getHeader("Origin") != null) {
                reply.setStatus(403);
            } else if (headers.hasMoreElements() || java.util.Collections.list(http.getHeaders(McpAccess.SESSION)).size() > 1
                    || (key = access.authenticate(bearer, session)) == null) {
                reply.setHeader("WWW-Authenticate", "Bearer");
                reply.setStatus(401);
            } else if (!ENDPOINT.equals(http.getRequestURI()) || http.getQueryString() != null) {
                reply.setStatus(404);
            } else if (http.getContentLengthLong() > MAX_BYTES) {
                reply.setStatus(413);
            } else if (!"POST".equals(http.getMethod()) && !"GET".equals(http.getMethod())
                    && !"DELETE".equals(http.getMethod())) {
                reply.setStatus(405);
            } else {
                chain.doFilter(request, new SessionResponse(reply, access, key));
                if (session != null && "DELETE".equals(http.getMethod())) {
                    access.ended(session);
                }
            }
        };
    }

    int port() {
        return ((ServerConnector) jetty.getConnectors()[0]).getLocalPort();
    }

    public boolean capturePending() {
        return tools.capture.pending();
    }

    public void sceneRendered(SceneEditorContext context, Viewport viewport) {
        tools.capture.rendered(context, viewport);
    }

    @Override
    public void clientChanged() {
        queue.cancelExpired();
        tools.capture.cancelExpired();
    }

    @Override
    public void disarm() {
        access.close();
        queue.close();
        tools.capture.close();
        tools.models.close();
        EventFlow.i().unsubscribe(EventFlow.GameObjectSaved.class, saved);
        EventFlow.i().unsubscribe(EventFlow.GameObjectsChanged.class, changed);
    }

    @Override
    public void close() {
        disarm();
        try {
            if (server != null) {
                server.close();
            }
        } catch (RuntimeException failure) {
            System.err.println("MCP session shutdown failed: " + failure.getClass().getSimpleName());
        } finally {
            try {
                jetty.stop();
            } catch (Exception failure) {
                System.err.println("MCP shutdown failed: " + failure.getClass().getSimpleName());
            }
        }
    }
}
