package games.pixscape.studio.mcp;

import games.pixscape.studio.automation.StudioAutomation;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.service.gameobject.GameObjectIndex;
import games.pixscape.studio.service.gameobject.GameObjectInspection;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class GameObjectPublisherTest {
    @Test
    public void proofBudgetIsInclusive() {
        GameObjectPublisher.limit(65_536);
        assertThrows(GameObjectInspection.Limit.class, () -> GameObjectPublisher.limit(65_537));
    }

    @Test
    public void malformedProposalsFailBeforeStudioLookup() {
        var studio = new StudioAutomation(new EditorDocumentManager(), context -> true, () -> null, () -> false, null);
        var index = new GameObjectIndex();
        Map<String, Object> input = Map.of("sceneRef", "scene", "expectedRevision", 0,
                "entityRef", "root", "name", "Mage");
        for (String key : List.of("sceneRef", "entityRef", "name", "expectedRevision", "previewOnly", "previewRef")) {
            var args = new HashMap<>(input);
            args.put(key, null);
            assertEquals("INVALID_REQUEST", assertThrows(StudioAutomation.Failure.class,
                    () -> studio.beginPublication(args, index, () -> true)).getMessage());
        }
        for (var extra : List.of(Map.of("previewRef", "unused"), Map.of("previewOnly", false),
                Map.of("expectedRevision", -1), Map.of("expectedRevision", 0.5), Map.of("overwrite", true),
                Map.of("name", "../Mage"), Map.of("entityRefs", List.of("a", "b")))) {
            var args = new HashMap<>(input);
            args.putAll(extra);
            assertEquals("INVALID_REQUEST", assertThrows(StudioAutomation.Failure.class,
                    () -> studio.beginPublication(args, index, () -> true)).getMessage());
        }
    }
}
