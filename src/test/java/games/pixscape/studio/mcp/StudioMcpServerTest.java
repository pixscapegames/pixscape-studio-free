package games.pixscape.studio.mcp;

import games.pixscape.studio.automation.StudioAutomation;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.service.asset.AnimationImportService;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.json.schema.jackson3.JacksonJsonSchemaValidatorSupplier;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import org.junit.Rule;
import org.junit.Test;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.Assert.*;

public class StudioMcpServerTest {
    @Test
    public void captureHudValidatesDimensionsRevisionAndCombinedTargetsBeforeDispatch() {
        var base = Map.<String, Object>of("hudRef", "current", "expectedRevision", 0L);
        var defaults = HudSchema.parseCapture(base);
        assertEquals(1280, defaults.width());
        assertEquals(720, defaults.height());
        assertTrue(defaults.query().cellRefs().isEmpty());
        var ids = IntStream.range(0, 100).mapToObj(i -> "cell-" + i).toList();
        var full = new HashMap<>(base);
        full.put("cellRefs", ids);
        full.put("maxWidth", 1);
        full.put("maxHeight", 2048);
        assertEquals(ids, HudSchema.parseCapture(full).query().cellRefs());
        full.put("nodeRefs", List.of("another"));
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseCapture(full));
        for (var entry : Map.of("name", "a", "sceneRef", "s", "hudRef", "a/b", "maxWidth", 2049,
                "maxHeight", 0, "expectedRevision", -1, "cellRefs", List.of("same", "same"),
                "nodeRefs", List.of(1), "action", "edit", "rectangle", Map.of()).entrySet()) {
            var args = new HashMap<>(base);
            args.put(entry.getKey(), entry.getValue());
            assertThrows(entry.getKey(), IllegalArgumentException.class, () -> HudSchema.parseCapture(args));
        }
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseCapture(Map.of("hudRef", "h")));
        assertThrows(IllegalArgumentException.class, () ->
                HudSchema.parseCapture(Map.of("hudRef", "h", "expectedRevision", 1.5)));
    }

    @Test
    public void internalDiagnosticsStayOutOfDirectAndStagedSdkResponses() throws Exception {
        String diagnostic = "private-path-" + UUID.randomUUID();
        try (var server = StudioMcpServer.start(true, token, 0, Runnable::run, () -> {
            throw new IllegalStateException(diagnostic);
        }, messages::add)) {
            var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + server.port())
                    .endpoint("/mcp").addHttpRequestCustomizer((builder, method, uri, body, context) ->
                            builder.header("Authorization", "Bearer " + token)).build();
            try (var client = McpClient.sync(transport).build()) {
                client.initialize();
                for (String name : List.of("get_scene", "inspect_hud")) {
                    var reply = client.callTool(new CallToolRequest(name, Map.of(), null));
                    assertEquals(Boolean.TRUE, reply.isError());
                    var data = (Map<?, ?>) reply.structuredContent();
                    assertEquals(name.equals("get_scene") ? "OUTCOME_UNKNOWN" : "HUD_READ_FAILED", data.get("code"));
                    assertFalse(reply.toString().contains(diagnostic));
                    assertFalse(reply.toString().contains("IllegalStateException"));
                }
            }
        }
    }

    private final String token = UUID.randomUUID().toString();
    private final ArrayList<String> messages = new ArrayList<>();

    private StudioMcpServer start(boolean enabled, String bearer, int port) {
        return StudioMcpServer.start(enabled, bearer, port, Runnable::run,
                () -> new StudioAutomation(new EditorDocumentManager(), context -> true,
                        () -> null, () -> false, null), messages::add);
    }

    @Rule
    public final org.junit.rules.TemporaryFolder directory = new org.junit.rules.TemporaryFolder();

    @Test
    public void longAnimationsKeepTheirFullCountWithinBothResponseSchemas() throws Exception {
        var clip = new AnimationImportService.Clip("default", 0, 255, false, null, null);
        var spec = new AnimationImportService.Spec("Long", null, null, 12, "default", List.of(clip));
        var sizes = IntStream.rangeClosed(1, 256).mapToObj(i -> new AnimationImportService.Size(i, 2)).toList();
        var approval = new AnimationImportService.Approval(null, null, null, "", "", spec, List.of(), sizes);
        var summary = StudioTools.summary(approval);
        assertEquals(256, summary.get("frameCount"));
        assertEquals(257, summary.get("estimatedFileWrites"));
        var frames = (List<?>) summary.get("frames");
        assertEquals(100, frames.size());
        assertEquals(Map.of("width", 1, "height", 2), frames.getFirst());
        assertEquals(Map.of("width", 100, "height", 2), frames.getLast());
        var validator = new JacksonJsonSchemaValidatorSupplier().get();
        try (var server = StudioMcpServer.start(true, token, 0, Runnable::run,
                () -> new StudioAutomation(new EditorDocumentManager(), context -> true,
                        () -> null, () -> false, null), messages::add, directory.newFolder().getAbsolutePath())) {
            var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + server.port())
                    .endpoint("/mcp").addHttpRequestCustomizer((builder, method, uri, body, context) ->
                            builder.header("Authorization", "Bearer " + token)).build();
            try (var client = McpClient.sync(transport).build()) {
                client.initialize();
                var tools = client.listTools().tools();
                for (String name : List.of("preview_animation_asset", "create_animation_asset")) {
                    var tool = tools.stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
                    var result = new HashMap<>(summary);
                    if (name.startsWith("preview")) {
                        result.put("creationToken", "preview");
                    } else {
                        result.put("created", true);
                        result.put("assetRef", "animation");
                    }
                    var validation = validator.validate(tool.outputSchema(), result);
                    assertTrue(validation.errorMessage(), validation.valid());
                }
            }
        }
    }

    @Test
    public void imageImportsAreOptInAndDoNotRelaxTheRequestSchema() throws Exception {
        String valid = directory.newFolder("input").getAbsolutePath();
        for (String root : new String[]{valid + "/missing", valid}) {
            try (var server = StudioMcpServer.start(true, token, 0, Runnable::run,
                    () -> new StudioAutomation(new EditorDocumentManager(), context -> true,
                            () -> null, () -> false, null), messages::add, root)) {
                var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + server.port())
                        .endpoint("/mcp").addHttpRequestCustomizer((builder, method, uri, body, context) ->
                                builder.header("Authorization", "Bearer " + token)).build();
                try (var client = McpClient.sync(transport).build()) {
                    client.initialize();
                    var tools = client.listTools().tools();
                    assertEquals(root.equals(valid) ? 57 : 49, tools.size());
                    if (!root.equals(valid)) {
                        continue;
                    }
                    var preview = tools.stream().filter(t -> t.name().equals("preview_image_import")).findFirst().orElseThrow();
                    var publish = tools.stream().filter(t -> t.name().equals("import_image_asset")).findFirst().orElseThrow();
                    var animation = tools.stream().filter(t -> t.name().equals("preview_animation_asset")).findFirst().orElseThrow();
                    var create = tools.stream().filter(t -> t.name().equals("create_animation_asset")).findFirst().orElseThrow();
                    assertEquals(Boolean.TRUE, animation.annotations().readOnlyHint());
                    assertEquals(Boolean.FALSE, create.annotations().idempotentHint());
                    var spec = new java.util.HashMap<String, Object>();
                    spec.put("sceneRef", "s");
                    spec.put("name", "Mage");
                    var absent = Map.of("code", "NO_ACTIVE_SCENE");
                    assertNotEquals(absent, client.callTool(new CallToolRequest(animation.name(), spec, null)).structuredContent());
                    spec.put("sheet", Map.of("sourceFile", "mage.png", "frameWidth", 64, "frameHeight", 96));
                    assertEquals(absent, client.callTool(new CallToolRequest(animation.name(), spec, null)).structuredContent());
                    spec.put("frameRefs", java.util.List.of("a", "a"));
                    assertNotEquals(absent, client.callTool(new CallToolRequest(animation.name(), spec, null)).structuredContent());
                    spec.remove("sheet");
                    assertEquals(absent, client.callTool(new CallToolRequest(animation.name(), spec, null)).structuredContent());
                    spec.put("clips", java.util.List.of(Map.of("name", "x", "start", 0, "end", 1, "other", true)));
                    assertNotEquals(absent, client.callTool(new CallToolRequest(animation.name(), spec, null)).structuredContent());
                    spec.clear();
                    spec.put("sceneRef", "s");
                    spec.put("creationToken", "t");
                    assertEquals(absent, client.callTool(new CallToolRequest(create.name(), spec, null)).structuredContent());
                    spec.put("name", "Other");
                    assertNotEquals(absent, client.callTool(new CallToolRequest(create.name(), spec, null)).structuredContent());
                    var particle = tools.stream().filter(t -> t.name().equals("preview_particle_asset")).findFirst().orElseThrow();
                    var effect = tools.stream().filter(t -> t.name().equals("create_particle_asset")).findFirst().orElseThrow();
                    assertEquals(Boolean.TRUE, particle.annotations().readOnlyHint());
                    assertEquals(Boolean.FALSE, effect.annotations().idempotentHint());
                    var emitter = new java.util.HashMap<String, Object>();
                    emitter.put("continuous", true);
                    emitter.put("durationMs", 3000);
                    emitter.put("emissionPerSecond", 8);
                    emitter.put("maxParticles", 32);
                    emitter.put("lifeMs", Map.of("min", 1500, "max", 2500));
                    emitter.put("spawnWidth", 120);
                    emitter.put("spawnHeight", 36);
                    emitter.put("speed", Map.of("min", 8, "max", 20));
                    emitter.put("angleDeg", Map.of("min", 65, "max", 115));
                    emitter.put("size", 6);
                    emitter.put("tint", "#FFDB73");
                    emitter.put("alpha", java.util.List.of(Map.of("time", 0, "value", 0), Map.of("time", 1, "value", 1)));
                    emitter.put("additive", true);
                    var plan = Map.<String, Object>of("sceneRef", "s", "name", "Fireflies", "imageRef", "i", "emitter", emitter);
                    assertEquals(absent, client.callTool(new CallToolRequest(particle.name(), plan, null)).structuredContent());
                    for (var entry : Map.of("text", "file.p", "maxParticles", 513, "durationMs", .5, "size", 0,
                            "speed", Map.of("min", 1, "max", 2, "path", "a"), "alpha", java.util.List.of(),
                            "tint", "#12345678", "lifeMs", Map.of("min", 1)).entrySet()) {
                        var previous = emitter.put(entry.getKey(), entry.getValue());
                        var invalid = client.callTool(new CallToolRequest(particle.name(), plan, null));
                        assertTrue(invalid.isError());
                        assertNotEquals(absent, invalid.structuredContent());
                        if (previous == null) {
                            emitter.remove(entry.getKey());
                        } else {
                            emitter.put(entry.getKey(), previous);
                        }
                    }
                    assertNotEquals(absent, client.callTool(new CallToolRequest(effect.name(), spec, null)).structuredContent());
                    assertEquals(Boolean.TRUE, preview.annotations().readOnlyHint());
                    assertEquals(Boolean.FALSE, publish.annotations().readOnlyHint());
                    assertEquals(Boolean.FALSE, publish.annotations().idempotentHint());
                    assertEquals(Boolean.FALSE, publish.annotations().destructiveHint());
                    for (String tool : new String[]{preview.name(), publish.name()}) {
                        var args = new java.util.HashMap<String, Object>();
                        args.put("sceneRef", "s");
                        assertTrue(client.callTool(new CallToolRequest(tool, args, null)).isError());
                        args.put(tool.equals(preview.name()) ? "sourceFile" : "importToken", "test.png");
                        var validCall = client.callTool(new CallToolRequest(tool, args, null));
                        assertEquals(Map.of("code", "NO_ACTIVE_SCENE"), validCall.structuredContent());
                        args.put("path", "other");
                        var extra = client.callTool(new CallToolRequest(tool, args, null));
                        assertTrue(extra.isError());
                        assertNotEquals(validCall.structuredContent(), extra.structuredContent());
                    }
                }
            }
        }
        assertFalse(messages.toString().contains(valid));
        assertFalse(messages.toString().contains(token));
    }

    @Test
    public void disabledOrMissingSecretNeverStarts() {
        assertNull(start(false, token, 0));
        assertTrue(messages.isEmpty());
        assertNull(start(true, null, 0));
        assertNull(start(true, " ", 0));
        assertEquals(2, messages.size());
    }

    @Test
    public void bindFailureIsNonFatalAndCloseReleasesPort() throws Exception {
        int port;
        try (var server = start(true, token, 0)) {
            port = server.port();
            assertNull(start(true, token, port));
            assertFalse(messages.toString().contains(token));
        }
        try (var socket = new ServerSocket(port, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            assertEquals(port, socket.getLocalPort());
        }
    }

    @Test
    public void authenticatesAllMethodsRejectsOriginsAndLimitsMessages() throws Exception {
        try (var server = start(true, token, 0); var http = HttpClient.newHttpClient()) {
            var uri = URI.create("http://127.0.0.1:" + server.port() + "/mcp");
            var discard = HttpResponse.BodyHandlers.discarding();
            for (String method : new String[]{"GET", "POST", "DELETE"}) {
                var request = HttpRequest.newBuilder(uri).method(method, HttpRequest.BodyPublishers.noBody());
                assertEquals(401, http.send(request.build(), discard).statusCode());
                request.header("Authorization", "Bearer invalid");
                assertEquals(401, http.send(request.build(), discard).statusCode());
                request.setHeader("Authorization", "Bearer " + token).header("Origin", "https://example.org");
                var reply = http.send(request.build(), discard);
                assertEquals(403, reply.statusCode());
                assertTrue(reply.headers().firstValue("Access-Control-Allow-Origin").isEmpty());
            }
            var large = HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofString("a".repeat(65537))).build();
            assertEquals(413, http.send(large, discard).statusCode());
        }
    }

    @Test
    public void jointRemovalHasSignedImpactAndRejectsAnUnrelatedPatch() {
        try (var server = start(true, token, 0)) {
            var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + server.port())
                    .endpoint("/mcp").addHttpRequestCustomizer((builder, method, uri, body, context) ->
                            builder.header("Authorization", "Bearer " + token)).build();
            try (var client = McpClient.sync(transport).build()) {
                client.initialize();
                String name = "edit_physics_joint";
                var tool = client.listTools().tools().stream().filter(t -> t.name().equals(name)).findFirst().orElseThrow();
                var request = new java.util.HashMap<String, Object>(Map.of("sceneRef", "s", "expectedRevision", 1,
                        "action", "remove", "jointRef", "j"));
                assertEquals(Map.of("code", "NO_ACTIVE_SCENE"),
                        client.callTool(new CallToolRequest(name, request, null)).structuredContent());
                request.put("patch", Map.of("lengthM", 3));
                var rejected = client.callTool(new CallToolRequest(name, request, null));
                assertTrue(rejected.isError());
                assertNotEquals(Map.of("code", "NO_ACTIVE_SCENE"), rejected.structuredContent());
                var units = Map.of("anchors", "localWorldUnits", "pivot", "worldUnits", "length", "m",
                        "angles", "rad", "motorSpeed", "rad/s", "maxMotorTorque", "N*m", "frequency", "Hz");
                var reply = new java.util.HashMap<String, Object>(Map.of("sceneRef", "s", "bodyARef", "a", "bodyBRef", "b",
                        "action", "remove", "revision", 2, "changed", true, "wouldChange", true, "previewOnly", false,
                        "undoToken", "u", "after", Map.of("present", false)));
                var point = Map.of("x", 0, "y", 0);
                reply.put("before", Map.of("type", "DISTANCE", "anchorA", point, "anchorB", point,
                        "lengthM", 3, "dampingRatio", 0, "frequencyHz", 0, "collideConnected", false));
                reply.put("impact", Map.of("targetJointRef", "j", "removedJointRefs", java.util.List.of("j"),
                        "pixelsPerMeter", 64, "units", units, "jointCountDelta", -1));
                var validator = new io.modelcontextprotocol.json.schema.jackson3.JacksonJsonSchemaValidatorSupplier().get();
                var result = validator.validate(tool.outputSchema(), reply);
                assertTrue(result.errorMessage(), result.valid());
            }
        }
    }

    @Test
    public void sdkHandshakeDiscoveryStrictSchemaAndToolFailure() {
        try (var server = start(true, token, 0)) {
            var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + server.port())
                    .endpoint("/mcp").addHttpRequestCustomizer((builder, method, uri, body, context) ->
                            builder.header("Authorization", "Bearer " + token)).build();
            try (var client = McpClient.sync(transport).build()) {
                assertNotNull(client.initialize().capabilities().tools());
                for (Tool tool : client.listTools().tools()) {
                    if ("delete_layer".equals(tool.name())) {
                        assertEquals(Boolean.TRUE, tool.annotations().destructiveHint());
                        assertEquals(Boolean.FALSE, tool.annotations().readOnlyHint());
                    }
                    if (!java.util.Set.of("align_entities", "apply_batch", "configure_scene_physics", "configure_spatial_actor", "configure_spatial_layer", "configure_tiled_depth", "edit_game_object", "edit_physics_body", "edit_physics_joint", "edit_physics_shape", "edit_spatial_volume", "edit_hud", "undo_hud", "open_hud_screen", "set_scene_hud", "instantiate_game_object", "move_entity", "create_sprite", "create_entity_from_asset", "undo", "set_properties",
                            "select_entities", "duplicate_entities", "duplicate_entity", "move_to_layer", "delete_entity", "transform_entities",
                            "create_layer", "set_active_layer", "set_layer_properties", "reorder_layer", "delete_layer", "set_viewport", "frame_entities").contains(tool.name())) {
                        assertEquals(Boolean.TRUE, tool.annotations().readOnlyHint());
                    }
                }
                assertEquals(java.util.List.of("align_entities", "apply_batch", "capture_hud", "capture_viewport", "configure_scene_physics", "configure_spatial_actor", "configure_spatial_layer", "configure_tiled_depth", "create_entity_from_asset", "create_layer", "create_sprite", "delete_entity", "delete_layer",
                                "duplicate_entities", "duplicate_entity", "edit_game_object", "edit_hud", "edit_physics_body", "edit_physics_joint", "edit_physics_shape", "edit_spatial_volume", "frame_entities",
                                "get_editable_properties",
                                "get_entity", "get_scene", "get_selection", "get_viewport", "inspect_game_object", "inspect_hud", "inspect_physics", "inspect_tiled_spatial", "instantiate_game_object", "list_assets", "list_entities",
                                "list_layers", "list_placeable_assets", "move_entity", "move_to_layer", "open_hud_screen", "reorder_layer", "select_entities", "set_active_layer",
                                "set_layer_properties", "set_properties", "set_scene_hud", "set_viewport", "transform_entities", "undo", "undo_hud"),
                        client.listTools().tools().stream().map(Tool::name).sorted().toList());
                var write = client.listTools().tools().stream().filter(t -> t.name().equals("set_viewport"))
                        .findFirst().orElseThrow();
                assertEquals(Boolean.FALSE, write.annotations().readOnlyHint());
                var frame = client.listTools().tools().stream().filter(t -> t.name().equals("frame_entities"))
                        .findFirst().orElseThrow();
                assertEquals(write.annotations(), frame.annotations());
                var spatialRequest = Map.<String, Object>of("sceneRef", "s", "entityRef", "e",
                        "expectedRevision", 0, "action", "enable");
                assertEquals(Map.of("code", "NO_ACTIVE_SCENE"), client.callTool(
                        new CallToolRequest("configure_spatial_actor", spatialRequest, null)).structuredContent());
                for (String invalidKey : java.util.List.of("action", "extra", "previewOnly")) {
                    var malformed = new java.util.HashMap<>(spatialRequest);
                    malformed.put(invalidKey, "remove");
                    var rejected = client.callTool(new CallToolRequest("configure_spatial_actor", malformed, null));
                    assertTrue(rejected.isError());
                    assertNotEquals(Map.of("code", "NO_ACTIVE_SCENE"), rejected.structuredContent());
                }
                var input = new java.util.HashMap<String, Object>();
                input.put("sceneRef", "s");
                input.put("expectedRevision", 0);
                input.put("expectedView", "v");
                input.put("entityRefs", java.util.List.of("one"));
                assertEquals(Map.of("code", "NO_ACTIVE_SCENE"),
                        client.callTool(new CallToolRequest(frame.name(), input, null)).structuredContent());
                for (String key : input.keySet()) {
                    var partial = new java.util.HashMap<>(input);
                    partial.remove(key);
                    var invalid = client.callTool(new CallToolRequest(frame.name(), partial, null));
                    assertTrue(invalid.isError());
                    assertNotEquals(Map.of("code", "NO_ACTIVE_SCENE"), invalid.structuredContent());
                }
                for (Object invalid : java.util.List.of(-1, .5, Long.MAX_VALUE, java.util.List.of(),
                        java.util.List.of("a", "a"), IntStream.range(0, 101).mapToObj(Integer::toString).toList())) {
                    var bad = new java.util.HashMap<>(input);
                    bad.put(invalid instanceof Number ? "paddingPx" : "entityRefs", invalid);
                    var rejected = client.callTool(new CallToolRequest(frame.name(), bad, null));
                    assertTrue(rejected.isError());
                    assertNotEquals(Map.of("code", "NO_ACTIVE_SCENE"), rejected.structuredContent());
                }
                Map<String, Object> position = Map.of("sceneRef", "s", "expectedView", "v", "x", -2, "y", 1);
                for (String key : position.keySet()) {
                    var partial = new java.util.HashMap<>(position);
                    partial.remove(key);
                    var invalid = client.callTool(new CallToolRequest(write.name(), partial, null));
                    assertTrue(invalid.isError());
                    assertNotEquals(Map.of("code", "NO_ACTIVE_SCENE"), invalid.structuredContent());
                }
                for (double zoom : new double[]{.1, 20}) {
                    var valid = new java.util.HashMap<>(position);
                    valid.put("zoom", zoom);
                    var refused = client.callTool(new CallToolRequest(write.name(), valid, null));
                    assertEquals(Map.of("code", "NO_ACTIVE_SCENE"), refused.structuredContent());
                }
                var result = client.callTool(new CallToolRequest("get_scene", Map.of(), null));
                assertTrue(result.isError());
                assertEquals(Map.of("code", "NO_ACTIVE_SCENE"), result.structuredContent());
                for (Map<String, Object> args : java.util.List.<Map<String, Object>>of(
                        Map.of("sceneRef", "s", "maxWidth", 0), Map.of("sceneRef", "s", "maxHeight", 2049),
                        Map.of("sceneRef", "s", "path", "ignored"), Map.of("sceneRef", "s"))) {
                    var refused = client.callTool(new CallToolRequest("capture_viewport", args, null));
                    assertTrue(refused.isError());
                    assertTrue(refused.content().stream().noneMatch(
                            io.modelcontextprotocol.spec.McpSchema.ImageContent.class::isInstance));
                }
                for (var bad : java.util.List.<Map<String, Object>>of(Map.of(),
                        Map.of("sceneRef", "s", "assetType", "TILE"), Map.of("sceneRef", "s", "offset", -1),
                        Map.of("sceneRef", "s", "limit", 0), Map.of("sceneRef", "s", "limit", 101),
                        Map.of("sceneRef", "s", "path", "file"))) {
                    var invalid = client.callTool(new CallToolRequest("list_placeable_assets", bad, null));
                    assertTrue(invalid.isError());
                    assertNotEquals(result.structuredContent(), invalid.structuredContent());
                }
                Map<String, Object> drop = Map.of("sceneRef", "s", "layerRef", "l", "expectedRevision", 0,
                        "assetRef", "a", "x", 1, "y", 1);
                for (String key : drop.keySet()) {
                    var missing = new java.util.HashMap<>(drop);
                    missing.remove(key);
                    var invalid = client.callTool(new CallToolRequest("create_entity_from_asset", missing, null));
                    assertTrue(invalid.isError());
                    assertNotEquals(result.structuredContent(), invalid.structuredContent());
                }
                for (String extra : java.util.List.of("assetType", "path", "fileName", "data", "id")) {
                    var extended = new java.util.HashMap<>(drop);
                    extended.put(extra, "image");
                    var invalid = client.callTool(new CallToolRequest("create_entity_from_asset", extended, null));
                    assertTrue(invalid.isError());
                    assertNotEquals(result.structuredContent(), invalid.structuredContent());
                }
                var large = new java.util.HashMap<>(drop);
                large.put("x", 1e100);
                assertEquals(Map.of("code", "INVALID_COORDINATES"), client.callTool(
                        new CallToolRequest("create_entity_from_asset", large, null)).structuredContent());
                Map<String, Object> target = Map.of("sceneRef", "s", "entityRef", "e");
                assertEquals(Map.of("code", "NO_ACTIVE_SCENE"), client.callTool(
                        new CallToolRequest("get_editable_properties", target, null)).structuredContent());
                for (var key : games.pixscape.studio.automation.SceneProperties.ALLOWED) {
                    if (games.pixscape.studio.service.property.EntityPropertyService.spatial(key)) {
                        var accepted = client.callTool(new CallToolRequest("set_properties", Map.of(
                                "sceneRef", "s", "entityRef", "e", "expectedRevision", 0, "expectedSpatial", "binding",
                                "properties", Map.of(key.id(), 8)), null));
                        assertEquals(result.structuredContent(), accepted.structuredContent());
                    }
                }
                for (String tool : java.util.List.of("duplicate_entity", "move_to_layer", "delete_entity")) {
                    for (var bad : java.util.List.<Map<String, Object>>of(target, Map.of("sceneRef", "s", "entityRef", "e",
                            "expectedRevision", 0, "selection", true))) {
                        var invalid = client.callTool(new CallToolRequest(tool, bad, null));
                        assertTrue(invalid.isError());
                        assertNotEquals(result.structuredContent(), invalid.structuredContent());
                    }
                }
                var duplicate = Map.of("operation", "duplicate_entity", "entityRef", "e");
                for (var invalidOps : java.util.List.of(java.util.List.of(), java.util.Collections.nCopies(129, duplicate),
                        java.util.List.of(Map.of("operation", "apply_batch", "entityRef", "e")),
                        java.util.List.of(Map.of("operation", "delete_entity", "entityRef", "e")),
                        java.util.List.of(Map.of("operation", "duplicate_entity", "entityRef", "e", "path", "file")),
                        java.util.List.of(Map.of("operation", "set_properties", "entityRef", "e",
                                "properties", Map.of("spatial.visual.width", 8))),
                        java.util.List.of(Map.of("operation", "set_properties", "entityRef", "e",
                                "properties", Map.of("visible", "false"))))) {
                    var invalid = client.callTool(new CallToolRequest("apply_batch", Map.of(
                            "sceneRef", "s", "expectedRevision", 0, "operations", invalidOps), null));
                    assertTrue(invalid.isError());
                    assertNotEquals(result.structuredContent(), invalid.structuredContent());
                }
                for (var props : java.util.List.of(Map.of(), Map.of("visible", "false"), Map.of("unknown", 1),
                        Map.of("transform.scaleX", 1.25, "transform.scaleY", "1.25"))) {
                    var invalid = client.callTool(new CallToolRequest("set_properties", Map.of(
                            "sceneRef", "s", "entityRef", "e", "expectedRevision", 0, "properties", props), null));
                    assertTrue(invalid.isError());
                    assertNotEquals(result.structuredContent(), invalid.structuredContent());
                }
                for (var refs : java.util.List.of(java.util.List.of("e", "e"), java.util.List.of(1),
                        java.util.stream.IntStream.range(0, 101).mapToObj(Integer::toString).toList())) {
                    var invalid = client.callTool(new CallToolRequest("select_entities", Map.of(
                            "sceneRef", "s", "entityRefs", refs, "expectedRevision", 0), null));
                    assertTrue(invalid.isError());
                    assertNotEquals(result.structuredContent(), invalid.structuredContent());
                }
                assertThrows(McpError.class, () -> client.callTool(new CallToolRequest("unknown", Map.of(), null)));
                var overflow = client.callTool(new CallToolRequest("move_entity", Map.of(
                        "sceneRef", "s", "layerRef", "l", "entityRef", "e", "expectedRevision", 0,
                        "x", 1e100, "y", 1), null));
                assertTrue(overflow.isError());
                assertEquals(Map.of("code", "INVALID_COORDINATES"), overflow.structuredContent());
                for (String key : new String[]{"extra", "limit"}) {
                    var invalid = client.callTool(new CallToolRequest("get_scene", Map.of(key, 101), null));
                    assertTrue(invalid.isError());
                    assertNotEquals(result.structuredContent(), invalid.structuredContent());
                }
            }
        }
    }
}
