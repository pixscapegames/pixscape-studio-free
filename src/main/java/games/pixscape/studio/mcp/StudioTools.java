package games.pixscape.studio.mcp;

import games.pixscape.studio.automation.StudioAutomation;
import games.pixscape.studio.automation.StudioAutomation.Edit;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.automation.StudioAutomation.Page;
import games.pixscape.studio.automation.StudioAutomation.Position;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Supplier;

final class StudioTools {
    private static final Map<String, Object> STRING = Map.of("type", "string");
    private static final Map<String, Object> REF = Map.of("type", "string", "minLength", 1, "maxLength", 64);
    private static final Map<String, Object> INTEGER = Map.of("type", "integer", "minimum", 0, "maximum", Long.MAX_VALUE);
    private static final ToolAnnotations READ = ToolAnnotations.builder().readOnlyHint(true).openWorldHint(false).build();
    private static final Map<String, Object> NUMBER = Map.of("type", "number");
    private static final Map<String, Object> BOOL = Map.of("type", "boolean");
    private static final Map<String, Object> POSITION = object(Map.of("x", NUMBER, "y", NUMBER));
    private static final Map<String, Object> CHANGE = object(Map.of(
            "entityRef", REF, "before", nullable(POSITION), "position", POSITION, "changed", BOOL,
            "revision", INTEGER, "undoToken", nullable(REF)), "before", "undoToken");

    private final StudioQueue queue;
    private final Supplier<StudioAutomation> factory;
    // Accessed only from Studio. Eviction revokes all handles, never transfers them to another session.
    private final LinkedHashMap<String, StudioAutomation> sessions = new LinkedHashMap<>(16, 0.75f, true);

    StudioTools(StudioQueue queue, Supplier<StudioAutomation> factory) {
        this.queue = queue;
        this.factory = factory;
    }

    void register(McpServer.StreamableSyncSpecification server) {
        var pagination = Map.of("offset", Map.of("type", "integer", "minimum", 0, "maximum", Integer.MAX_VALUE),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 100, "default", 50));
        var layer = object(Map.of("layerRef", REF, "type", STRING, "locked", BOOL));
        var sprite = object(Map.of("entityRef", REF, "position", POSITION));
        var asset = object(Map.of("assetRef", REF, "name", STRING));
        var scene = object(Map.of("name", STRING, "sceneRef", REF, "revision", INTEGER, "activeLayer", nullable(layer),
                "sprites", array(sprite), "offset", INTEGER, "limit", INTEGER, "total", INTEGER,
                "cursor", INTEGER, "dirty", BOOL), "activeLayer");
        register(server, Tool.builder("get_scene", object(pagination, "offset", "limit"))
                .annotations(READ)
                .description("Read the active scene and root sprite world pivots. Default 50, maximum 100.")
                .outputSchema(scene).build(), (studio, args) -> studio.scene(page(args)));
        register(server, Tool.builder("list_assets", object(Map.of("sceneRef", REF,
                        "offset", pagination.get("offset"), "limit", pagination.get("limit")), "offset", "limit"))
                .annotations(READ)
                .description("List registered standalone PNG and JPEG images. Default 50, maximum 100.")
                .outputSchema(object(Map.of("images", array(asset), "offset", INTEGER, "limit", INTEGER, "total", INTEGER)))
                .build(), (studio, args) -> studio.assets((String) args.get("sceneRef"), page(args)));
        register(server, Tool.builder("create_sprite", editSchema("assetRef"))
                .description("Create a sprite centered at absolute world x,y on the active layer.")
                .outputSchema(CHANGE).build(), (studio, args) -> studio.create(edit(args), (String) args.get("assetRef")));
        register(server, Tool.builder("move_entity", editSchema("entityRef"))
                .description("Move a sprite created by this session to absolute world pivot x,y.")
                .outputSchema(CHANGE).build(), (studio, args) -> studio.move(edit(args), (String) args.get("entityRef")));
        register(server, Tool.builder("undo", object(Map.of("sceneRef", REF, "expectedRevision", INTEGER, "undoToken", REF)))
                .description("Undo only this session's verified latest edit. Never retry an uncertain edit.")
                .outputSchema(object(Map.of("entityRef", REF, "exists", BOOL, "position", nullable(POSITION),
                        "revision", INTEGER), "position")).build(), (studio, args) -> studio.undo(
                                (String) args.get("sceneRef"), revision(args), (String) args.get("undoToken")));
    }

    private void register(McpServer.StreamableSyncSpecification server, Tool tool,
                          BiFunction<StudioAutomation, Map<String, Object>, Object> handler) {
        server.toolCall(tool, (exchange, request) -> {
            String id = exchange.sessionId();
            Map<String, Object> args = request.arguments() == null ? Map.of() : Map.copyOf(request.arguments());
            try {
                Object result = queue.call(() -> {
                    var studio = sessions.computeIfAbsent(id, key -> factory.get());
                    if (sessions.size() > 16) {
                        sessions.pollFirstEntry();
                    }
                    return handler.apply(studio, args);
                });
                return CallToolResult.builder().structuredContent(result).build();
            } catch (Failure failure) {
                String code = failure.getMessage();
                return CallToolResult.builder().isError(true).addTextContent(code)
                        .structuredContent(Map.of("code", code)).build();
            }
        });
    }

    void clear() {
        sessions.clear();
    }

    private static Page page(Map<String, Object> args) {
        return new Page(((Number) args.getOrDefault("offset", 0)).intValue(),
                ((Number) args.getOrDefault("limit", 50)).intValue());
    }

    private static long revision(Map<String, Object> args) {
        return ((Number) args.get("expectedRevision")).longValue();
    }

    private static Edit edit(Map<String, Object> args) {
        return new Edit((String) args.get("sceneRef"), (String) args.get("layerRef"), revision(args),
                new Position(((Number) args.get("x")).floatValue(), ((Number) args.get("y")).floatValue()));
    }

    private static Map<String, Object> editSchema(String target) {
        return object(Map.of("sceneRef", REF, "layerRef", REF, target, REF,
                "expectedRevision", INTEGER, "x", NUMBER, "y", NUMBER));
    }

    private static Map<String, Object> object(Map<String, ?> properties, String... optional) {
        var excluded = List.of(optional);
        return Map.of("type", "object", "properties", properties, "additionalProperties", false,
                "required", properties.keySet().stream().filter(key -> !excluded.contains(key)).sorted().toList());
    }

    private static Map<String, Object> array(Map<String, Object> items) {
        return Map.of("type", "array", "items", items, "maxItems", 100);
    }

    private static Map<String, Object> nullable(Map<String, Object> type) {
        return Map.of("anyOf", List.of(type, Map.of("type", "null")));
    }
}
