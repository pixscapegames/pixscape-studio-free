package games.pixscape.studio.ui.preview;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.headless.HeadlessFiles;
import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import com.sun.net.httpserver.HttpServer;
import games.pixscape.runtime.hud.HudBuiltInLabelStyle;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.helper.RuntimeShaderResources;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.Assert.*;

public class HtmlPreviewPipelineTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private com.badlogic.gdx.Files previousFiles;

    @Before
    public void useHeadlessFiles() {
        previousFiles = Gdx.files;
        Gdx.files = new HeadlessFiles();
    }

    @After
    public void restoreFiles() {
        Gdx.files = previousFiles;
    }

    private static ProjectConfig project(Path studio) {
        ProjectConfig cfg = new ProjectConfig();
        cfg.projectDirectoryPath = studio.toString();
        return cfg;
    }

    @Test
    public void previewState_containsOnlyManifestAndNeverCopiesRuntimeOrPlayer() throws Exception {
        Path studio = temp.newFolder("Studio project").toPath();
        Path runtime = temp.newFolder("Runtime export").toPath();
        write(runtime, "project.json");
        write(runtime, "scenes/demo.json");
        write(runtime, "effects/fire.p");
        write(runtime, "gameobjects/enemy.gameobject");

        Path first = HtmlPreviewLauncher.preparePreviewState(project(studio), runtime);
        Path second = HtmlPreviewLauncher.preparePreviewState(project(studio), runtime);
        assertEquals(studio.resolve(".pixscape/preview/html/assets/assets.txt"), first);
        assertEquals(first, second);
        assertFalse(Files.exists(studio.resolve(".pixscape/preview/desktop")));
        assertFalse(Files.exists(runtime.resolve(".pixscape")));
        assertTrue(Files.isRegularFile(first));
        try (Stream<Path> files = Files.walk(studio.resolve(".pixscape/preview/html"))) {
            assertEquals(List.of(first), files.filter(Files::isRegularFile).toList());
        }

        List<String> manifest = Files.readAllLines(first, StandardCharsets.UTF_8);
        assertTrue(manifest.contains(
                "i:d:pixscape-project:0:1"));
        assertTrue(manifestLine(manifest, "pixscape-project/project.json").endsWith(":1"));
        assertTrue(manifestLine(manifest, "pixscape-project/scenes/demo.json").endsWith(":1"));
        assertTrue(manifestLine(manifest, "pixscape-project/effects/fire.p").endsWith(":1"));
        assertTrue(manifestLine(manifest, "pixscape-project/gameobjects/enemy.gameobject")
                .endsWith(":1"));
        assertFalse(Files.exists(first.getParent().resolve("pixscape-project")));
        assertFalse(Files.exists(studio.resolve(".pixscape/preview/html/htmlplayer")));
        assertFalse(Files.exists(first.resolveSibling("assets.txt.tmp")));
    }

    @Test
    public void switchingProjectsKeepsLogsAndManifestsSeparate() throws Exception {
        Path first = temp.newFolder("Studio A").toPath();
        Path second = temp.newFolder("Studio B").toPath();
        Path exportA = temp.newFolder("Assets A").toPath();
        Path exportB = temp.newFolder("Assets B").toPath();
        write(exportA, "scene-a.json");
        write(exportB, "scene-b.json");
        ProjectConfig cfg = project(first);
        cfg.exportRootPathDir = exportA.toString();
        PreviewDiagnosticLog logsA = PreviewDiagnosticLog.create(cfg, "same-session");
        Path manifestA = HtmlPreviewLauncher.preparePreviewState(cfg, exportA);
        String original = Files.readString(manifestA);

        cfg.projectDirectoryPath = second.toString();
        cfg.exportRootPathDir = exportB.toString();
        PreviewDiagnosticLog logsB = PreviewDiagnosticLog.create(cfg, "same-session");
        Path manifestB = HtmlPreviewLauncher.preparePreviewState(cfg, exportB);

        assertEquals(first.resolve(".pixscape/preview/desktop"), logsA.parent().getParent());
        assertEquals(second.resolve(".pixscape/preview/desktop"), logsB.parent().getParent());
        assertEquals(logsA.parent().getParent(), logsA.child().getParent());
        assertEquals(logsB.parent().getParent(), logsB.child().getParent());
        assertEquals(first.resolve(".pixscape/preview/html/assets/assets.txt"), manifestA);
        assertEquals(second.resolve(".pixscape/preview/html/assets/assets.txt"), manifestB);
        assertEquals(original, Files.readString(manifestA));
        assertTrue(original.contains("scene-a.json"));
        assertTrue(Files.readString(manifestB).contains("scene-b.json"));
        assertFalse(Files.readString(manifestB).contains("scene-a.json"));
        assertFalse(Files.exists(exportA.resolve(".pixscape")));
        assertFalse(Files.exists(exportB.resolve(".pixscape")));
    }

    @Test
    public void routedPreviewPreloadsAndServesCompleteRuntimeShaderCatalog() throws Exception {
        Path studio = temp.newFolder("shader-studio").toPath();
        Path runtime = temp.newFolder("shader-runtime").toPath();
        write(runtime, "project.json");
        // A project override must neither hide nor replace the built-in catalog.
        Files.createDirectories(runtime.resolve("shaders/examples"));
        Files.writeString(runtime.resolve("shaders/examples/catalog.json"), "[]");
        Path manifest = HtmlPreviewLauncher.preparePreviewState(project(studio), runtime);
        Map<String, String[]> registered = new HashMap<>();
        for (String line : Files.readAllLines(manifest)) {
            String[] fields = line.split(":");
            assertNull("Duplicate manifest path: " + fields[2], registered.put(fields[2], fields));
        }
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", new HtmlPreviewLauncher.PreviewHttpHandler(runtime, manifest));
        server.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/assets/";
            Map<String, String> sources = new HashMap<>();
            for (RuntimeShaderResources.Resource resource : RuntimeShaderResources.bundledResources()) {
                if (resource.directory()) continue;
                String path = resource.path();
                String[] entry = registered.get(path);
                assertNotNull("Not registered: " + path, entry);
                assertEquals("Must preload: " + path, "1", entry[4]);
                assertEquals("Internal binary", "i:b", entry[0] + ":" + entry[1]);
                HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(URI.create(base + path)).build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals("Not served: " + path, 200, response.statusCode());
                try (var input = getClass().getClassLoader().getResourceAsStream(path)) {
                    assertNotNull(input);
                    assertArrayEquals("Wrong dependency bytes: " + path, input.readAllBytes(), response.body());
                }
                assertEquals(response.body().length, Long.parseLong(entry[3]));
                sources.put(path, new String(response.body(), StandardCharsets.UTF_8));
            }
            JsonValue catalog = new JsonReader().parse(sources.get("shaders/examples/catalog.json"));
            assertTrue(catalog.size > 0);
            for (JsonValue item : catalog) {
                String root = "shaders/examples/" + item.getString("path") + "/";
                if (item.getString("kind").equals("MATERIAL")) {
                    assertNotNull(root, sources.get(root + "shader.json"));
                    assertNotNull(root, sources.get(root + "surface.glsl"));
                } else {
                    for (String variant : List.of("desktop-gl30", "es3-webgl2")) {
                        assertNotNull(root, sources.get(root + variant + "/" + item.getString("name") + ".vert"));
                        assertNotNull(root, sources.get(root + variant + "/" + item.getString("name") + ".frag"));
                    }
                }
            }
            assertNotNull(sources.get("shaders/examples/material/lit-dissolve/mask.glsl"));
            assertNotNull(sources.get("shaders/includes/pixscape_common.glsl"));
            assertNotNull(sources.get("shaders/includes/pixscape_entity_params.glsl"));
            HttpResponse<String> projectCatalog = client.send(HttpRequest.newBuilder(
                            URI.create(base + "pixscape-project/shaders/examples/catalog.json")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals("[]", projectCatalog.body());
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void productionTemplate_hasNoDevelopmentOrLogoArtifacts() throws Exception {
        Path template = Path.of("src/main/resources/html-preview-template");
        assertFalse(Files.exists(template.resolve("WEB-INF")));
        assertFalse(Files.exists(template.resolve("htmlplayer")));
        assertFalse(Files.exists(template.resolve("assets/startup-logo.png")));
        assertFalse(Files.exists(template.resolve("assets/pixscape-project")));
        assertTrue(Files.isRegularFile(template.resolve("assets")
                .resolve(HudBuiltInLabelStyle.FONT_DESCRIPTOR)));
        String index = Files.readString(template.resolve("index.html"), StandardCharsets.UTF_8);
        assertFalse(index.toLowerCase().contains("libgdx.png"));
        assertFalse(index.toLowerCase().contains("logo.png"));
    }

    @Test
    public void packagedPlayerMatchesExplicitTemplate() throws Exception {
        Path generated = Path.of("src/main/resources/html-preview-template");
        Path packaged = Path.of("build/resources/main/html-preview-template");
        for (String name : List.of("index.html", "pixscape-preview.js", "app.js", "app.wasm",
                "app.wasm-runtime.js", "scripts/gdx.wasm.js", "scripts/howler.js")) {
            assertEquals(name, -1L, Files.mismatch(generated.resolve(name), packaged.resolve(name)));
        }
    }

    @Test
    public void closingAdmissionWaitsForAnInFlightGetAndRejectsNewOnes() throws Exception {
        var runtime = temp.newFolder("drain").toPath();
        var page = runtime.resolve("page.png");
        Files.write(page, new byte[16 * 1024 * 1024]);
        var handler = new HtmlPreviewLauncher.PreviewHttpHandler(runtime, runtime.resolve("manifest"));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();
        try (var client = HttpClient.newHttpClient()) {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/assets/pixscape-project/page.png");
            var get = HttpRequest.newBuilder(uri).build();
            var response = client.send(get, HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode());
            try (var stream = response.body()) {
                handler.stopAccepting();
                var drained = java.util.concurrent.CompletableFuture.runAsync(handler::drain);
                assertThrows(java.util.concurrent.TimeoutException.class,
                        () -> drained.get(100, java.util.concurrent.TimeUnit.MILLISECONDS));
                assertEquals(Files.size(page), stream.transferTo(java.io.OutputStream.nullOutputStream()));
                drained.get(5, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertEquals(503, client.send(get, HttpResponse.BodyHandlers.discarding()).statusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void servesEncodedNamesAndWasmWithoutCaching() throws Exception {
        Path runtime = temp.newFolder("encoded").toPath();
        String name = "été #1 + 20%.txt";
        write(runtime, name);
        Path manifest = HtmlPreviewLauncher.preparePreviewState(project(temp.newFolder("source").toPath()), runtime);
        assertTrue(Files.readAllLines(manifest).contains("i:b:pixscape-project/" + name + ":1:1"));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", new HtmlPreviewLauncher.PreviewHttpHandler(runtime, manifest));
        server.start();
        try (HttpClient http = HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            var index = http.send(HttpRequest.newBuilder(URI.create(base + "assets/assets.txt")).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, index.statusCode());
            assertArrayEquals(Files.readAllBytes(manifest), index.body());
            URI url = URI.create(base + "assets/pixscape-project/%C3%A9t%C3%A9%20%231%20%2B%2020%25.txt");
            var response = http.send(HttpRequest.newBuilder(url).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals("x", response.body());
            assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
            var head = http.send(HttpRequest.newBuilder(URI.create(base + "app.wasm")).HEAD().build(),
                    HttpResponse.BodyHandlers.discarding());
            assertEquals(200, head.statusCode());
            assertEquals("application/wasm", head.headers().firstValue("Content-Type").orElseThrow());
        } finally {
            server.stop(0);
        }
    }

    private static void write(Path root, String relative) throws Exception {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "x", StandardCharsets.UTF_8);
    }

    private static String manifestLine(List<String> lines, String path) {
        return lines.stream().filter(line -> line.startsWith("i:b:" + path + ":"))
                .findFirst().orElseThrow(() -> new AssertionError("Missing manifest path: " + path));
    }
}
