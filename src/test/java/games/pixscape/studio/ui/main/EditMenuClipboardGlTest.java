package games.pixscape.studio.ui.main;

import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.studio.event.EventFlow;
import org.junit.Test;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

/** Opt-in Stage/GL regression for the Edit menu's clipboard command routing. */
public class EditMenuClipboardGlTest {
    @Test
    public void copyAndPasteMenuItemsUseTheActiveClipboardAndHistory() throws Exception {
        withStudio(700, (studio, root) -> {
            open(studio, project(studio, root.child("clipboard")));
            var context = studio.getSceneEditorContext();
            int source = studio.getCanvas().getEditorOps().createGameObject(10, 20);
            context.selectionService().selectOnly(source);
            EventFlow.i().flush();
            int cursor = context.historyManager().getCursor();

            activate(studio, "copy");
            assertTrue(studio.getCanvas().getClipboardService().hasContent());
            assertEquals(cursor, context.historyManager().getCursor());
            activate(studio, "paste");
            int copy = context.selectionService().getFirstSelectedEntityId();
            assertNotEquals(source, copy);
            var pose = context.world().getMapper(TransformComponent.class).get(copy);
            assertEquals(26, pose.x, 0);
            assertEquals(4, pose.y, 0);
            assertEquals(cursor + 1, context.historyManager().getCursor());
            assertTrue(studio.undoActiveDocument());
            studio.render();
            assertFalse(context.world().getEntityManager().isActive(copy));
            assertTrue(context.world().getEntityManager().isActive(source));
        });
    }

    @Test
    public void cutMenuItemDeletesThroughHistoryAndUndoRestoresTheSource() throws Exception {
        withStudio(700, (studio, root) -> {
            open(studio, project(studio, root.child("clipboard")));
            var context = studio.getSceneEditorContext();
            int source = studio.getCanvas().getEditorOps().createGameObject(10, 20);
            int stableId = context.identityRegistry().getStableId(source);
            context.selectionService().selectOnly(source);
            EventFlow.i().flush();
            activate(studio, "cut");
            assertTrue(studio.getCanvas().getClipboardService().hasContent());
            assertFalse(context.world().getEntityManager().isActive(source));
            assertTrue(studio.undoActiveDocument());
            assertTrue(context.identityRegistry().findByStableId(stableId) >= 0);
        });
    }

    @Test
    public void pasteAcrossOpenScenesUsesTheDestinationLayerAndHistory() throws Exception {
        withStudio(700, (studio, root) -> {
            open(studio, project(studio, root.child("two-scenes")));
            var docs = studio.getEditorDocumentManager();
            var aKey = docs.activeKey();
            var a = studio.getSceneEditorContext();
            studio.getSceneService().createNewScene("B");
            var bKey = docs.activeKey();
            var b = studio.getSceneEditorContext();
            assertNotSame(a.world(), b.world());
            assertTrue(docs.activate(aKey));
            int source = studio.getCanvas().getEditorOps().createGameObject(10, 20);
            a.selectionService().selectOnly(source);
            EventFlow.i().flush();
            int original = a.historyManager().getCursor();
            activate(studio, "copy");
            assertTrue(studio.getCanvas().getClipboardService().hasContent());
            assertTrue(docs.activate(bKey));
            int layer = b.layerService().addLayerTop("Destination");
            b.selectionService().setActivelayerId(b.layerService().getLayerEntity(layer));
            studio.render();
            int cursor = b.historyManager().getCursor();
            activate(studio, "paste");
            assertEquals("one paste in the second World", cursor + 1, b.historyManager().getCursor());
            int copy = b.selectionService().getFirstSelectedEntityId();
            var pose = b.world().getMapper(TransformComponent.class).get(copy);
            assertEquals(10, pose.x, 0);
            assertEquals(20, pose.y, 0);
            assertEquals(layer, b.world().getMapper(games.pixscape.runtime.component.EntityIndexComponent.class).get(copy).layerIndex);
            assertEquals(original, a.historyManager().getCursor());
            assertEquals(source, a.selectionService().getFirstSelectedEntityId());
            assertTrue(studio.undoActiveDocument());
            studio.render();
            assertFalse(b.world().getEntityManager().isActive(copy));
            assertTrue(a.world().getEntityManager().isActive(source));
        });
    }

    private static void activate(StudioApplicationAdapter studio, String item) throws Exception {
        Actor actor = (Actor) field(field(studio, "topMenuBar"), item);
        actor.fire(new ChangeListener.ChangeEvent());
        EventFlow.i().flush();
        studio.render();
    }
}
