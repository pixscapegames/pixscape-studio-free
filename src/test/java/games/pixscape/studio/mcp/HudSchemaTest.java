package games.pixscape.studio.mcp;

import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class HudSchemaTest {
    @Test
    public void screenCreationRequiresOneExplicitNameAndDisallowsOverwrite() {
        var request = new HashMap<String, Object>(Map.of("name", "Pause"));
        assertNull(HudSchema.screenIntent(request, "name").confirmation());
        for (String key : List.of("path", "screenRef", "hudRef", "overwrite", "project", "previewRef", "open")) {
            request.put(key, "x");
            assertThrows(IllegalArgumentException.class, () -> HudSchema.screenIntent(request, "name"));
            request.remove(key);
        }
        request.put("previewOnly", false);
        assertThrows(IllegalArgumentException.class, () -> HudSchema.screenIntent(request, "name"));
        request.put("previewRef", "p");
        assertEquals("p", HudSchema.screenIntent(request, "name").confirmation());
    }

    @Test
    public void sceneIntentSeparatesDiscoveryFromConfirmationAndWidgetEditing() {
        var request = new HashMap<String, Object>(Map.of("sceneRef", "s", "expectedRevision", 0, "action", "set"));
        assertThrows(IllegalArgumentException.class, () -> HudSchema.sceneIntent(request));
        request.put("screenRef", "a");
        assertTrue(HudSchema.sceneIntent(request).preview());
        for (String key : List.of("hudRef", "nodeRef", "path", "previewRef", "undoToken", "visibility")) {
            request.put(key, "x");
            assertThrows(IllegalArgumentException.class, () -> HudSchema.sceneIntent(request));
            request.remove(key);
        }
        request.put("previewOnly", false);
        assertThrows(IllegalArgumentException.class, () -> HudSchema.sceneIntent(request));
        request.put("previewRef", "p");
        assertFalse(HudSchema.sceneIntent(request).preview());
        request.put("action", "remove");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.sceneIntent(request));
        request.remove("screenRef");
        assertNull(HudSchema.sceneIntent(request).screenRef());
        request.put("expectedRevision", 1.5);
        assertThrows(IllegalArgumentException.class, () -> HudSchema.sceneIntent(request));
    }

    @Test
    public void interactionsRejectAmbiguousAndMisplacedArguments() {
        var request = new HashMap<String, Object>(Map.of("action", "dialog_result", "operation", "add",
                "hudRef", "h", "expectedRevision", 1, "dialogRef", "d", "kind", "TEXT_BUTTON"));
        assertNull(HudSchema.parseUpdate(request).interaction().resultId());
        request.put("nodeRef", "b");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(request));
        request.remove("kind");
        request.put("operation", "move");
        for (Object offset : List.of(0, 2, 1.25, "1")) {
            request.put("offset", offset);
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(request));
        }
        request.put("offset", -1);
        assertEquals(-1, HudSchema.parseUpdate(request).interaction().offset());
        request.remove("offset");
        request.put("operation", "update");
        request.put("resultId", " ");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(request));
        request.remove("resultId");
        request.remove("dialogRef");
        request.put("action", "window_action");
        request.put("targetRef", "t");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(request));
        request.put("replacementRef", "t2");
        assertEquals("t2", HudSchema.parseUpdate(request).interaction().replacementRef());
    }

    @Test
    public void changingSkinRequiresExplicitChoiceAndOnlyTheScreenTarget() {
        var args = new HashMap<String, Object>(Map.of("hudRef", "h", "expectedRevision", 1, "action", "skin"));
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        args.put("skinRef", null);
        assertNull(HudSchema.parseUpdate(args).skin().ref());
        args.put("skinRef", "s");
        assertEquals("s", HudSchema.parseUpdate(args).skin().ref());
        for (String key : List.of("nodeRef", "cellRef", "patch", "kind", "resourceRef", "previewRef")) {
            args.put(key, "x");
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
            args.remove(key);
        }
    }

    @Test
    public void onlyResourceOverridesMayBeClearedAndOnlyInNodeUpdates() {
        var args = new HashMap<String, Object>(Map.of("hudRef", "h", "expectedRevision", 1,
                "nodeRef", "n", "action", "update"));
        var patch = new HashMap<String, Object>();
        patch.put("fontRef", null);
        patch.put("styleRef", "choice");
        patch.put("images", java.util.Collections.singletonMap("UP", null));
        args.put("patch", patch);
        assertEquals(3, HudSchema.parseUpdate(args).resources().size());
        for (var bad : List.of(java.util.Collections.singletonMap("styleRef", null),
                Map.of("images", Map.of()), Map.of("images", Map.of("down", "image")),
                Map.of("fontRef", "../font.fnt"), Map.of("styleRef", 7))) {
            args.put("patch", bad);
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        }
        args.remove("nodeRef");
        args.put("parentRef", "p");
        args.put("kind", "LABEL");
        args.put("action", "create");
        args.put("patch", patch);
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
    }

    @Test
    public void choicesUseAnInitialArrayOrExactlyOneIndexedOperation() {
        var args = new HashMap<String, Object>(Map.of("hudRef", "h", "expectedRevision", 1,
                "parentRef", "p", "action", "create", "kind", "LIST"));
        for (int size : List.of(0, 100, 101)) {
            args.put("patch", Map.of("items", java.util.Collections.nCopies(size, "A")));
            if (size <= 100) {
                assertNotNull(HudSchema.parseUpdate(args));
            } else {
                assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
            }
        }
        args.remove("kind");
        args.remove("parentRef");
        args.put("action", "update");
        args.put("nodeRef", "n");
        for (Object bad : List.of(List.of("A"), Map.of("operation", "move", "index", 1),
                Map.of("operation", "add", "index", -1, "text", "B"),
                Map.of("operation", "remove", "index", 1, "text", "A"),
                Map.of("operation", "rename", "index", 1.5, "text", "B"))) {
            args.put("patch", Map.of("items", bad));
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        }
        args.put("patch", Map.of("items", Map.of("operation", "move", "index", 1, "toIndex", 0)));
        assertNotNull(HudSchema.parseUpdate(args));
    }

    @Test
    public void updatesDistinguishAbsentNaturalAndZeroAndRequireTypedValues() {
        var dims = new HashMap<String, Object>();
        dims.put("prefWidth", null);
        dims.put("padLeft", 0);
        var args = new HashMap<String, Object>(Map.of("hudRef", "a".repeat(64), "expectedRevision", 1,
                "cellRef", "cell", "action", "update", "patch", Map.of("constraints", dims)));
        var update = HudSchema.parseUpdate(args);
        assertEquals(2, update.fields().size());
        for (var field : update.fields()) {
            if (field.field().name().equals("constraints.prefWidth")) {
                assertNull(field.value());
            } else {
                assertEquals(0f, field.value());
            }
        }
        args.put("previewOnly", false);
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        args.put("previewRef", "p");
        assertEquals("p", HudSchema.parseUpdate(args).previewRef());
        args.put("nodeRef", "n");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        args.remove("cellRef");
        for (Object patch : List.of(Map.of(), Map.of("free", Map.of()), Map.of("free.offsetX", 0),
                Map.of("range", Map.of("min", "5")), Map.of("width", Double.MAX_VALUE),
                Map.of("width", Float.NaN), Map.of("visible", "true"), Map.of("style", "default"),
                Map.of("font", "id"), Map.of("passwordMode", false), Map.of("text", "é".repeat(4097)),
                java.util.Collections.singletonMap("text", null))) {
            args.put("patch", patch);
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        }
        args.put("patch", Map.of("text", "é".repeat(4096)));
        assertNotNull(HudSchema.parseUpdate(args));
        args.put("nodeRef", "n".repeat(65));
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUndo(args));
    }

    @Test
    public void creationRequiresOneDestinationAndOnlyTheArgumentsForItsKind() {
        var args = new HashMap<String, Object>(Map.of("hudRef", "h", "expectedRevision", 1,
                "cellRef", "cell", "action", "create", "kind", "TABLE", "rows", 1, "columns", 64));
        var request = HudSchema.parseUpdate(args);
        assertEquals(1, request.creation().rows());
        assertEquals(64, request.creation().columns());
        for (String key : List.of("rows", "columns")) {
            Object good = args.get(key);
            for (Object bad : List.of(0, 65, 1.5, "1", false)) {
                args.put(key, bad);
                assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
            }
            args.remove(key);
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
            args.put(key, good);
        }
        args.remove("rows");
        args.remove("columns");
        args.put("kind", "IMAGE");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        args.put("resourceRef", "image");
        assertEquals("image", HudSchema.parseUpdate(args).creation().resourceRef());
        args.put("kind", "LABEL");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        args.remove("resourceRef");
        for (String key : List.of("parentRef", "nodeRef", "rows", "columns", "path")) {
            args.put(key, "other");
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
            args.remove(key);
        }
        for (Object patch : List.of(Map.of(), Map.of("constraints", Map.of("padTop", 3)))) {
            args.put("patch", patch);
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        }
        args.put("patch", Map.of("text", "Hello"));
        assertEquals(1, HudSchema.parseUpdate(args).fields().size());
        args.remove("cellRef");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        args.put("parentRef", "p");
        assertEquals("p", HudSchema.parseUpdate(args).creation().parentRef());
        args.put("kind", "DIALOG");
        args.put("patch", Map.of("title", "", "modal", false, "tooltip", Map.of("enabled", true, "text", "")));
        assertEquals(4, HudSchema.parseUpdate(args).fields().size());
        args.put("patch", Map.of("tooltip", Map.of("fontRef", "font")));
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        args.remove("patch");
        args.put("kind", "UNKNOWN");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
    }

    @Test
    public void removalHasNoOptionalCreationOrPropertyArguments() {
        var args = new HashMap<String, Object>(Map.of("hudRef", "hud", "expectedRevision", 1,
                "action", "remove", "nodeRef", "node"));
        assertTrue(HudSchema.parseUpdate(args).removal());
        for (String key : List.of("kind", "cellRef", "parentRef", "resourceRef", "patch", "columns", "rows")) {
            args.put(key, "x");
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
            args.remove(key);
        }
        args.put("previewOnly", false);
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        args.put("previewRef", "p");
        assertEquals("p", HudSchema.parseUpdate(args).previewRef());
        args.remove("nodeRef");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
    }

    @Test
    public void tableArgumentsAreExclusiveToTheirOperations() {
        for (String operation : List.of("insert_row_before", "insert_row_after", "insert_column_before",
                "insert_column_after", "delete_row", "delete_column", "merge", "split", "move_content", "swap_contents")) {
            var args = new HashMap<String, Object>(Map.of("hudRef", "hud", "expectedRevision", 1,
                    "action", "table", "operation", operation, "cellRef", "a"));
            if (operation.equals("delete_column")) {
                assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
                for (Object bad : List.of(-1, 64, 1.5, "1", true)) {
                    args.put("logicalColumn", bad);
                    assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
                }
                args.put("logicalColumn", 63);
            }
            if (List.of("merge", "move_content", "swap_contents").contains(operation)) {
                assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
                args.put("otherCellRef", "b");
            }
            assertEquals(operation, HudSchema.parseUpdate(args).table().operation());
            for (String key : List.of("nodeRef", "parentRef", "logicalColumn", "otherCellRef", "rows", "patch",
                    "resourceRef", "kind", "columns", "name", "id", "previewRef")) {
                if (!args.containsKey(key)) {
                    args.put(key, key.equals("logicalColumn") ? 1 : "b");
                    assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
                    args.remove(key);
                }
            }
            args.put("previewOnly", false);
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
            args.put("previewRef", "preview");
            assertEquals("preview", HudSchema.parseUpdate(args).previewRef());
            args.put("action", "update");
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parseUpdate(args));
        }
    }

    @Test
    public void exactBoundariesAndLogicalTargetRequirements() {
        assertEquals("screen", HudSchema.parse(Map.of()).view());
        var args = new HashMap<String, Object>(Map.of("view", "hierarchy", "hudRef", "r".repeat(64),
                "expectedRevision", Long.MAX_VALUE, "offset", Integer.MAX_VALUE));
        assertEquals(50, HudSchema.parse(args).limit());
        for (int limit : List.of(1, 100)) {
            args.put("limit", limit);
            assertEquals(limit, HudSchema.parse(args).limit());
        }
        for (Object bad : List.of(0, 101, 1.5, "1", false, Long.MAX_VALUE, -1)) {
            args.put("limit", bad);
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parse(args));
        }
        args.remove("limit");
        for (String invalid : List.of("", " ", "/a", "C:\\local", "a".repeat(65))) {
            args.put("nodeRef", invalid);
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parse(args));
        }
        args.remove("nodeRef");
        args.put("view", "resources");
        args.put("kind", "style");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parse(args));
        args.put("nodeRef", "ref");
        assertEquals("style", HudSchema.parse(args).kind());
        args.put("kind", "font");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.parse(args));
        for (String key : List.of("previewOnly", "sceneRef", "selection", "token", "limit", "hudRef")) {
            assertThrows(IllegalArgumentException.class, () -> HudSchema.parse(Map.of(key, "x")));
        }
    }

    @Test
    public void catalogAllowsOnlyProjectPagingOrAnExactScenePair() {
        var request = new java.util.HashMap<String, Object>();
        request.put("view", "catalog");
        assertEquals(50, HudSchema.catalog(request).limit());
        request.put("sceneRef", "scene");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.catalog(request));
        request.put("expectedRevision", 0);
        request.put("limit", 100);
        assertEquals(100, HudSchema.catalog(request).limit());
        for (Object bad : java.util.List.of(0, 101, 1.5, "1")) {
            request.put("limit", bad);
            assertThrows(IllegalArgumentException.class, () -> HudSchema.catalog(request));
        }
        request.remove("limit");
        request.remove("sceneRef");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.catalog(request));
        request.remove("expectedRevision");
        request.put("hudRef", "wrong");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.catalog(request));
    }

    @Test
    public void openingRequiresOnlyAnOpaqueScreenAndAnExplicitConfirmationPair() {
        var request = new java.util.HashMap<String, Object>();
        request.put("screenRef", "screen");
        assertNull(HudSchema.screenIntent(request, "screenRef").confirmation());
        request.put("previewOnly", false);
        assertThrows(IllegalArgumentException.class, () -> HudSchema.screenIntent(request, "screenRef"));
        request.put("previewRef", "P");
        assertEquals("P", HudSchema.screenIntent(request, "screenRef").confirmation());
        request.put("hudRef", "other");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.screenIntent(request, "screenRef"));
        request.remove("hudRef");
        request.put("screenRef", "hud/Pause");
        assertThrows(IllegalArgumentException.class, () -> HudSchema.screenIntent(request, "screenRef"));
    }
}
