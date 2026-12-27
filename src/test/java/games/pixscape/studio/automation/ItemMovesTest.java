package games.pixscape.studio.automation;

import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.Assert.*;

public class ItemMovesTest {
    @Test
    public void emptyCreationRequiresAnExplicitDestinationAndExactConfirmation() {
        var request = new HashMap<String, Object>(Map.of("sceneRef", "scene", "expectedRevision", 0L,
                "action", "create_empty", "parentRef", "parent"));
        assertNull(GroupRequests.parse(request).gesture().name());
        assertThrows(IllegalArgumentException.class, () -> ItemMoves.parse(request));
        for (String field : List.of("layerRef", "entityRefs", "beforeRef", "afterRef", "previewRef", "x", "y")) {
            request.put(field, "invalid");
            assertThrows(IllegalArgumentException.class, () -> GroupRequests.parse(request));
            request.remove(field);
        }
        request.remove("parentRef");
        request.put("layerRef", "actors");
        request.put("x", 352);
        assertThrows(IllegalArgumentException.class, () -> GroupRequests.parse(request));
        request.put("y", 157.25);
        request.put("name", "Camp");
        var preview = GroupRequests.parse(request);
        assertEquals(157.25, preview.gesture().y().doubleValue(), 0);
        request.put("previewOnly", false);
        assertThrows(IllegalArgumentException.class, () -> GroupRequests.parse(request));
        request.put("previewRef", "approval");
        assertEquals(preview.gesture(), GroupRequests.parse(request).gesture());
        for (Object bad : List.of(Double.MAX_VALUE, Float.NaN, Double.POSITIVE_INFINITY, "1")) {
            request.put("x", bad);
            assertThrows(IllegalArgumentException.class, () -> GroupRequests.parse(request));
        }
    }

    @Test
    public void groupingHasNoImplicitTargetAndDoesNotAcceptMoveFields() {
        var request = input();
        request.put("action", "group");
        assertThrows(IllegalArgumentException.class, () -> GroupRequests.parse(request));
        request.remove("parentRef");
        assertEquals(List.of("a", "b"), GroupRequests.parse(request).gesture().sources());
        for (String field : List.of("layerRef", "assetRef", "path", "beforeRef", "afterRef", "x", "y")) {
            request.put(field, "invalid");
            assertThrows(IllegalArgumentException.class, () -> GroupRequests.parse(request));
            request.remove(field);
        }
        for (var values : List.of(List.of(), List.of("a", "a"), List.of(" "), List.of(1),
                IntStream.range(0, 101).mapToObj(Integer::toString).toList())) {
            request.put("entityRefs", values);
            assertThrows(IllegalArgumentException.class, () -> GroupRequests.parse(request));
        }
    }

    private static Map<String, Object> input() {
        return new HashMap<>(Map.of("sceneRef", "scene", "expectedRevision", 1, "action", "move",
                "parentRef", "mage", "entityRefs", List.of("a", "b")));
    }

    @Test
    public void requestRetainsTheOriginalOrderAndTheExactAnchor() {
        var request = input();
        request.put("afterRef", "a");
        var first = ItemMoves.parse(request);
        assertNull(first.confirmation());
        request.put("previewOnly", false);
        request.put("previewRef", "approval");
        assertEquals(first.gesture(), ItemMoves.parse(request).gesture());
        request.put("entityRefs", List.of("b", "a"));
        assertNotEquals(first.gesture(), ItemMoves.parse(request).gesture());
        request.remove("afterRef");
        request.put("beforeRef", "b");
        assertEquals("b", ItemMoves.parse(request).gesture().before());
        request.remove("parentRef");
        request.put("layerRef", "actors");
        assertEquals("actors", ItemMoves.parse(request).gesture().layer());
    }

    @Test
    public void rejectsUnknownNullAndMutuallyExclusiveFieldsWithoutSdk() {
        for (String field : input().keySet()) {
            var args = input();
            args.remove(field);
            assertThrows(IllegalArgumentException.class, () -> ItemMoves.parse(args));
        }
        for (String field : List.of("action", "sceneRef", "entityRefs", "expectedRevision", "parentRef",
                "beforeRef", "afterRef", "previewOnly", "previewRef", "layerRef")) {
            var args = input();
            args.put(field, null);
            assertThrows(IllegalArgumentException.class, () -> ItemMoves.parse(args));
        }
        var args = input();
        args.put("beforeRef", "b");
        args.put("afterRef", "a");
        assertThrows(IllegalArgumentException.class, () -> ItemMoves.parse(args));
        Map.of("action", "create", "previewOnly", false, "previewRef", "x", "layerRef", "actors",
                "index", 1, "path", "file", "x", 5, "entityId", 1, "name", "actor", "parentRef", "p".repeat(65))
                .forEach((key, value) -> {
                    var q = input();
                    q.put(key, value);
                    assertThrows(IllegalArgumentException.class, () -> ItemMoves.parse(q));
                });
    }

    @Test
    public void requiresDistinctBoundedStringsAndNonNegativeIntegralRevision() {
        var args = input();
        for (Object bad : List.of("1", 1.5, 1.0, -1, Long.MIN_VALUE, true, Double.NaN)) {
            args.put("expectedRevision", bad);
            assertThrows(IllegalArgumentException.class, () -> ItemMoves.parse(args));
        }
        args.put("expectedRevision", Long.MAX_VALUE);
        var refs = IntStream.rangeClosed(0, 100).mapToObj(Integer::toString).toList();
        for (Object bad : List.of(List.of(), "a", List.of("a", "a"), List.of(" "), List.of(1), refs)) {
            args.put("entityRefs", bad);
            assertThrows(IllegalArgumentException.class, () -> ItemMoves.parse(args));
        }
        args.put("entityRefs", refs.subList(1, 101));
        assertEquals(100, ItemMoves.parse(args).gesture().sources().size());
        assertEquals(65536L, ItemMoves.units(Map.of("keys", List.of("x".repeat(65535), 1))));
    }
}
