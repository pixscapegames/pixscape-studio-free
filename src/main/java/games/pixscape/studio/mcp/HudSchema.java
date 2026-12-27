package games.pixscape.studio.mcp;

import games.pixscape.studio.automation.HudReads;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class HudSchema {
    private static final Map<String, Object> REF = Map.of("type", "string", "minLength", 1, "maxLength", 64,
            "pattern", "^[a-zA-Z0-9-]+$");
    private static final Map<String, Object> TEXT = Map.of("type", "string", "maxLength", 4096);
    private static final Map<String, Object> BOOL = Map.of("type", "boolean");
    private static final Map<String, Object> INT = Map.of("type", "integer");
    private static final Map<String, Object> NUM = Map.of("type", "number");
    private static final Map<String, Object> NATURAL = Map.of("type", List.of("number", "null"));
    private static final Set<String> KINDS = Set.of("image", "font", "style", "skin");

    private HudSchema() {
    }

    private static Map<String, Object> object(String required, Object... groups) {
        var fields = new LinkedHashMap<String, Object>();
        for (int i = 0; i < groups.length; i += 2) {
            for (String key : ((String) groups[i]).split(" ")) {
                fields.put(key, groups[i + 1]);
            }
        }
        var keys = required.equals("*") ? fields.keySet().stream().sorted().toList()
                : required.isEmpty() ? List.of() : List.of(required.split(" "));
        return Map.of("type", "object", "properties", fields, "required", keys, "additionalProperties", false);
    }

    private static Map<String, Object> array(Object item) {
        return Map.of("type", "array", "items", item, "maxItems", 100);
    }

    static Map<String, Object> input() {
        return object("", "view", Map.of("type", "string", "default", "screen",
                        "enum", List.of("screen", "hierarchy", "node", "cell", "resources")),
                "hudRef nodeRef cellRef", REF,
                "kind", Map.of("type", "string", "enum", KINDS.stream().sorted().toList()),
                "expectedRevision", Map.of("type", "integer", "minimum", 0, "maximum", Long.MAX_VALUE),
                "offset", Map.of("type", "integer", "minimum", 0, "maximum", Integer.MAX_VALUE),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 100, "default", 50));
    }

    static HudReads.Query parse(Map<String, Object> args) {
        String view = string(args, "view", "screen");
        String kind = string(args, "kind", null);
        String allowed = switch (view) {
            case "screen" -> "view";
            case "hierarchy" -> "view hudRef expectedRevision nodeRef offset limit";
            case "node" -> "view hudRef expectedRevision nodeRef";
            case "cell" -> "view hudRef expectedRevision cellRef";
            case "resources" -> {
                if (kind == null || !KINDS.contains(kind)) {
                    throw new IllegalArgumentException("Invalid HUD arguments.");
                }
                yield "view hudRef expectedRevision kind offset limit" + (kind.equals("style") ? " nodeRef" : "");
            }
            default -> throw new IllegalArgumentException("Invalid HUD arguments.");
        };
        var fields = Arrays.asList(allowed.split(" "));
        if (!fields.containsAll(args.keySet())) {
            throw new IllegalArgumentException("Invalid HUD arguments.");
        }
        for (String key : fields) {
            if (key.endsWith("Ref") && !(view.equals("hierarchy") && key.equals("nodeRef") && !args.containsKey(key))) {
                if (!string(args, key, "").matches("[a-zA-Z0-9-]{1,64}")) {
                    throw new IllegalArgumentException("Invalid HUD arguments.");
                }
            }
        }
        return new HudReads.Query(view, (String) args.get("hudRef"),
                view.equals("screen") ? 0 : integer(args.get("expectedRevision"), 0, Long.MAX_VALUE),
                (String) args.get("nodeRef"), (String) args.get("cellRef"), kind,
                (int) integer(args.getOrDefault("offset", 0), 0, Integer.MAX_VALUE),
                (int) integer(args.getOrDefault("limit", 50), 1, 100));
    }

    private static String string(Map<String, Object> args, String key, String fallback) {
        if (!args.containsKey(key)) {
            return fallback;
        }
        if (args.get(key) instanceof String value) {
            return value;
        }
        throw new IllegalArgumentException("Invalid HUD arguments.");
    }

    private static long integer(Object value, int min, long max) {
        if ((value instanceof Integer || value instanceof Long) && value instanceof Number number
                && number.longValue() >= min && number.longValue() <= max) {
            return number.longValue();
        }
        throw new IllegalArgumentException("Invalid HUD arguments.");
    }

    static Map<String, Object> captureInput(Map<String, ?> dimensions) {
        var refs = Map.of("type", "array", "items", REF, "maxItems", 100, "uniqueItems", true,
                "description", "References from inspect_hud, in response order. At most 100 nodes and cells combined.");
        return object("hudRef expectedRevision", "hudRef", REF,
                "expectedRevision", Map.of("type", "integer", "minimum", 0, "maximum", Long.MAX_VALUE),
                "nodeRefs cellRefs", refs, "maxWidth", dimensions.get("maxWidth"), "maxHeight", dimensions.get("maxHeight"));
    }

    record CaptureRequest(HudReads.Capture query, int width, int height) {}

    static CaptureRequest parseCapture(Map<String, Object> args) {
        if (!Set.of("hudRef", "expectedRevision", "nodeRefs", "cellRefs", "maxWidth", "maxHeight")
                .containsAll(args.keySet())) {
            throw new IllegalArgumentException("Invalid HUD arguments.");
        }
        var query = new HudReads.Capture(reference(args.get("hudRef")),
                integer(args.get("expectedRevision"), 0, Long.MAX_VALUE),
                references(args.getOrDefault("nodeRefs", List.of())), references(args.getOrDefault("cellRefs", List.of())));
        return new CaptureRequest(query, (int) integer(args.getOrDefault("maxWidth", 1280), 1, 2048),
                (int) integer(args.getOrDefault("maxHeight", 720), 1, 2048));
    }

    private static String reference(Object raw) {
        if (raw instanceof String ref && ref.matches("[a-zA-Z0-9-]{1,64}")) {
            return ref;
        }
        throw new IllegalArgumentException("Invalid HUD reference.");
    }

    private static List<String> references(Object raw) {
        if (raw instanceof List<?> list && list.size() <= 100) {
            return list.stream().map(HudSchema::reference).toList();
        }
        throw new IllegalArgumentException("Invalid HUD references.");
    }

    private static Map<String, Object> region(String ref) {
        var box = Map.of("oneOf", List.of(object("*", "x y width height", NUM), Map.of("type", "null")));
        var state = Map.of("type", "string", "enum", List.of("visible", "partial", "outside", "clipped",
                        "zeroArea", "hidden", "detached", "layoutPending", "invalidGeometry"),
                "description", "full is the allocation in HUD units. visible intersects it with the surface and native "
                        + "clips. png is that intersection in continuous top-left PNG coordinates. Empty intersections "
                        + "have no visible or png box. Hidden, detached, pending or invalid layouts have no boxes. "
                        + "Missing or null boxes are unavailable. Geometry ignores occlusion by siblings and alpha.");
        return object(ref + " state", ref, REF, "state", state, "full visible png", box);
    }

    static Map<String, Object> captureOutput(Map<String, Object> viewport, Map<String, Object> matrix) {
        return object("*", "hudRef", REF, "revision frameId sourceWidth sourceHeight pngWidth pngHeight readMicros", INT,
                "mode", Map.of("type", "string", "enum", List.of("author")), "layoutDebug", BOOL,
                "logicalWidth logicalHeight hdpiX hdpiY", NUM, "viewport", viewport, "hudToPng", matrix,
                "nodes", array(region("nodeRef")), "cells", array(region("cellRef")));
    }

    static Map<String, Object> output() {
        var constraints = object("*", "minWidth minHeight prefWidth prefHeight maxWidth maxHeight", NATURAL,
                "padTop padRight padBottom padLeft", NUM, "fillX fillY expandX expandY uniformX uniformY", BOOL,
                "horizontalAlign verticalAlign", TEXT);
        var style = object("name builtin status resourceRef", "name status fontSource", TEXT, "builtin", BOOL,
                "resourceRef fontRef", REF);
        var image = object("*", "state source name status", TEXT, "resourceRef", REF);
        var free = object("*", "horizontalAnchor verticalAnchor", TEXT, "pivotX pivotY offsetX offsetY", NUM);
        var choices = object("*", "items", array(TEXT), "selectedIndex", INT,
                "required", Map.of("type", List.of("boolean", "null")),
                "maxListCount", Map.of("type", List.of("integer", "null")));
        var node = object("record nodeRef kind name depth rank placement control", "record", Map.of("const", "node"),
                "nodeRef parentRef cellRef", REF, "kind name placement control text", TEXT,
                "visible fillParent typingEnabled disabled clip checked", BOOL,
                "depth rank rows columns", INT, "width height", NUM, "free", free, "constraints", constraints,
                "result", object("*", "resultId", TEXT, "closeAfterActivation", BOOL),
                "style", style, "field", object("*", "messageText", TEXT, "maxLength", INT, "passwordMode", BOOL),
                "choices", choices, "range", object("*", "min max stepSize value", NUM, "orientation", TEXT),
                "scroll", object("*", "scrollingDisabledX scrollingDisabledY fadeScrollBars flickScroll "
                        + "smoothScrolling overscrollX overscrollY", BOOL),
                "window", object("*", "title", TEXT, "movable resizable modal keepWithinStage", BOOL),
                "tooltip", object("*", "text", TEXT, "style", style), "images", array(image),
                "actions", array(object("*", "action", TEXT, "targetRef", REF)));
        var cell = object("record cellRef parentRef name depth rank row column colspan empty",
                "record", Map.of("const", "cell"), "cellRef parentRef contentRef", REF, "name", TEXT,
                "depth rank row column colspan", INT, "empty", BOOL, "constraints", constraints);
        var entry = object("record nodeRef kind name depth rank placement", "record", Map.of("const", "node"),
                "nodeRef parentRef cellRef", REF, "kind name placement", TEXT, "depth rank", INT, "visible", BOOL);
        var option = object("name resourceRef status", "resourceRef", REF, "name status role", TEXT,
                "selected builtin", BOOL);
        var output = new LinkedHashMap<>(object("view hudRef revision rootRef name dirty mode status resources",
                "hudRef rootRef skinRef", REF, "revision offset limit nextOffset total", INT,
                "dirty open structurallyValid", BOOL, "view name mode status resources size skin atlas textureProfile kind", TEXT,
                "node", node, "cell", cell, "rows", array(Map.of("oneOf", List.of(entry, cell, option)))));
        output.put("oneOf", List.of(response("screen", "open", "structurallyValid", "size"),
                response("hierarchy", "offset", "limit", "total", "rows"), response("node", "node"),
                response("cell", "cell"), response("resources", "kind", "offset", "limit", "total", "rows")));
        return output;
    }

    private static Map<String, Object> response(String view, String... required) {
        return Map.of("properties", Map.of("view", Map.of("const", view)), "required", List.of(required));
    }
}
