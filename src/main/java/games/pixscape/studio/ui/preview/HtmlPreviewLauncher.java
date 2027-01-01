package games.pixscape.studio.ui.preview;

import com.badlogic.gdx.Gdx;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import games.pixscape.runtime.engine.PixscapeEngine;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.RuntimeExportPaths;
import games.pixscape.studio.exception.HtmlPreviewNotReadyException;
import games.pixscape.studio.helper.RuntimeShaderResources;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

public final class HtmlPreviewLauncher {

    private static final String MISSING_TEMPLATE_MESSAGE =
            "HTML preview template is missing. Rebuild it with buildHtmlPreviewTemplate.";
    private static final String TEMPLATE_RESOURCE = "html-preview-template/";
    private static final String TEMPLATE_ASSETS_RESOURCE = TEMPLATE_RESOURCE + "assets/";
    private static final String RUNTIME_ROUTE = "assets/" + PixscapeEngine.RUNTIME_DIR_NAME + "/";
    private static final String MANIFEST_ROUTE = "assets/assets.txt";
    private static final String STATIC_ASSET_ANCHOR = TEMPLATE_ASSETS_RESOURCE + "font/default.fnt";

    private static HttpServer activeServer;
    private static PreviewHttpHandler activeHandler;
    private static Runnable activeOnClosedCallback;

    private HtmlPreviewLauncher() {
    }

    public static synchronized void open(ProjectConfig cfg, Runnable onOpened, Runnable onClosed) {
        Objects.requireNonNull(cfg, "cfg");
        try {
            stop();
            Path runtimeRoot = getRequiredExportRoot(cfg).resolve(PixscapeEngine.RUNTIME_DIR_NAME);
            if (!Files.isDirectory(runtimeRoot)) {
                throw new IOException(
                        "HTML preview failed: missing runtime project directory: " + runtimeRoot);
            }

            var files = games.pixscape.studio.configuration.RuntimeDelivery.files(runtimeRoot).keySet();
            Path manifest = PreviewTarget.HTML.directory(cfg).resolve(MANIFEST_ROUTE);
            writeAssetsManifest(manifest, runtimeRoot, files);

            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            String prefix = "/" + java.util.UUID.randomUUID() + "/";
            activeHandler = new PreviewHttpHandler(runtimeRoot, manifest, prefix, files);
            server.createContext(prefix, activeHandler);
            server.start();
            activeServer = server;
            activeOnClosedCallback = onClosed;

            String url = "http://127.0.0.1:" + server.getAddress().getPort()
                    + prefix;
            Boolean override = games.pixscape.studio.configuration.EditorSettings.forwardLightingOverride();
            if (override != null) url += "?lighting=" + (override ? "forward" : "legacy");
            Gdx.app.log("HtmlPreviewLauncher", "HTML preview running at " + url);
            if (onOpened != null) onOpened.run();
            if (!Gdx.net.openURI(url)) {
                stop();
                throw new IOException("The browser could not be opened.");
            }
        } catch (IOException ex) {
            throw new com.badlogic.gdx.utils.GdxRuntimeException("Failed to start HTML preview: " + ex.getMessage(), ex);
        }
    }

    static Path preparePreviewState(ProjectConfig cfg, Path runtimeRoot) throws IOException {
        Path manifest = PreviewTarget.HTML.directory(cfg).resolve(MANIFEST_ROUTE);
        writeAssetsManifest(manifest, runtimeRoot);
        return manifest;
    }

    private static Path getRequiredExportRoot(ProjectConfig cfg) throws IOException {
        String exportRootPath = cfg.exportRootPathDir;
        if (exportRootPath == null || exportRootPath.isBlank()) {
            throw new IOException("HTML preview failed: export root is not configured.");
        }
        Path exportRoot = RuntimeExportPaths.userRootPath(Path.of(exportRootPath));
        if (!Files.isDirectory(exportRoot)) {
            throw new IOException(
                    "HTML preview failed: export root directory does not exist: " + exportRoot);
        }
        return exportRoot;
    }

    static void writeAssetsManifest(Path manifest, Path runtimeRoot) throws IOException {
        writeAssetsManifest(manifest, runtimeRoot,
                games.pixscape.studio.configuration.RuntimeDelivery.files(runtimeRoot).keySet());
    }

    private static void writeAssetsManifest(Path manifest, Path runtimeRoot, java.util.Set<Path> files)
            throws IOException {
        Map<String, ManifestEntry> entries = new HashMap<>();
        addStaticTemplateAssets(entries);
        // Gdx.files.internal("shaders/...") resolves engine resources outside the
        // project tree. Register and serve the same Runtime dependency as export.
        entries.put("shaders", new ManifestEntry(0L, true));
        for (RuntimeShaderResources.Resource resource : RuntimeShaderResources.bundledResources()) {
            entries.put(resource.path(), new ManifestEntry(resource.size(),
                    resource.directory()));
        }
        entries.put(PixscapeEngine.RUNTIME_DIR_NAME,
                new ManifestEntry(0L, true));
        for (Path file : files) {
            String prefix = PixscapeEngine.RUNTIME_DIR_NAME + "/";
            entries.put(prefix + file.toString().replace('\\', '/'),
                    new ManifestEntry(Files.size(runtimeRoot.resolve(file)), false));
            for (Path dir = file.getParent(); dir != null; dir = dir.getParent()) {
                entries.put(prefix + dir.toString().replace('\\', '/'), new ManifestEntry(0L, true));
            }
        }
        writeManifestAtomically(manifest, entries);
    }

    /**
     * Test helper for a materialized assets tree. Preview launches use the routed overload above.
     */
    static void writeAssetsManifest(Path assetsRoot) throws IOException {
        Map<String, ManifestEntry> entries = new HashMap<>();
        addTree(entries, assetsRoot, "");
        entries.remove("assets.txt");
        writeManifestAtomically(assetsRoot.resolve("assets.txt"), entries);
    }

    private static void addStaticTemplateAssets(Map<String, ManifestEntry> entries) throws IOException {
        ClassLoader loader = HtmlPreviewLauncher.class.getClassLoader();
        URL anchor = loader.getResource(STATIC_ASSET_ANCHOR);
        if (anchor == null) {
            throw new HtmlPreviewNotReadyException(MISSING_TEMPLATE_MESSAGE);
        }

        if ("file".equalsIgnoreCase(anchor.getProtocol())) {
            URL root = loader.getResource(TEMPLATE_ASSETS_RESOURCE);
            if (root == null) throw new IOException("Missing HTML preview assets directory.");
            try {
                addTree(entries, Path.of(root.toURI()), "");
                return;
            } catch (Exception ex) {
                throw new IOException("Failed to enumerate HTML preview assets.", ex);
            }
        }

        if ("jar".equalsIgnoreCase(anchor.getProtocol())) {
            JarURLConnection connection = (JarURLConnection) anchor.openConnection();
            connection.setUseCaches(false);
            try (JarFile jar = connection.getJarFile()) {
                Enumeration<JarEntry> jarEntries = jar.entries();
                while (jarEntries.hasMoreElements()) {
                    JarEntry entry = jarEntries.nextElement();
                    if (!entry.getName().startsWith(TEMPLATE_ASSETS_RESOURCE)) continue;
                    String relative = entry.getName().substring(TEMPLATE_ASSETS_RESOURCE.length());
                    if (relative.endsWith("/")) {
                        relative = relative.substring(0, relative.length() - 1);
                    }
                    if (relative.isEmpty()) continue;
                    entries.put(relative, new ManifestEntry(entry.getSize(), entry.isDirectory()));
                }
            }
            return;
        }

        throw new IOException("Unsupported HTML preview resource protocol: " + anchor.getProtocol());
    }

    private static void addTree(Map<String, ManifestEntry> entries, Path root,
                                String pathPrefix) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.toList()) {
                if (Files.isSymbolicLink(path) || !path.toRealPath().equals(path.toAbsolutePath().normalize())) {
                    throw new IOException("Unexpected HTML asset alias " + path);
                }
                String relative = root.relativize(path).toString().replace('\\', '/');
                if (relative.isEmpty()) continue;
                String manifestPath = pathPrefix.isEmpty() ? relative : pathPrefix + "/" + relative;
                boolean directory = Files.isDirectory(path);
                long size = directory ? 0L : Files.size(path);
                entries.put(manifestPath,
                        new ManifestEntry(size, directory));
            }
        }
    }

    private static void writeManifestAtomically(Path manifest,
                                                Map<String, ManifestEntry> entries) throws IOException {
        List<String> paths = new ArrayList<>(entries.keySet());
        Collections.sort(paths);
        StringBuilder body = new StringBuilder();
        for (String path : paths) {
            ManifestEntry entry = entries.get(path);
            if (body.length() > 0) body.append('\n');
            // gdx-teavm 1.7.1 AssetLoader.preload reads type, kind, path, size and overwrite.
            if (path.indexOf(':') >= 0 || path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0) {
                throw new IOException("Unsupported HTML preview asset name: " + path);
            }
            body.append(path.startsWith("com/badlogic/gdx/") ? "c:" : "i:")
                    .append(entry.directory ? "d:" : "b:").append(path)
                    .append(':').append(entry.size).append(":1");
        }

        Files.createDirectories(manifest.getParent());
        Path temporary = manifest.resolveSibling(manifest.getFileName() + ".tmp");
        Files.writeString(temporary, body, StandardCharsets.UTF_8);
        try {
            Files.move(temporary, manifest, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(temporary, manifest, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static synchronized void stop() {
        HttpServer server = activeServer;
        Runnable callback = activeOnClosedCallback;
        activeServer = null;
        activeOnClosedCallback = null;
        if (server != null) {
            activeHandler.stopAccepting();
            activeHandler.drain();
            server.stop(0);
            activeHandler = null;
        }
        if (callback != null) {
            try {
                callback.run();
            } catch (Throwable failure) {
                logStopFailure("HTML preview close callback failed.", failure);
            }
        }
    }

    private static void logStopFailure(String message, Throwable failure) {
        if (Gdx.app != null) {
            Gdx.app.error("HtmlPreviewLauncher", message, failure);
        } else {
            System.err.println("HtmlPreviewLauncher: " + message);
            if (failure != null) failure.printStackTrace(System.err);
        }
    }

    private static String mimeType(String path) {
        String value = path.toLowerCase();
        if (value.endsWith(".png")) return "image/png";
        if (value.endsWith(".jpg") || value.endsWith(".jpeg")) return "image/jpeg";
        if (value.endsWith(".webp")) return "image/webp";
        if (value.endsWith(".gif")) return "image/gif";
        if (value.endsWith(".mp3")) return "audio/mpeg";
        if (value.endsWith(".ogg")) return "audio/ogg";
        if (value.endsWith(".wav")) return "audio/wav";
        if (value.endsWith(".json")) return "application/json";
        if (value.endsWith(".xml")) return "application/xml";
        if (value.endsWith(".html")) return "text/html";
        if (value.endsWith(".js")) return "application/javascript";
        if (value.endsWith(".css")) return "text/css";
        if (value.endsWith(".wasm")) return "application/wasm";
        if (value.endsWith(".atlas") || value.endsWith(".frag")
                || value.endsWith(".vert") || value.endsWith(".glsl")
                || value.endsWith(".txt") || value.endsWith(".p")
                || value.endsWith(".fnt") || value.endsWith(GameObjectAsset.EXTENSION)
                || value.endsWith(".pixfragment")
                || value.endsWith(".pixfragment.json")) return "text/plain";
        return "application/octet-stream";
    }

    static final class PreviewHttpHandler implements HttpHandler {
        private final Path runtimeRoot;
        private final Path manifest;
        private final String prefix;
        private final java.util.Set<Path> files;
        private volatile boolean accepting = true;

        PreviewHttpHandler(Path runtimeRoot, Path manifest) {
            this(runtimeRoot, manifest, "/",
                    games.pixscape.studio.configuration.RuntimeDelivery.files(runtimeRoot).keySet());
        }

        PreviewHttpHandler(Path runtimeRoot, Path manifest, String prefix, java.util.Set<Path> files) {
            this.prefix = prefix;
            this.files = files;
            this.runtimeRoot = runtimeRoot.toAbsolutePath().normalize();
            this.manifest = manifest.toAbsolutePath().normalize();
        }

        @Override
        public synchronized void handle(HttpExchange exchange) throws IOException {
            if (!accepting) {
                sendMissing(exchange, 503);
                return;
            }
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            String method = exchange.getRequestMethod();
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                sendMissing(exchange, 405);
                return;
            }
            URI uri = exchange.getRequestURI();
            String path = uri.getPath();
            if (path == null || !path.startsWith(prefix)) {
                sendMissing(exchange, 404);
                return;
            }
            String route = path.equals(prefix) ? "index.html" : path.substring(prefix.length());

            if (route.contains("\\") || route.startsWith("/") || route.contains("../")
                    || route.indexOf(':') >= 0 || route.indexOf('\0') >= 0) {
                sendMissing(exchange, 404);
                return;
            }
            if (MANIFEST_ROUTE.equals(route)) {
                serveFile(exchange, method, manifest);
                return;
            }
            if (route.startsWith(RUNTIME_ROUTE)) {
                Path candidate = runtimeRoot.resolve(route.substring(RUNTIME_ROUTE.length()))
                        .toAbsolutePath().normalize();
                if (!candidate.startsWith(runtimeRoot) || !files.contains(runtimeRoot.relativize(candidate))
                    || !Files.isRegularFile(candidate)
                        || !candidate.toRealPath().startsWith(runtimeRoot.toRealPath())) {
                    sendMissing(exchange, 404);
                    return;
                }
                serveFile(exchange, method, candidate);
                return;
            }
            if (route.startsWith("assets/shaders/")) {
                serveResource(exchange, method, route.substring("assets/".length()));
                return;
            }
            serveResource(exchange, method, TEMPLATE_RESOURCE + route);
        }

        void stopAccepting() {
            accepting = false;
        }

        synchronized void drain() {
            // The server is stopped. Acquiring the handler monitor joins the last file read.
        }

        private static void serveFile(HttpExchange exchange, String method, Path file)
                throws IOException {
            if (!Files.isRegularFile(file)) {
                sendMissing(exchange, 404);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", mimeType(file.toString()));
            long size = Files.size(file);
            if ("HEAD".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, size);
            try (OutputStream output = exchange.getResponseBody()) {
                Files.copy(file, output);
            }
        }

        private static void serveResource(HttpExchange exchange, String method, String resource)
                throws IOException {
            URL url = HtmlPreviewLauncher.class.getClassLoader().getResource(resource);
            if (url == null || resource.contains("../")) {
                sendMissing(exchange, 404);
                return;
            }
            byte[] content;
            try (InputStream input = url.openStream()) {
                content = input.readAllBytes();
            }
            exchange.getResponseHeaders().set("Content-Type", mimeType(resource));
            if ("HEAD".equalsIgnoreCase(method)) {
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
                return;
            }
            exchange.sendResponseHeaders(200, content.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(content);
            }
        }

        private static void sendMissing(HttpExchange exchange, int status) throws IOException {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        }
    }

    private record ManifestEntry(long size, boolean directory) {
    }
}
