package games.pixscape.studio.mcp;

import games.pixscape.studio.automation.StudioAutomation.Failure;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

public class McpSettingsTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    private Path dir() throws IOException {
        return temp.newFolder().toPath().toRealPath().resolve("Café & (Studio settings)");
    }

    private static ServerSocket reserve(int port) throws IOException {
        return new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"));
    }

    private static int port() throws IOException {
        try (var socket = reserve(0)) {
            return socket.getLocalPort();
        }
    }

    private static McpOptions options(int port) {
        return new McpOptions(true, true, port, true, false, false, "");
    }

    private static McpController controller(Path root) {
        return new McpController(new ClientProfiles(root, root.resolve("config.toml"), root.resolve("unused")),
                Runnable::run, (port, source, rights, log) -> StudioMcpServer.listen(port, Runnable::run,
                        () -> null, log, source, rights), message -> {}, "", false);
    }

    private static <T> T get(CompletableFuture<T> value) throws Exception {
        return value.get(20, TimeUnit.SECONDS);
    }

    private static void stop(McpController controller) throws Exception {
        controller.close();
        get(controller.finished());
    }

    @Test
    public void conservativeTomlPreservesUntouchedBytesAndForeignSecrets() throws Exception {
        String witness = ClientVault.token();
        for (String input : List.of("", "key = 1", "# No final newline", "\ufeff# Title\r\nkey = 1\r\n",
                "[mcp_servers.\"pixscape\"]\nurl = 'foreign'\n", "mcp_servers.pixscape.url = 'local'\n",
                "value = '''\n[mcp_servers.pixscape]\n'''\n# tail\n",
                "[mcp_servers.pixscape.http_headers]\r\nX = '" + witness + "'\r\n")) {
            var root = dir();
            var file = root.resolve("config.toml");
            var editor = new CodexProfile(file, new ClientVault(root));
            Files.createDirectories(root);
            Files.writeString(file, input);
            var plan = editor.preview(null, 37651, false, true, null);
            assertFalse(plan.preview().contains(witness));
            assertEquals(input, Files.readString(file));
            assertEquals(input.contains("pixscape") && !input.contains("'''") ? "pixscape-2" : "pixscape", plan.link().name());
            editor.apply(plan, null);
            var date = Files.getLastModifiedTime(file);
            var same = editor.preview(plan.link(), 37651, false, true, null);
            assertTrue(same.unchanged());
            editor.apply(same, plan.link());
            assertEquals(date, Files.getLastModifiedTime(file));
            var installed = Files.readString(file);
            assertTrue(installed.startsWith(input));
            Files.writeString(file, installed + "# other\n");
            var remove = editor.preview(plan.link(), 37651, true, true, null);
            editor.apply(remove, plan.link());
            var join = input.isEmpty() || input.endsWith("\n") ? "" : "\n";
            assertTrue(Files.readString(file).equals(input + join + "# other\n"));
        }
    }

    @Test
    public void refusesInvalidAmbiguousConcurrentAndEditedProfiles() throws Exception {
        Path root = dir();
        var file = root.resolve("config.toml");
        var editor = new CodexProfile(file, new ClientVault(root));
        var plan = editor.preview(null, 37651, false, true, null);
        assertFalse(Files.exists(root));
        var revert = editor.apply(plan, null);
        revert.run();
        assertFalse(Files.exists(file));
        Files.writeString(file, "# concurrent");
        assertThrows(IOException.class, () -> editor.apply(plan, null));
        for (String broken : List.of("a=[", "mcp_servers = 12", "mcp_servers = {}",
                plan.link().block().replace("37651", "9999"), plan.link().block() + "enabled=false\n")) {
            Files.writeString(file, broken);
            assertThrows(IOException.class, () -> editor.preview(plan.link(), 37651, true, true, null));
            if (!broken.contains("http_headers_helper")) {
                assertThrows(IOException.class, () -> editor.preview(null, 37651, false, true, null));
            }
            assertEquals(broken, Files.readString(file));
        }
        assertThrows(IOException.class, () -> ProfileFiles.read(root.resolve("..").resolve("config.toml")));
        assertThrows(IOException.class, () -> ProfileFiles.read(root));
    }

    @Test
    public void disabledCorruptAndUnwritablePreferencesFailClosed() throws Exception {
        var root = dir();
        var ctl = controller(root);
        try {
            assertThrows(ExecutionException.class, () -> get(ctl.lifecycle("start", "")));
            assertFalse(ctl.running());
            assertFalse(Files.exists(root));
            Files.writeString(Files.createDirectories(root).resolve("settings.json"), "{");
            assertThrows(ExecutionException.class, () -> get(ctl.apply(options(port()), "")));
        } finally {
            stop(ctl);
        }
        for (String invalid : List.of("{", "{}", "{\"options\":{},\"links\":{}}")) {
            Files.writeString(root.resolve("settings.json"), invalid);
            var corrupt = controller(root);
            try {
                assertThrows(ExecutionException.class, () -> get(corrupt.apply(options(port()), "")));
                assertTrue(corrupt.locked());
                assertFalse(corrupt.running());
            } finally {
                stop(corrupt);
            }
        }
        var blocked = controller(Files.createFile(root.resolve("file")));
        try {
            assertThrows(ExecutionException.class, () -> get(blocked.apply(options(port()), "")));
            assertFalse(blocked.running());
        } finally {
            stop(blocked);
        }
    }

    @Test
    public void twoInstancesFailedChangeRecoveryTwentyCyclesAndDurableDisable() throws Exception {
        var root = dir();
        int port = port();
        var ctl = controller(root);
        try {
            get(ctl.apply(options(port), ""));
            assertTrue(get(ctl.test()).contains("17 tools"));
            try (var occupied = reserve(0)) {
                assertThrows(ExecutionException.class, () -> get(ctl.apply(options(occupied.getLocalPort()), "")));
                assertTrue(ctl.running());
                assertEquals(port, ctl.options().port());
                assertFalse(occupied.isClosed());
            }
            var other = controller(root);
            try {
                assertThrows(ExecutionException.class, () -> get(other.test()));
                assertFalse(other.running());
            } finally {
                stop(other);
            }
            for (int i = 0; i < 20; i++) {
                get(ctl.lifecycle("stop", ""));
                try (var free = reserve(port)) {
                    assertTrue(free.isBound());
                }
                get(ctl.lifecycle("start", ""));
                get(ctl.lifecycle("start", ""));
            }
            get(ctl.lifecycle("restart", ""));
            assertTrue(get(ctl.test()).contains("17 tools"));
            get(ctl.apply(new McpOptions(false, true, port, false, false, false, ""), ""));
            assertFalse(ctl.options().autoStart());
        } finally {
            stop(ctl);
        }
        var disabled = controller(root);
        try {
            assertThrows(ExecutionException.class, () -> get(disabled.test()));
            assertFalse(disabled.running());
        } finally {
            stop(disabled);
        }
    }

    private static int status(String url, String key) throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            return http.send(HttpRequest.newBuilder(URI.create(url)).header("Authorization", "Bearer " + key)
                    .method("PATCH", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    @Test
    public void protectedGenericAccessSurvivesRestartAndExpiresOnRotationRevocationAndPortChange() throws Exception {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar == '\\');
        var root = dir();
        var ctl = controller(root);
        var options = options(port());
        var token = new java.util.concurrent.atomic.AtomicReference<String>();
        try {
            get(ctl.apply(options, ""));
            var plan = get(ctl.preview("other", false, true, "", ""));
            assertTrue(plan.snippet().contains("<YOUR_TOKEN>"));
            assertThrows(ExecutionException.class, () -> get(ctl.copyToken(token::set)));
            get(ctl.confirm(plan, ""));
            get(ctl.copyToken(token::set));
            assertEquals(405, status(options.url(), token.get()));
            assertFalse(Files.readString(root.resolve("settings.json")).contains(token.get()));
            assertTrue(ctl.clientStatus("codex").contains("none"));
        } finally {
            stop(ctl);
        }
        var boot = controller(root);
        try {
            assertTrue(get(boot.test()).contains("verified"));
            assertEquals(405, status(options.url(), token.get()));
            get(boot.changeKey("other", true));
            assertEquals(401, status(options.url(), token.get()));
            get(boot.copyToken(token::set));
            assertEquals(405, status(options.url(), token.get()));
            get(boot.changeKey("other", false));
            assertEquals(401, status(options.url(), token.get()));
            get(boot.confirm(get(boot.preview("other", false, true, "", "")), ""));
            get(boot.copyToken(token::set));
            get(boot.apply(options(port()), ""));
            assertEquals(401, status(boot.options().url(), token.get()));
            assertTrue(boot.clientStatus("other").contains("Outdated"));
        } finally {
            stop(boot);
        }
    }

    @Test
    public void restrictedDiscoveryDirectCallsAndBatchesFailClosed() throws Exception {
        var access = new McpAccess(false, false, false);
        var token = ClientVault.token();
        access.replace("a", token);
        assertFalse(access.allows("unknown"));
        try (var server = StudioMcpServer.listen(0, Runnable::run, () -> null, message -> {}, null, access)) {
            var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + server.port())
                    .endpoint("/mcp").addHttpRequestCustomizer((builder, method, uri, body, context) ->
                            builder.header("Authorization", "Bearer " + token)).build();
            try (var client = McpClient.sync(transport).build()) {
                client.initialize();
                assertEquals(15, client.listTools().tools().size());
                for (String tool : List.of("frame_entities", "open_hud_screen", "set_scene_hud", "configure_scene_physics", "configure_spatial_actor", "configure_spatial_layer", "configure_tiled_depth", "edit_physics_body", "edit_physics_joint", "edit_physics_shape", "edit_spatial_volume", "undo", "apply_batch", "delete_layer",
                        "select_entities", "create_hud_screen", "preview_image_import", "set_viewport")) {
                    var request = new CallToolRequest(tool, Map.of(), null);
                    try {
                        assertTrue(client.callTool(request).isError());
                    } catch (io.modelcontextprotocol.spec.McpError expected) {
                        assertNotNull(expected);
                    }
                }
            }
        }
    }

    @Test
    public void sessionPinningRevocationAndStopCancelQueuedWorkAndArmedFrame() throws Exception {
        var rights = new McpAccess(true, true, true);
        String first = ClientVault.token();
        String other = ClientVault.token();
        rights.replace("first", first);
        rights.replace("other", other);
        rights.bind("a", rights.authenticate("Bearer " + first, null));
        rights.bind("b", rights.authenticate("Bearer " + other, null));
        assertNull(rights.authenticate("Bearer " + other, "a"));
        var calls = new LinkedBlockingQueue<Runnable>();
        var executed = new AtomicBoolean();
        try (var queue = new StudioQueue(calls::add, Duration.ofSeconds(5), rights::live);
             var frames = new ViewportCapture(Duration.ofSeconds(5))) {
            var write = CompletableFuture.runAsync(() -> queue.call("a", () -> executed.compareAndSet(false, true)));
            var late = calls.poll(2, TimeUnit.SECONDS);
            assertNotNull(late);
            var capture = CompletableFuture.runAsync(() -> frames.capture(queue, "s", 1, 1, ctx -> 1, () -> rights.live("a")));
            calls.poll(2, TimeUnit.SECONDS).run();
            assertNotNull(frames.pending());
            rights.replace("first", null);
            queue.cancelExpired();
            frames.cancelExpired();
            assertThrows(ExecutionException.class, () -> get(write));
            assertThrows(ExecutionException.class, () -> get(capture));
            late.run();
            assertFalse(executed.get());
            assertNull(frames.pending());
            assertTrue(rights.live("b"));
            rights.close();
            assertThrows(Failure.class, () -> queue.call("b", () -> 1));
        }
    }

    @Test
    public void consentSessionFallbackAndIndependentExpiry() throws Exception {
        var root = dir();
        var profiles = new ClientProfiles(root, root.resolve("config.toml"), root.resolve("unused"));
        assertTrue(profiles.load());
        profiles.saveOptions(options(port()));
        var codex = profiles.preview("codex", false, false, "", "");
        assertTrue(codex.snippet().contains("bearer_token_env_var"));
        assertFalse(codex.snippet().contains("http_headers_helper"));
        assertFalse(Files.exists(root.resolve("config.toml")));
        profiles.apply(codex, "");
        profiles.apply(profiles.preview("other", false, false, "", ""), "");
        String manual = profiles.token("other");
        String session = profiles.token("codex");
        assertNotNull(manual);
        assertNotNull(session);
        assertFalse(session.equals(manual));
        for (String name : List.of("settings.json", "config.toml")) {
            String content = Files.readString(root.resolve(name));
            assertFalse(content.contains(session) || content.contains(manual));
        }
        profiles.changeKey("other", false);
        assertTrue(session.equals(profiles.token("codex")));
        var reopen = new ClientProfiles(root, root.resolve("config.toml"), root.resolve("unused"));
        assertTrue(reopen.load());
        assertNull(reopen.token("codex"));
        assertFalse(reopen.state().links().get("codex").active());
        reopen.apply(reopen.preview("codex", true, false, "", ""), "");
        assertFalse(Files.exists(root.resolve("config.toml")));
    }

    @Test
    public void oldAssociationCannotRetrieveNewCredentials() throws Exception {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar == '\\');
        Path dir = dir();
        var vault = new ClientVault(dir);
        var file = dir.resolve("config.toml");
        var profile = new CodexProfile(file, vault);
        var plan = profile.preview(null, port(), false, true, null);
        var link = plan.link();
        profile.apply(plan, null);
        String secret = ClientVault.token();
        vault.store(link, secret);
        var helper = new ProcessBuilder(dir.resolve("McpHeaders.exe").toString(), "headers", "codex",
                link.id(), Integer.toString(link.port()), link.name()).directory(dir.toFile());
        helper.environment().put("CODEX_HOME", dir.toString());
        var header = helper.start();
        assertTrue(header.waitFor(5, TimeUnit.SECONDS));
        assertEquals(0, header.exitValue());
        assertTrue(new String(header.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                .equals("{\"Authorization\":\"Bearer " + secret + "\"}"));
        helper.environment().put("CODEX_HOME", dir.resolve("moved").toString());
        assertEquals(1, helper.start().waitFor());
        helper.environment().put("CODEX_HOME", dir.toString());
        Files.writeString(file, link.block().replace("127.0.0.1", "localhost"));
        assertEquals(1, helper.start().waitFor());
        Files.writeString(file, link.block());
        vault.remove(link);
        var next = profile.preview(link.revoked(), port(), false, true, null);
        assertNotEquals(link.id(), next.link().id());
        profile.apply(next, link);
        vault.store(next.link(), ClientVault.token());
        assertEquals(1, helper.start().waitFor());
        assertThrows(IOException.class, () -> vault.load(link));
    }

    @Test
    public void deniedAndInterruptedProfileUpdatePreserveThirdPartyData() throws Exception {
        var directory = Files.createDirectories(dir());
        var file = directory.resolve("config.toml");
        var bytes = "foreign = 'unchanged'\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(file, bytes);
        if (java.io.File.separatorChar == '\\') {
            Files.setAttribute(file, "dos:readonly", true);
            try {
                assertThrows(IOException.class, () -> ProfileFiles.replace(file, bytes, new byte[1]));
                assertArrayEquals(bytes, Files.readAllBytes(file));
            } finally {
                Files.setAttribute(file, "dos:readonly", false);
            }
        }
        var editor = new CodexProfile(file, new ClientVault(directory));
        var rollback = editor.apply(editor.preview(null, port(), false, false, null), null);
        var concurrent = Files.readString(file) + "# Concurrent edit\n";
        Files.writeString(file, concurrent);
        assertThrows(IllegalStateException.class, rollback::run);
        assertEquals(concurrent, Files.readString(file));
    }
}
