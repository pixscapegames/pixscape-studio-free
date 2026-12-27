package games.pixscape.studio.ui.main;

import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.studio.history.commands.ItemMovePreparation;
import games.pixscape.studio.service.gameobject.GameObjectInspection;
import org.junit.Test;

import java.util.List;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

public class GameObjectInspectionGlTest {
    @Test
    public void promotedVisualPublishesMembershipOnlyWithTheNextFrame() throws Exception {
        withStudio(800, (studio, directory) -> {
            var file = project(studio, directory.child("composition"));
            addImage(file.parent(), "part", 16, 16);
            open(studio, file);
            studio.render();
            var ctx = studio.getSceneEditorContext();
            var ops = studio.getCanvas().getEditorOps();
            int root = ops.createStandaloneSprite("part.png", 50, 80, "Twin");
            int child = ops.createStandaloneSprite("part.png", 60, 90, "Twin");
            int empty = ops.createGameObject(50, 60);
            studio.render();
            var ids = ctx.identityRegistry();
            var history = ctx.historyManager();
            var doc = studio.getEditorDocumentManager().activeDocument();
            var move = ItemMovePreparation.prepare(doc, List.of(ids.getStableId(child)),
                    new ItemMovePreparation.Destination(doc, ids.getStableId(ctx.layerService().getEffectiveLayerEntity(root)),
                            ids.getStableId(root), 0));
            assertTrue(move.refusal(), move.accepted());
            history.execute(move.move().command());
            assertThrows(IllegalStateException.class, () -> GameObjectInspection.snapshot(ctx, root));
            studio.render();
            int cursor = history.getCursor();
            long frame = ctx.processedFrameCount();
            int next = ctx.sceneMeta().nextEntityStableId;
            var rows = GameObjectInspection.snapshot(ctx, root);
            assertEquals(2, rows.size());
            assertEquals("SPRITE", rows.getFirst().role().visual());
            assertTrue(rows.getFirst().role().composition());
            assertEquals(ids.getStableId(root), rows.getLast().parent());
            assertEquals(60f, rows.getLast().resolved().x(), .001f);
            assertTrue(GameObjectInspection.snapshot(ctx, -1).stream()
                    .anyMatch(node -> node.key() == ids.getStableId(empty) && node.childCount() == 0));
            assertEquals(frame, ctx.processedFrameCount());
            assertEquals(cursor, history.getCursor());
            assertEquals(next, ctx.sceneMeta().nextEntityStableId);
            history.undo();
            assertThrows(IllegalStateException.class, () -> GameObjectInspection.snapshot(ctx, root));
            studio.render();
            assertFalse(GameObjectInspection.snapshot(ctx, root).getFirst().role().composition());
            history.redo();
            studio.render();
            assertEquals(rows, GameObjectInspection.snapshot(ctx, root));
            var member = ctx.world().getMapper(GameObjectMemberComponent.class).get(child);
            member.parentStableId = ids.getStableId(child);
            assertThrows(IllegalStateException.class, () -> GameObjectInspection.snapshot(ctx, root));
            member.parentStableId = ids.getStableId(root);
        });
    }
}
