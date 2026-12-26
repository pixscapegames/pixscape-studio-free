package games.pixscape.studio.mcp;

import com.badlogic.gdx.utils.viewport.Viewport;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.asset.ImageImportSource;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** Application owner. File, CLI, crypto and Jetty operations share a single worker, never the GL thread. */
public final class McpController implements AutoCloseable {
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("Studio MCP controls").factory());
    private final ClientProfiles profiles;
    private final Consumer<Runnable> post;
    private final EndpointFactory factory;
    private final Consumer<String> log;
    private volatile McpEndpoint server;
    private volatile McpAccess access;
    private volatile String status = "Loading settings...";
    private volatile String diagnostic = "MCP handshake not tested";
    private volatile boolean locked = true;
    private volatile boolean closed;
    private ClientChange pending;
    private final CompletableFuture<Void> finished = new CompletableFuture<>();

    private static Path profile(String variable, String fallback) {
        String override = System.getenv(variable);
        try {
            return override == null || override.isBlank() ? Path.of(System.getProperty("user.home")).resolve(fallback)
                    : Path.of(override);
        } catch (java.nio.file.InvalidPathException invalid) {
            // ProfileFiles rejects relative paths. An invalid override must not disable unrelated clients.
            return Path.of("invalid-profile");
        }
    }

    McpController(Consumer<Runnable> post, EndpointFactory factory, Consumer<String> log,
                         String project) {
        this(new ClientProfiles(Path.of(System.getProperty("user.home"), ".pixscape-studio", "mcp"),
                profile("CODEX_HOME", ".codex").resolve("config.toml"),
                profile("CLAUDE_CONFIG_DIR", "").resolve(".claude.json")), post, factory, log, project,
                System.getenv("PIXSCAPE_MCP_ENABLED") != null);
    }

    McpController(ClientProfiles profiles, Consumer<Runnable> post, EndpointFactory factory,
                  Consumer<String> log, String project, boolean environment) {
        this.profiles = profiles;
        this.post = post;
        this.factory = factory;
        this.log = log;
        worker.execute(() -> {
            if (environment) {
                status = "Controlled by PIXSCAPE_MCP_ENABLED for this process.";
                server = factory.open(37651, null, null, message -> {
                    status = "PIXSCAPE_MCP_ENABLED override. " + message;
                    log.accept(message);
                });
                return;
            }
            try {
                status = profiles.load() ? "" : "Some credentials could not be unlocked. Reconfigure those clients.";
                locked = false;
                if (options().autoStart() && !closed) {
                    start(options(), source(options(), project));
                }
            } catch (Exception failure) {
                status = locked ? "Unreadable MCP settings. Repair settings.json and reopen Studio." : error(failure);
            }
        });
    }

    public McpOptions options() {
        return profiles.state().options();
    }

    public boolean locked() {
        return locked;
    }

    public boolean running() {
        return server != null;
    }

    public String status() {
        return status;
    }

    public String diagnostic() {
        return diagnostic;
    }

    public String clientStatus(String client) {
        var link = profiles.state().links().get(client);
        McpAccess current = access;
        var last = current == null ? null : current.activity(client);
        String label = link == null ? "No association" : link.port() != options().port() ? "Outdated port"
                : !link.active() ? "Revoked or expired" : link.persistent() ? "Persistent access" : "Session only";
        return label + "  |  Last authenticated client activity: " + (last == null ? "none" : last);
    }

    private static String error(Exception failure) {
        if (failure.getClass() == IOException.class && failure.getMessage() != null) {
            return failure.getMessage();
        }
        return "Cannot complete the operation. Check the profile path, permissions and client version.";
    }

    private <T> CompletableFuture<T> submit(Callable<T> action) {
        var future = new CompletableFuture<T>();
        worker.execute(() -> {
            try {
                if (locked || closed) {
                    throw new IOException("MCP controls unavailable for this process.");
                }
                future.complete(action.call());
            } catch (Exception failure) {
                future.completeExceptionally(new IOException(error(failure)));
            }
        });
        return future;
    }

    private static ImageImportSource source(McpOptions options, String project) throws IOException {
        if (!options.assets()) {
            return null;
        }
        try {
            var input = new ImageImportSource(Path.of(options.directory()));
            if (!project.isBlank()) {
                input.checkProject(Path.of(project).toRealPath());
            }
            return input;
        } catch (Exception failure) {
            throw new IOException("Choose a readable local import directory outside the project.");
        }
    }

    private McpEndpoint listen(McpOptions options, ImageImportSource source, McpAccess rights) throws IOException {
        var next = factory.open(options.port(), source, rights, log);
        if (next == null) {
            throw new IOException("Cannot bind 127.0.0.1:" + options.port() + ". Check port availability.");
        }
        return next;
    }

    private void start(McpOptions options, ImageImportSource source) throws IOException {
        profiles.check();
        var rights = new McpAccess(options.view(), options.edit(), options.assets());
        var next = listen(options, source, rights);
        publish(next, rights);
    }

    private void publish(McpEndpoint next, McpAccess rights) {
        access = rights;
        server = next;
        if (closed) {
            next.disarm();
        } else {
            profiles.authorize(rights);
        }
    }

    private void stop() {
        var old = server;
        if (old != null) {
            old.disarm();
            server = null;
            access = null;
            diagnostic = "MCP handshake not tested";
            old.close();
        }
    }

    public CompletableFuture<String> lifecycle(String action, String project) {
        return submit(() -> {
            if (action.equals("stop")) {
                stop();
                return "Stopped until Start or the next automatic launch.";
            }
            if (!options().enabled()) {
                throw new IOException("Enable MCP and apply first.");
            }
            profiles.check();
            var input = source(options(), project);
            if (action.equals("restart")) {
                stop();
            }
            if (!running()) {
                start(options(), input);
            }
            status = "";
            return "Server running.";
        });
    }

    public CompletableFuture<String> apply(McpOptions draft, String project) {
        return submit(() -> {
            profiles.check();
            pending = null;
            var old = options();
            boolean samePort = old.port() == draft.port();
            if (!draft.enabled()) {
                profiles.saveOptions(draft);
                stop();
            } else if (running() && samePort && old.view() == draft.view() && old.edit() == draft.edit()
                    && old.assets() == draft.assets() && old.directory().equals(draft.directory())) {
                profiles.saveOptions(draft);
            } else {
                var input = source(draft, project);
                boolean restore = samePort && running();
                if (restore) {
                    stop();
                }
                var rights = new McpAccess(draft.view(), draft.edit(), draft.assets());
                McpEndpoint next = null;
                try {
                    next = listen(draft, input, rights);
                    profiles.saveOptions(draft);
                } catch (Exception failure) {
                    if (next != null) {
                        next.close();
                    }
                    if (restore) {
                        start(old, source(old, project));
                    }
                    throw failure;
                }
                stop();
                publish(next, rights);
            }
            status = "";
            return samePort ? "Settings saved." : "Port changed. Reconfigure clients for the new URL.";
        });
    }

    public CompletableFuture<String> detect(String client, String selected, String project) {
        return submit(() -> profiles.inspect(client, selected, project));
    }

    public CompletableFuture<ClientChange> preview(String client, boolean remove, boolean persistent,
                                                    String selected, String project) {
        return submit(() -> {
            pending = null;
            if (!remove && !running()) {
                throw new IOException("Start the server before configuring clients.");
            }
            pending = profiles.preview(client, remove, persistent, selected, project);
            return pending;
        });
    }

    public CompletableFuture<String> confirm(ClientChange plan, String project) {
        return submit(() -> {
            if (pending != plan || plan == null) {
                throw new IOException("Preview expired. Review again.");
            }
            pending = null;
            String message = profiles.apply(plan, project);
            if (!plan.unchanged()) {
                refresh(plan.link().client());
            }
            return message;
        });
    }

    public CompletableFuture<String> changeKey(String client, boolean rotate) {
        return submit(() -> {
            pending = null;
            profiles.changeKey(client, rotate);
            refresh(client);
            return rotate ? "Token rotated. Reconnect this client." : "Access revoked. Configuration unchanged.";
        });
    }

    private void refresh(String key) {
        if (access != null) {
            access.replace(key, profiles.token(key));
            server.clientChanged();
        }
    }

    public String generic() {
        return profiles.generic();
    }

    public CompletableFuture<String> copyToken(Consumer<String> clipboard) {
        return submit(() -> {
            String secret = profiles.token("other");
            if (secret == null) {
                throw new IOException("Create access first.");
            }
            post.accept(() -> clipboard.accept(secret));
            return "Token sent to the clipboard. Clear it after use.";
        });
    }

    public CompletableFuture<String> launch(String selected) {
        return submit(() -> {
            profiles.launch(selected);
            return "Started a child process. Existing instances cannot inherit session access.";
        });
    }

    public CompletableFuture<String> test() {
        return submit(() -> {
            if (!running()) {
                throw new IOException("Start the server first.");
            }
            String key = ClientVault.token();
            access.replace("diagnostic", key);
            diagnostic = "MCP handshake failed. Check the server and retry.";
            try {
                var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + options().port())
                        .endpoint("/mcp").addHttpRequestCustomizer((builder, method, uri, body, context) ->
                                builder.header("Authorization", "Bearer " + key)).build();
                try (var client = McpClient.sync(transport).initializationTimeout(Duration.ofSeconds(5))
                        .requestTimeout(Duration.ofSeconds(5)).build()) {
                    client.initialize();
                    int count = client.listTools().tools().size();
                    if (count > 0) {
                        diagnostic = "MCP handshake verified • Studio self-test • " + count + " tools";
                    }
                }
            } finally {
                access.replace("diagnostic", null);
            }
            return diagnostic;
        });
    }

    public boolean capturePending() {
        var current = server;
        return current != null && current.capturePending();
    }

    public void sceneRendered(SceneEditorContext context, Viewport viewport) {
        var current = server;
        if (current != null) {
            current.sceneRendered(context, viewport);
        }
    }

    CompletableFuture<Void> finished() {
        return finished;
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            var current = server;
            if (current != null) {
                current.disarm();
            }
            worker.execute(() -> {
                stop();
                profiles.clear();
                finished.complete(null);
            });
            worker.shutdown();
        }
    }
}
