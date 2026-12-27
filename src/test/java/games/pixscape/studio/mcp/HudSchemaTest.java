package games.pixscape.studio.mcp;

import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class HudSchemaTest {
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
}
