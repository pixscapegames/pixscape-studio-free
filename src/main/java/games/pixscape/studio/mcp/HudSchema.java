package games.pixscape.studio.mcp;

import games.pixscape.runtime.hud.document.HudHorizontalAlign;
import games.pixscape.runtime.hud.document.HudHorizontalAnchor;
import games.pixscape.runtime.hud.document.HudSliderOrientation;
import games.pixscape.runtime.hud.document.HudNodeKind;
import games.pixscape.runtime.hud.document.HudVerticalAlign;
import games.pixscape.runtime.hud.document.HudVerticalAnchor;
import games.pixscape.studio.automation.HudReads;
import games.pixscape.studio.service.hud.HudInspection;
import games.pixscape.studio.service.hud.HudPropertyEdit;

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

    private static final Map<String, Object> REVISION = Map.of("type", "integer", "minimum", 0, "maximum", Long.MAX_VALUE);

    private static Map<String, Object> partial(Object... groups) {
        var schema = new LinkedHashMap<>(object("", groups));
        schema.put("minProperties", 1);
        return schema;
    }

    private static Map<String, Object> choices(Enum<?>[] values) {
        return Map.of("type", "string", "enum", Arrays.stream(values).map(Enum::name).toList());
    }

    private static final List<HudNodeKind> CREATABLE = List.of(HudNodeKind.GROUP, HudNodeKind.STACK,
            HudNodeKind.CONTAINER, HudNodeKind.TABLE, HudNodeKind.LABEL, HudNodeKind.TEXTRA_LABEL,
            HudNodeKind.PROGRESS_BAR, HudNodeKind.IMAGE, HudNodeKind.TEXT_BUTTON, HudNodeKind.IMAGE_BUTTON,
            HudNodeKind.IMAGE_TEXT_BUTTON, HudNodeKind.TEXT_FIELD, HudNodeKind.CHECK_BOX, HudNodeKind.SLIDER,
            HudNodeKind.SELECT_BOX, HudNodeKind.LIST, HudNodeKind.SCROLL_PANE, HudNodeKind.WINDOW,
            HudNodeKind.DIALOG);

    private static Map<String, Object> itemEdit() {
        var index = Map.of("type", "integer", "minimum", 0, "maximum", 99);
        return Map.of("oneOf", List.of(
                object("*", "operation", Map.of("enum", List.of("add", "rename")), "index", index, "text", TEXT),
                object("*", "operation", Map.of("const", "move"), "index toIndex", index),
                object("*", "operation", Map.of("const", "remove"), "index", index)));
    }

    private static Map<String, Object> widgetPatch(Object free, Object range, Object items) {
        var count = Map.of("type", "integer", "minimum", 0, "maximum", Integer.MAX_VALUE);
        return partial("visible fillParent typingEnabled disabled checked required", BOOL, "width height", NUM,
                "text messageText title", TEXT, "free", free, "range", range, "maxLength maxListCount", count,
                "movable resizable modal keepWithinStage scrollingDisabledX scrollingDisabledY", BOOL,
                "fadeScrollBars flickScroll smoothScrolling overscrollX overscrollY", BOOL,
                "tooltip", partial("enabled", BOOL, "text", TEXT),
                "selectedIndex", Map.of("type", "integer", "minimum", -1, "maximum", 99), "items", items);
    }

    private static final List<String> TABLE_OPERATIONS = List.of("insert_row_before", "insert_row_after",
            "insert_column_before", "insert_column_after", "delete_row", "delete_column", "merge", "split",
            "move_content", "swap_contents");
    private static final Map<String, Object> OPERATION = Map.of("type", "string", "enum", TABLE_OPERATIONS);
    private static final Map<String, Object> COLUMN = Map.of("type", "integer", "minimum", 0, "maximum", 63);

    static Map<String, Object> writeInput(boolean undo) {
        if (undo) {
            return object("*", "hudRef undoToken", REF, "expectedRevision", REVISION);
        }
        var free = partial("horizontalAnchor", choices(HudHorizontalAnchor.values()),
                "verticalAnchor", choices(HudVerticalAnchor.values()), "pivotX pivotY", Map.of(
                        "type", "number", "minimum", 0, "maximum", 1), "offsetX offsetY", NUM);
        var range = partial("min max value", NUM, "stepSize", Map.of("type", "number", "exclusiveMinimum", 0),
                "orientation", choices(HudSliderOrientation.values()));
        var constraints = partial("minWidth minHeight prefWidth prefHeight maxWidth maxHeight", NATURAL,
                "padLeft padRight padTop padBottom", NUM, "fillX fillY uniformX uniformY expandX expandY", BOOL,
                "horizontalAlign", choices(HudHorizontalAlign.values()), "verticalAlign", choices(HudVerticalAlign.values()));
        var override = Map.of("anyOf", List.of(REF, Map.of("type", "null")));
        var states = String.join(" ", Arrays.stream(HudInspection.ImageButtonImageSlot.values())
                .map(Enum::name).toList());
        var basic = widgetPatch(free, range, itemEdit());
        var patch = new LinkedHashMap<>(basic);
        var properties = new LinkedHashMap<String, Object>();
        ((Map<?, ?>) basic.get("properties")).forEach((key, value) -> properties.put((String) key, value));
        properties.put("styleRef", REF);
        properties.put("tooltip", partial("enabled", BOOL, "text", TEXT, "styleRef", REF, "fontRef", override));
        properties.put("fontRef", override);
        properties.put("images", partial(states, override));
        patch.put("properties", properties);
        var cellPatch = object("*", "constraints", constraints);
        var schema = new LinkedHashMap<>(object("hudRef expectedRevision action patch",
                "hudRef nodeRef cellRef previewRef", REF, "expectedRevision", REVISION,
                "action", Map.of("type", "string", "const", "update"), "patch", Map.of("oneOf", List.of(patch, cellPatch)),
                "previewOnly", Map.of("type", "boolean", "default", true)));
        schema.put("allOf", List.of(confirmation(), Map.of("oneOf", List.of(
                Map.of("required", List.of("nodeRef"), "not", Map.of("required", List.of("cellRef")),
                        "properties", Map.of("patch", patch)),
                Map.of("required", List.of("cellRef"), "not", Map.of("required", List.of("nodeRef")),
                        "properties", Map.of("patch", cellPatch))))));
        var grid = Map.of("type", "integer", "minimum", 1, "maximum", 64);
        var kinds = choices(CREATABLE.toArray(HudNodeKind[]::new));
        var nodePatch = widgetPatch(free, range, array(TEXT));
        var creation = new LinkedHashMap<>(object("hudRef expectedRevision action kind",
                "hudRef parentRef cellRef resourceRef previewRef", REF, "expectedRevision", REVISION,
                "action", Map.of("const", "create"), "kind", kinds, "rows columns", grid, "patch", nodePatch,
                "previewOnly", Map.of("type", "boolean", "default", true)));
        creation.put("allOf", List.of(
                Map.of("oneOf", List.of(Map.of("required", List.of("parentRef")), Map.of("required", List.of("cellRef")))),
                onlyFor("TABLE", "rows", "columns"), onlyFor("IMAGE", "resourceRef"), confirmation()));
        var input = new LinkedHashMap<>(object("hudRef expectedRevision action",
                "hudRef nodeRef parentRef cellRef resourceRef previewRef dialogRef targetRef replacementRef", REF,
                "expectedRevision", REVISION, "resultId", TEXT, "closeAfterActivation", BOOL,
                "windowAction", choices(games.pixscape.runtime.hud.document.HudWindowActionKind.values()),
                "offset", Map.of("enum", List.of(-1, 1)),
                "action", Map.of("type", "string", "enum", List.of("update", "create", "remove", "table", "skin",
                        "dialog_result", "window_action")),
                "skinRef", override,
                "operation", Map.of("anyOf", List.of(OPERATION,
                        Map.of("enum", List.of("add", "update", "move", "remove")))),
                "otherCellRef", REF, "logicalColumn", COLUMN,
                "patch", Map.of("anyOf", List.of(patch, cellPatch, nodePatch)),
                "kind", kinds, "rows columns", grid, "previewOnly", BOOL));
        var removal = new LinkedHashMap<>(object("hudRef expectedRevision action nodeRef",
                "hudRef nodeRef previewRef", REF, "expectedRevision", REVISION,
                "action", Map.of("const", "remove"), "previewOnly", Map.of("type", "boolean", "default", true)));
        removal.put("allOf", List.of(confirmation()));
        var table = new LinkedHashMap<>(object("hudRef expectedRevision action operation cellRef",
                "hudRef cellRef otherCellRef previewRef", REF, "expectedRevision", REVISION,
                "action", Map.of("const", "table"), "operation", OPERATION, "logicalColumn", COLUMN,
                "previewOnly", Map.of("type", "boolean", "default", true)));
        table.put("allOf", List.of(confirmation(), argument("logicalColumn", List.of("delete_column")),
                argument("otherCellRef", SECOND_CELL)));
        var skin = new LinkedHashMap<>(object("hudRef expectedRevision action skinRef",
                "hudRef previewRef", REF, "expectedRevision", REVISION, "action", Map.of("const", "skin"),
                "skinRef", override, "previewOnly", Map.of("type", "boolean", "default", true)));
        skin.put("allOf", List.of(confirmation()));
        var variants = new java.util.ArrayList<Map<String, Object>>(List.of(schema, creation, removal, table, skin));
        var buttons = choices(new HudNodeKind[]{HudNodeKind.TEXT_BUTTON, HudNodeKind.IMAGE_BUTTON,
                HudNodeKind.IMAGE_TEXT_BUTTON});
        var action = choices(games.pixscape.runtime.hud.document.HudWindowActionKind.values());
        variants.add(interaction("dialog_result", "add", "dialogRef kind", "kind", buttons,
                "resultId", TEXT, "closeAfterActivation", BOOL, "patch", partial("text", TEXT)));
        variants.add(interaction("dialog_result", "update", "dialogRef nodeRef",
                "resultId", TEXT, "closeAfterActivation", BOOL, "patch", partial("text", TEXT, "styleRef", REF,
                        "fontRef", override, "images", partial(states, override))));
        variants.add(interaction("dialog_result", "move", "dialogRef nodeRef offset",
                "offset", Map.of("type", "integer", "enum", List.of(-1, 1))));
        variants.add(interaction("dialog_result", "remove", "dialogRef nodeRef"));
        variants.add(interaction("window_action", "add", "nodeRef targetRef windowAction", "windowAction", action));
        variants.add(interaction("window_action", "update", "nodeRef targetRef", "windowAction", action,
                "replacementRef", REF));
        variants.add(interaction("window_action", "remove", "nodeRef targetRef"));
        input.put("oneOf", variants);
        return input;
    }

    private static Map<String, Object> interaction(String action, String operation, String required, Object... extra) {
        var fields = new java.util.ArrayList<Object>(List.of("hudRef previewRef", REF, "expectedRevision", REVISION,
                "action", Map.of("const", action), "operation", Map.of("const", operation), "previewOnly", BOOL));
        fields.add(action.equals("window_action") ? "nodeRef targetRef"
                : operation.equals("add") ? "dialogRef" : "dialogRef nodeRef");
        fields.add(REF);
        fields.addAll(Arrays.asList(extra));
        var variant = new LinkedHashMap<>(object("hudRef expectedRevision action operation " + required, fields.toArray()));
        variant.put("allOf", List.of(confirmation()));
        if (operation.equals("update")) {
            var names = action.equals("window_action") ? List.of("windowAction", "replacementRef")
                    : List.of("patch", "resultId", "closeAfterActivation");
            variant.put("anyOf", names.stream().map(name -> Map.of("required", List.of(name))).toList());
        }
        return variant;
    }

    private static final List<String> SECOND_CELL = List.of("merge", "move_content", "swap_contents");

    private static Map<String, Object> argument(String key, List<String> operations) {
        var required = Map.of("required", List.of(key));
        return Map.of("if", Map.of("properties", Map.of("operation", Map.of("enum", operations))),
                "then", required, "else", Map.of("not", required));
    }

    private static Map<String, Object> onlyFor(String kind, String... names) {
        return Map.of("if", Map.of("properties", Map.of("kind", Map.of("const", kind))),
                "then", Map.of("required", List.of(names)),
                "else", Map.of("not", Map.of("anyOf", Arrays.stream(names)
                        .map(name -> Map.of("required", List.of(name))).toList())));
    }

    private static Map<String, Object> confirmation() {
        return Map.of("if", Map.of("required", List.of("previewOnly"),
                        "properties", Map.of("previewOnly", Map.of("const", false))),
                "then", Map.of("required", List.of("previewRef")),
                "else", Map.of("not", Map.of("required", List.of("previewRef"))));
    }

    static Map<String, Object> writeOutput(boolean undo) {
        if (undo) {
            return object("*", "hudRef", REF, "revision", REVISION, "dirty", BOOL, "operation",
                    Map.of("type", "string", "const", "undone"));
        }
        var scalar = Map.of("type", List.of("boolean", "number", "string", "object", "null"));
        var delta = new LinkedHashMap<>(object("*", "field", TEXT, "before after", scalar, "changed derived", BOOL));
        var options = object("*", "items", array(TEXT));
        delta.put("if", Map.of("properties", Map.of("field", Map.of("const", "items"))));
        delta.put("then", Map.of("properties", Map.of("before", options, "after", options)));
        var state = object("row cellIndex column colspan constraints empty", "row cellIndex column colspan", INT,
                "constraints", cellConstraints(), "empty", BOOL, "cellRef contentRef", REF);
        var effect = object("", "before after", state);
        var shift = object("*", "axis", TEXT, "first last delta", INT);
        var impact = object("operation rowsBefore columnsBefore rowsAfter columnsAfter",
                "operation", OPERATION, "rowsBefore columnsBefore rowsAfter columnsAfter", INT, "shift", shift,
                "cells", array(effect), "fallbackCellRef fallbackEndRef", REF);
        return object("hudRef revision dirty operation changed layoutMayChange values",
                "table", impact,
                "hudRef nodeRef parentRef cellRef previewRef undoToken", REF, "kind placement", TEXT,
                "rank removedCount internalCells emptyInternalCells lostActionCount", INT, "fallbackToParent", BOOL,
                "removedNodes", array(object("*", "nodeRef", REF, "kind", TEXT)),
                "lostActions", array(object("*", "ownerRef targetRef", REF, "action", TEXT, "index", INT)),
                "revision", REVISION, "dirty changed layoutMayChange", BOOL,
                "operation", Map.of("type", "string", "enum", List.of("preview", "applied")), "values", array(delta));
    }

    static HudReads.Undo parseUndo(Map<String, Object> args) {
        if (!args.keySet().equals(Set.of("hudRef", "expectedRevision", "undoToken"))) {
            throw invalid();
        }
        return new HudReads.Undo(reference(args.get("hudRef")), integer(args.get("expectedRevision"), 0, Long.MAX_VALUE),
                reference(args.get("undoToken")));
    }

    private static HudReads.Update parseInteraction(Map<String, Object> args, boolean dialog) {
        String op = text(args.get("operation"));
        boolean add = op.equals("add");
        boolean update = op.equals("update");
        boolean move = op.equals("move");
        if ((!add && !update && !op.equals("remove") && !(dialog && move))
                || !(args.getOrDefault("previewOnly", true) instanceof Boolean preview)
                || preview == args.containsKey("previewRef")) {
            throw invalid();
        }
        var allowed = new java.util.HashSet<>(Set.of("action", "hudRef", "expectedRevision", "operation",
                "previewRef", "previewOnly"));
        var fields = new java.util.ArrayList<HudPropertyEdit.Assignment<?>>();
        var resources = new java.util.ArrayList<HudReads.Resource>();
        if (dialog) {
            allowed.add("dialogRef");
            allowed.add(add ? "kind" : "nodeRef");
            if (move) {
                allowed.add("offset");
            }
            if (add || update) {
                allowed.addAll(List.of("patch", "resultId", "closeAfterActivation"));
                if (args.containsKey("patch")) {
                    if (!(args.get("patch") instanceof Map<?, ?> patch)
                            || !(add ? Set.of("text") : Set.of("text", "styleRef", "fontRef", "images"))
                            .containsAll(patch.keySet())) {
                        throw invalid();
                    }
                    parseFields("", patch, fields, resources);
                } else if (update && !args.containsKey("resultId") && !args.containsKey("closeAfterActivation")) {
                    throw invalid();
                }
            }
        } else {
            allowed.addAll(List.of("targetRef", "nodeRef"));
            if (add || update) {
                allowed.add("windowAction");
                if (update) {
                    allowed.add("replacementRef");
                }
                if (!args.containsKey("windowAction") && !args.containsKey("replacementRef")) {
                    throw invalid();
                }
            }
        }
        if (!allowed.containsAll(args.keySet())) {
            throw invalid();
        }
        HudNodeKind kind = dialog && add ? HudNodeKind.valueOf(text(args.get("kind"))) : null;
        if (kind != null && !games.pixscape.studio.service.hud.HudLayoutAuthoring.actionSource(kind, false)) {
            throw invalid();
        }
        int offset = move ? (int) integer(args.get("offset"), -1, 1) : 0;
        String id = args.containsKey("resultId") ? text(args.get("resultId")) : null;
        if (move && offset == 0 || id != null && id.isBlank()) {
            throw invalid();
        }
        var interaction = new HudReads.Interaction(op, dialog ? reference(args.get("dialogRef")) : null,
                kind, id, args.containsKey("closeAfterActivation") ? bool(args.get("closeAfterActivation")) : null,
                offset, dialog ? null : reference(args.get("targetRef")),
                args.containsKey("replacementRef") ? reference(args.get("replacementRef")) : null,
                args.containsKey("windowAction") ? games.pixscape.runtime.hud.document.HudWindowActionKind.valueOf(
                        text(args.get("windowAction"))) : null);
        return new HudReads.Update(reference(args.get("hudRef")), integer(args.get("expectedRevision"), 0, Long.MAX_VALUE),
                dialog && add ? null : reference(args.get("nodeRef")), null, fields,
                preview ? null : reference(args.get("previewRef")), null, false, null, resources, null, interaction);
    }

    static HudReads.Update parseUpdate(Map<String, Object> args) {
        if ("dialog_result".equals(args.get("action")) || "window_action".equals(args.get("action"))) {
            return parseInteraction(args, "dialog_result".equals(args.get("action")));
        }
        if ("skin".equals(args.get("action"))) {
            if (!Set.of("hudRef", "expectedRevision", "action", "skinRef", "previewOnly", "previewRef")
                    .containsAll(args.keySet()) || !args.containsKey("skinRef")
                    || !(args.getOrDefault("previewOnly", true) instanceof Boolean preview)
                    || preview == args.containsKey("previewRef")) {
                throw invalid();
            }
            String ref = args.get("skinRef") == null ? null : reference(args.get("skinRef"));
            return new HudReads.Update(reference(args.get("hudRef")), integer(args.get("expectedRevision"), 0, Long.MAX_VALUE),
                    null, null, List.of(), preview ? null : reference(args.get("previewRef")),
                    null, false, null, List.of(), new HudReads.Resource("skinRef", ref));
        }
        if ("table".equals(args.get("action"))) {
            String operation = text(args.get("operation"));
            boolean pair = SECOND_CELL.contains(operation);
            boolean column = "delete_column".equals(operation);
            if (!TABLE_OPERATIONS.contains(operation) || !Set.of("hudRef", "expectedRevision", "action", "operation",
                    "cellRef", "otherCellRef", "logicalColumn", "previewOnly", "previewRef").containsAll(args.keySet())
                    || pair != args.containsKey("otherCellRef") || column != args.containsKey("logicalColumn")
                    || !(args.getOrDefault("previewOnly", true) instanceof Boolean preview)
                    || preview == args.containsKey("previewRef")) {
                throw invalid();
            }
            var table = new HudReads.TableRequest(operation, pair ? reference(args.get("otherCellRef")) : null,
                    column ? (int) integer(args.get("logicalColumn"), 0, 63) : -1);
            return new HudReads.Update(reference(args.get("hudRef")), integer(args.get("expectedRevision"), 0, Long.MAX_VALUE),
                    null, reference(args.get("cellRef")), List.of(), preview ? null : reference(args.get("previewRef")),
                    null, false, table, List.of(), null);
        }
        if ("remove".equals(args.get("action"))) {
            if (!Set.of("hudRef", "expectedRevision", "action", "nodeRef", "previewOnly", "previewRef")
                    .containsAll(args.keySet()) || !(args.getOrDefault("previewOnly", true) instanceof Boolean preview)
                    || preview == args.containsKey("previewRef")) {
                throw invalid();
            }
            return new HudReads.Update(reference(args.get("hudRef")),
                    integer(args.get("expectedRevision"), 0, Long.MAX_VALUE), reference(args.get("nodeRef")),
                    null, List.of(), preview ? null : reference(args.get("previewRef")), null, true, null, List.of(), null);
        }
        if ("create".equals(args.get("action"))) {
            return parseCreate(args);
        }
        if (!Set.of("hudRef", "expectedRevision", "action", "nodeRef", "cellRef", "patch", "previewOnly", "previewRef")
                .containsAll(args.keySet()) || !"update".equals(args.get("action"))
                || args.containsKey("nodeRef") == args.containsKey("cellRef")
                || !(args.getOrDefault("previewOnly", true) instanceof Boolean preview)
                || preview == args.containsKey("previewRef")) {
            throw invalid();
        }
        var fields = new java.util.ArrayList<HudPropertyEdit.Assignment<?>>();
        var resources = new java.util.ArrayList<HudReads.Resource>();
        parseFields("", args.get("patch"), fields, resources);
        boolean cell = args.containsKey("cellRef");
        if (cell && !resources.isEmpty() || fields.stream().anyMatch(a -> cell != a.field().name().startsWith("constraints."))) {
            throw invalid();
        }
        return new HudReads.Update(reference(args.get("hudRef")), integer(args.get("expectedRevision"), 0, Long.MAX_VALUE),
                args.containsKey("nodeRef") ? reference(args.get("nodeRef")) : null,
                args.containsKey("cellRef") ? reference(args.get("cellRef")) : null,
                fields, preview ? null : reference(args.get("previewRef")), null, false, null, resources, null);
    }

    private static HudReads.Update parseCreate(Map<String, Object> args) {
        HudNodeKind kind = HudNodeKind.valueOf(text(args.get("kind")));
        boolean table = kind == HudNodeKind.TABLE;
        if (!CREATABLE.contains(kind) || !Set.of("hudRef", "expectedRevision", "action", "kind", "parentRef",
                "cellRef", "rows", "columns", "resourceRef", "patch", "previewOnly", "previewRef")
                .containsAll(args.keySet()) || args.containsKey("parentRef") == args.containsKey("cellRef")
                || table != args.containsKey("rows") || table != args.containsKey("columns")
                || (kind == HudNodeKind.IMAGE) != args.containsKey("resourceRef")
                || !(args.getOrDefault("previewOnly", true) instanceof Boolean preview)
                || preview == args.containsKey("previewRef")) {
            throw invalid();
        }
        var fields = new java.util.ArrayList<HudPropertyEdit.Assignment<?>>();
        if (args.containsKey("patch")) {
            parseFields("", args.get("patch"), fields, null);
            if (fields.stream().anyMatch(a -> a.field().name().startsWith("constraints."))) {
                throw invalid();
            }
        }
        var creation = new HudReads.Creation(kind,
                args.containsKey("parentRef") ? reference(args.get("parentRef")) : null,
                table ? (int) integer(args.get("rows"), 1, 64) : 0,
                table ? (int) integer(args.get("columns"), 1, 64) : 0,
                args.containsKey("resourceRef") ? reference(args.get("resourceRef")) : null);
        return new HudReads.Update(reference(args.get("hudRef")), integer(args.get("expectedRevision"), 0, Long.MAX_VALUE),
                null, args.containsKey("cellRef") ? reference(args.get("cellRef")) : null,
                fields, preview ? null : reference(args.get("previewRef")), creation, false, null, List.of(), null);
    }

    private static HudPropertyEdit.Items items(Object value, boolean create) {
        if (create) {
            if (!(value instanceof List<?> list) || list.size() > 100) {
                throw invalid();
            }
            return new HudPropertyEdit.Items.Values(list.stream().map(HudSchema::text).toList());
        }
        if (!(value instanceof Map<?, ?> args)) {
            throw invalid();
        }
        String operation = text(args.get("operation"));
        int index = (int) integer(args.get("index"), 0, 99);
        Set<String> keys = switch (operation) {
            case "add", "rename" -> Set.of("operation", "index", "text");
            case "move" -> Set.of("operation", "index", "toIndex");
            case "remove" -> Set.of("operation", "index");
            default -> throw invalid();
        };
        if (!args.keySet().equals(keys)) {
            throw invalid();
        }
        return switch (operation) {
            case "add" -> new HudPropertyEdit.Items.Add(index, text(args.get("text")));
            case "rename" -> new HudPropertyEdit.Items.Rename(index, text(args.get("text")));
            case "move" -> new HudPropertyEdit.Items.Move(index, (int) integer(args.get("toIndex"), 0, 99));
            default -> new HudPropertyEdit.Items.Remove(index);
        };
    }

    private static void parseFields(String group, Object patch, List<HudPropertyEdit.Assignment<?>> fields,
                                    List<HudReads.Resource> resources) {
        boolean create = resources == null;
        if (!(patch instanceof Map<?, ?> map) || map.isEmpty()) {
            throw invalid();
        }
        for (var entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key) || key.contains(".")) {
                throw invalid();
            }
            Object value = entry.getValue();
            if (!create && group.equals("images.")) {
                var slot = HudInspection.ImageButtonImageSlot.valueOf(key);
                resources.add(new HudReads.Resource(group + slot.name(), value == null ? null : reference(value)));
                continue;
            }
            if (!create && (group.isEmpty() || group.equals("tooltip."))
                    && (key.equals("styleRef") || key.equals("fontRef"))) {
                resources.add(new HudReads.Resource(group + key,
                        key.equals("fontRef") && value == null ? null : reference(value)));
                continue;
            }
            if (group.isEmpty() && (Set.of("range", "free", "constraints", "tooltip").contains(key)
                    || !create && key.equals("images"))) {
                parseFields(key + ".", value, fields, resources);
                continue;
            }
            fields.add(switch (group + key) {
                case "visible" -> HudPropertyEdit.VISIBLE.set(bool(value));
                case "fillParent" -> HudPropertyEdit.FILL_PARENT.set(bool(value));
                case "width" -> HudPropertyEdit.WIDTH.set(number(value));
                case "height" -> HudPropertyEdit.HEIGHT.set(number(value));
                case "free.horizontalAnchor" -> HudPropertyEdit.HORIZONTAL_ANCHOR.set(HudHorizontalAnchor.valueOf(text(value)));
                case "free.verticalAnchor" -> HudPropertyEdit.VERTICAL_ANCHOR.set(HudVerticalAnchor.valueOf(text(value)));
                case "free.pivotX" -> HudPropertyEdit.PIVOT_X.set(number(value));
                case "free.pivotY" -> HudPropertyEdit.PIVOT_Y.set(number(value));
                case "free.offsetX" -> HudPropertyEdit.OFFSET_X.set(number(value));
                case "free.offsetY" -> HudPropertyEdit.OFFSET_Y.set(number(value));
                case "text" -> HudPropertyEdit.TEXT.set(text(value));
                case "title" -> HudPropertyEdit.TITLE.set(text(value));
                case "tooltip.enabled" -> HudPropertyEdit.TOOLTIP_ENABLED.set(bool(value));
                case "tooltip.text" -> HudPropertyEdit.TOOLTIP_TEXT.set(text(value));
                case "movable" -> HudPropertyEdit.MOVABLE.set(bool(value));
                case "resizable" -> HudPropertyEdit.RESIZABLE.set(bool(value));
                case "modal" -> HudPropertyEdit.MODAL.set(bool(value));
                case "keepWithinStage" -> HudPropertyEdit.KEEP_WITHIN_STAGE.set(bool(value));
                case "scrollingDisabledX" -> HudPropertyEdit.SCROLLING_DISABLED_X.set(bool(value));
                case "scrollingDisabledY" -> HudPropertyEdit.SCROLLING_DISABLED_Y.set(bool(value));
                case "fadeScrollBars" -> HudPropertyEdit.FADE_SCROLL_BARS.set(bool(value));
                case "flickScroll" -> HudPropertyEdit.FLICK_SCROLL.set(bool(value));
                case "smoothScrolling" -> HudPropertyEdit.SMOOTH_SCROLLING.set(bool(value));
                case "overscrollX" -> HudPropertyEdit.OVERSCROLL_X.set(bool(value));
                case "overscrollY" -> HudPropertyEdit.OVERSCROLL_Y.set(bool(value));
                case "messageText" -> HudPropertyEdit.MESSAGE_TEXT.set(text(value));
                case "maxLength" -> HudPropertyEdit.MAX_LENGTH.set((int) integer(value, 0, Integer.MAX_VALUE));
                case "checked" -> HudPropertyEdit.CHECKED.set(bool(value));
                case "items" -> HudPropertyEdit.ITEMS.set(items(value, create));
                case "selectedIndex" -> HudPropertyEdit.SELECTED_INDEX.set((int) integer(value, -1, 99));
                case "required" -> HudPropertyEdit.REQUIRED.set(bool(value));
                case "maxListCount" -> HudPropertyEdit.MAX_LIST_COUNT.set((int) integer(value, 0, Integer.MAX_VALUE));
                case "typingEnabled" -> HudPropertyEdit.TYPING_ENABLED.set(bool(value));
                case "disabled" -> HudPropertyEdit.DISABLED.set(bool(value));
                case "range.min" -> HudPropertyEdit.MIN.set(number(value));
                case "range.max" -> HudPropertyEdit.MAX.set(number(value));
                case "range.stepSize" -> HudPropertyEdit.STEP_SIZE.set(number(value));
                case "range.value" -> HudPropertyEdit.VALUE.set(number(value));
                case "range.orientation" -> HudPropertyEdit.ORIENTATION.set(HudSliderOrientation.valueOf(text(value)));
                case "constraints.minWidth" -> HudPropertyEdit.MIN_WIDTH.set(value == null ? null : number(value));
                case "constraints.minHeight" -> HudPropertyEdit.MIN_HEIGHT.set(value == null ? null : number(value));
                case "constraints.prefWidth" -> HudPropertyEdit.PREF_WIDTH.set(value == null ? null : number(value));
                case "constraints.prefHeight" -> HudPropertyEdit.PREF_HEIGHT.set(value == null ? null : number(value));
                case "constraints.maxWidth" -> HudPropertyEdit.MAX_WIDTH.set(value == null ? null : number(value));
                case "constraints.maxHeight" -> HudPropertyEdit.MAX_HEIGHT.set(value == null ? null : number(value));
                case "constraints.padLeft" -> HudPropertyEdit.PAD_LEFT.set(number(value));
                case "constraints.padRight" -> HudPropertyEdit.PAD_RIGHT.set(number(value));
                case "constraints.padTop" -> HudPropertyEdit.PAD_TOP.set(number(value));
                case "constraints.padBottom" -> HudPropertyEdit.PAD_BOTTOM.set(number(value));
                case "constraints.fillX" -> HudPropertyEdit.FILL_X.set(bool(value));
                case "constraints.fillY" -> HudPropertyEdit.FILL_Y.set(bool(value));
                case "constraints.expandX" -> HudPropertyEdit.EXPAND_X.set(bool(value));
                case "constraints.expandY" -> HudPropertyEdit.EXPAND_Y.set(bool(value));
                case "constraints.uniformX" -> HudPropertyEdit.UNIFORM_X.set(bool(value));
                case "constraints.uniformY" -> HudPropertyEdit.UNIFORM_Y.set(bool(value));
                case "constraints.horizontalAlign" -> HudPropertyEdit.HORIZONTAL_ALIGN.set(HudHorizontalAlign.valueOf(text(value)));
                case "constraints.verticalAlign" -> HudPropertyEdit.VERTICAL_ALIGN.set(HudVerticalAlign.valueOf(text(value)));
                default -> throw invalid();
            });
        }
    }

    private static float number(Object raw) {
        if (raw instanceof Number value && Float.isFinite(value.floatValue())) {
            return value.floatValue();
        }
        throw invalid();
    }

    private static String text(Object raw) {
        if (raw instanceof String value && value.length() <= 4096) {
            return value;
        }
        throw invalid();
    }

    private static boolean bool(Object raw) {
        if (raw instanceof Boolean value) {
            return value;
        }
        throw invalid();
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid HUD edit.");
    }

    static Map<String, Object> input() {
        return object("", "view", Map.of("type", "string", "default", "screen",
                        "enum", List.of("screen", "hierarchy", "node", "cell", "resources", "catalog")),
                "hudRef nodeRef cellRef sceneRef", REF,
                "kind", Map.of("type", "string", "enum", KINDS.stream().sorted().toList()),
                "expectedRevision", Map.of("type", "integer", "minimum", 0, "maximum", Long.MAX_VALUE),
                "offset", Map.of("type", "integer", "minimum", 0, "maximum", Integer.MAX_VALUE),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 100, "default", 50));
    }

    record ScreenIntent(String value, String confirmation) {
    }

    static Map<String, Object> screenInput(String key) {
        var field = key.equals("name") ? Map.of("type", "string", "minLength", 1, "maxLength", 120,
                "pattern", "^[^./\\\\:]+$") : REF;
        var input = new LinkedHashMap<>(object(key, key, field, "previewRef", REF,
                "previewOnly", Map.of("type", "boolean", "default", true)));
        input.put("allOf", List.of(confirmation()));
        return input;
    }

    static ScreenIntent screenIntent(Map<String, Object> args, String key) {
        if (args == null || !Set.of(key, "previewRef", "previewOnly").containsAll(args.keySet())
                || !(args.get(key) instanceof String value) || value.isBlank()
                || key.equals("screenRef") && !value.matches("[a-zA-Z0-9-]{1,64}")
                || !(args.getOrDefault("previewOnly", true) instanceof Boolean preview)
                || preview == args.containsKey("previewRef")
                || !preview && (!(args.get("previewRef") instanceof String ref) || !ref.matches("[a-zA-Z0-9-]{1,64}"))) {
            throw new IllegalArgumentException("Invalid HUD screen intent.");
        }
        return new ScreenIntent(value, (String) args.get("previewRef"));
    }

    static Map<String, Object> openingOutput() {
        return object("screenRef previewOnly effect activated", "screenRef previewRef", REF,
                "previewOnly activated", BOOL, "effect", Map.of("enum", List.of("open", "reactivate", "none")),
                "status", Map.of("enum", List.of("READY", "ERROR")));
    }

    static Map<String, Object> creationOutput() {
        return object("name previewOnly durable created refreshPending root cells expandX expandY",
                "name", TEXT, "previewOnly durable created refreshPending expandX expandY", BOOL,
                "root", Map.of("const", "TABLE"), "cells", Map.of("const", 1),
                "screenRef previewRef", REF);
    }

    record AssociationIntent(String sceneRef, long revision, String screenRef, boolean preview, String previewRef) {
    }

    static Map<String, Object> sceneInput() {
        var input = new LinkedHashMap<>(object("sceneRef expectedRevision action",
                "sceneRef screenRef previewRef", REF, "expectedRevision", REVISION,
                "action", Map.of("type", "string", "enum", List.of("set", "remove")),
                "previewOnly", Map.of("type", "boolean", "default", true)));
        input.put("allOf", List.of(confirmation(), Map.of(
                "if", Map.of("properties", Map.of("action", Map.of("const", "set"))),
                "then", Map.of("required", List.of("screenRef")),
                "else", Map.of("not", Map.of("required", List.of("screenRef"))))));
        return input;
    }

    static AssociationIntent sceneIntent(Map<String, Object> args) {
        boolean set = "set".equals(args.get("action"));
        boolean preview = Boolean.TRUE.equals(args.getOrDefault("previewOnly", true));
        if (!Set.of("sceneRef", "expectedRevision", "action", "screenRef", "previewOnly", "previewRef")
                .containsAll(args.keySet()) || !set && !"remove".equals(args.get("action"))
                || set != args.containsKey("screenRef") || preview == args.containsKey("previewRef")
                || !preview && !Boolean.FALSE.equals(args.get("previewOnly"))) {
            throw new IllegalArgumentException("Invalid Scene HUD intent.");
        }
        for (String key : List.of("sceneRef", "screenRef", "previewRef")) {
            if ((key.equals("sceneRef") || args.containsKey(key)) && !string(args, key, "").matches("[a-zA-Z0-9-]{1,64}")) {
                throw new IllegalArgumentException("Invalid reference.");
            }
        }
        return new AssociationIntent((String) args.get("sceneRef"), integer(args.get("expectedRevision"), 0, Long.MAX_VALUE),
                (String) args.get("screenRef"), preview, (String) args.get("previewRef"));
    }

    static Map<String, Object> sceneOutput() {
        var state = object("state", "state", Map.of("enum", List.of("none", "assigned", "malformed")),
                "name", TEXT, "screenRef", REF, "locallyVisible", BOOL);
        return object("sceneRef revision action previewOnly wouldChange changed before after effect source presentation",
                "sceneRef previewRef undoToken", REF, "revision", REVISION,
                "action", Map.of("enum", List.of("set", "remove")), "previewOnly wouldChange changed", BOOL,
                "before after", state, "effect", Map.of("enum", List.of("associate", "replace", "remove", "none")),
                "source", Map.of("enum", List.of("open", "disk", "none")),
                "presentation", Map.of("enum", List.of("unchanged", "invalidate", "detach")));
    }

    record Catalog(String sceneRef, Long revision, int offset, int limit) {
    }

    static Catalog catalog(Map<String, Object> args) {
        if (!"catalog".equals(args.get("view"))
                || !Set.of("view", "offset", "limit", "sceneRef", "expectedRevision").containsAll(args.keySet())
                || args.containsKey("sceneRef") != args.containsKey("expectedRevision")) {
            throw new IllegalArgumentException("Invalid HUD catalog arguments.");
        }
        String ref = null;
        Long revision = null;
        if (args.containsKey("sceneRef")) {
            ref = string(args, "sceneRef", "");
            if (!ref.matches("[a-zA-Z0-9-]{1,64}")) {
                throw new IllegalArgumentException("Invalid scene reference.");
            }
            revision = integer(args.get("expectedRevision"), 0, Long.MAX_VALUE);
        }
        return new Catalog(ref, revision,
                (int) integer(args.getOrDefault("offset", 0), 0, Integer.MAX_VALUE),
                (int) integer(args.getOrDefault("limit", 50), 1, 100));
    }

    private static Map<String, Object> catalogEntry() {
        return object("*", "screenRef", REF, "name", TEXT, "open dirty", BOOL);
    }

    private static Map<String, Object> association() {
        return Map.of("oneOf", List.of(
                object("*", "state", Map.of("const", "none")),
                object("*", "state", Map.of("const", "resolved"), "screen", catalogEntry(), "locallyVisible", BOOL),
                object("state reason", "state", Map.of("const", "unresolved"),
                        "reason", Map.of("enum", List.of("missing", "malformed")), "locallyVisible", BOOL)));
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

    private static Map<String, Object> cellConstraints() {
        return object("*", "minWidth minHeight prefWidth prefHeight maxWidth maxHeight", NATURAL,
                "padTop padRight padBottom padLeft", NUM, "fillX fillY expandX expandY uniformX uniformY", BOOL,
                "horizontalAlign verticalAlign", TEXT);
    }

    static Map<String, Object> output() {
        var constraints = cellConstraints();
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
        var catalog = object("view offset limit total rows", "view", Map.of("const", "catalog"),
                "offset limit total nextOffset", INT, "rows", array(catalogEntry()),
                "sceneRef", REF, "revision", REVISION, "association", association());
        return Map.of("type", "object", "oneOf", List.of(output, catalog));
    }

    private static Map<String, Object> response(String view, String... required) {
        return Map.of("properties", Map.of("view", Map.of("const", view)), "required", List.of(required));
    }
}
