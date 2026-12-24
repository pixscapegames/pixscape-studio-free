package games.pixscape.studio.ui.main;

import com.badlogic.gdx.scenes.scene2d.ui.Window;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.studio.automation.StudioAutomation.Edit;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.automation.StudioAutomation.Page;
import games.pixscape.studio.automation.StudioAutomation.Position;
import games.pixscape.studio.automation.StudioAutomation.Read;
import org.junit.Test;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

/** Opt-in test of the actual desktop commands and the active document router. */
public class StudioAutomationGlTest {
    private static final Page PAGE = new Page(0, 50);

    @Test
    public void sessionWritesShareTheNativeHistoryAndCannotUndoManualEdits() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("automation"));
            addImage(file.parent(), "image", 80, 40);
            open(app, file);
            app.render();
            var studio = app.automationSession();
            var scene = studio.scene(PAGE);
            String owner = scene.sceneRef();
            String layer = scene.activeLayer().layerRef();
            var image = studio.assets(owner, PAGE).images().getFirst();
            assertEquals(0, studio.assets(owner, new Page(1, 1)).images().size());
            var start = new Position(200, 200);
            var creation = studio.create(new Edit(owner, layer, scene.revision(), start), image.assetRef());
            app.render();
            var created = studio.scene(PAGE);
            assertEquals(1, created.total());
            assertEquals(start, created.sprites().getFirst().position());
            assertTrue(created.dirty());
            var edit = new Edit(owner, layer, created.revision(), start);
            assertFalse(studio.move(edit, creation.entityRef()).changed());
            assertEquals(created, studio.scene(PAGE));
            var other = app.automationSession();
            var foreign = other.scene(PAGE);
            var foreignEdit = new Edit(foreign.sceneRef(), foreign.activeLayer().layerRef(), foreign.revision(), start);
            assertThrows(Failure.class, () -> other.move(foreignEdit, foreign.sprites().getFirst().entityRef()));
            var move = new Edit(owner, layer, created.revision(), new Position(328, 200));
            var moved = studio.move(move, creation.entityRef());
            app.render();
            assertEquals(move.position(), studio.scene(PAGE).sprites().getFirst().position());
            var read = new Read(owner, moved.revision());
            assertEquals(creation.entityRef(), studio.selection(read, PAGE).get("primaryRef"));
            assertEquals(moved.revision(), studio.entity(read, creation.entityRef()).get("revision"));
            assertEquals(moved.revision(), studio.captureRevision(read, app.getSceneEditorContext()));
            assertEquals(start, studio.undo(owner, moved.revision(), moved.undoToken()).position());
            app.render();
            assertTrue(app.undoActiveDocument());
            app.render();
            assertEquals(0, studio.scene(PAGE).total());
            assertFalse(studio.scene(PAGE).dirty());
            assertTrue(app.redoActiveDocument());
            app.render();
            var context = app.getSceneEditorContext();
            int id = context.selectionService().getFirstSelectedEntityId();
            var ops = app.getCanvas().getEditorOps();
            ops.applyTransform(IntArray.with(id), null, null, null, null, .3f, 2f, 3f, 5f, 6f);
            var second = studio.move(new Edit(owner, layer, studio.scene(PAGE).revision(), move.position()),
                    creation.entityRef());
            var pose = context.world().getMapper(TransformComponent.class).get(id);
            assertArrayEquals(new float[]{328, 200, .3f, 2, 3, 5, 6}, new float[]{pose.x, pose.y, pose.rotationRad,
                    pose.scaleX, pose.scaleY, pose.originX, pose.originY}, 0);
            ops.applyTransform(IntArray.with(id), 329f, null, null, null, null, null, null, null, null);
            var manual = studio.scene(PAGE);
            assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () ->
                    studio.undo(owner, manual.revision(), second.undoToken())).getMessage());
            assertEquals(manual, studio.scene(PAGE));
            assertTrue(app.undoActiveDocument());
            var restored = studio.scene(PAGE);
            assertEquals(second.position(), restored.sprites().getFirst().position());
            assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () ->
                    studio.undo(owner, restored.revision(), second.undoToken())).getMessage());
        });
    }

    @Test
    public void modalMissingImageAndRecycledEntityAreRejected() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("validation"));
            addImage(file.parent(), "a", 16, 16);
            addImage(file.parent(), "b", 32, 32);
            open(app, file);
            app.render();
            var studio = app.automationSession();
            var scene = studio.scene(PAGE);
            String owner = scene.sceneRef();
            String layer = scene.activeLayer().layerRef();
            var images = studio.assets(owner, PAGE).images();
            var edit = new Edit(owner, layer, scene.revision(), new Position(10, 10));
            var dialog = new Window("Busy", com.kotcrab.vis.ui.VisUI.getSkin());
            dialog.setModal(true);
            app.getUiStage().addActor(dialog);
            assertEquals("BUSY", assertThrows(Failure.class, () -> studio.create(edit, images.getFirst().assetRef()))
                    .getMessage());
            assertEquals("BUSY", assertThrows(Failure.class, () ->
                    studio.select(owner, scene.revision(), java.util.List.of())).getMessage());
            dialog.remove();
            var text = new com.kotcrab.vis.ui.widget.VisTextField("Editing");
            app.getUiStage().addActor(text);
            app.getUiStage().setKeyboardFocus(text);
            assertEquals("BUSY", assertThrows(Failure.class, () ->
                    studio.select(owner, scene.revision(), java.util.List.of())).getMessage());
            assertEquals("BUSY", assertThrows(Failure.class, () ->
                    studio.setProperties(owner, "ref", scene.revision(), java.util.Map.of("visible", false))).getMessage());
            text.remove();
            assertTrue(file.parent().child("orig/images/a.png").delete());
            assertThrows(Failure.class, () -> studio.create(edit, images.getFirst().assetRef()));
            assertEquals(scene, studio.scene(PAGE));
            var created = studio.create(edit, images.getLast().assetRef());
            app.render();
            assertFalse(studio.undo(owner, created.revision(), created.undoToken()).exists());
            app.render();
            app.getCanvas().getEditorOps().createStandaloneSprite("b.png", 30, 40);
            app.render();
            var manual = studio.scene(PAGE);
            assertNotEquals(created.entityRef(), manual.sprites().getFirst().entityRef());
            var attempt = new Edit(owner, layer, manual.revision(), edit.position());
            assertThrows(Failure.class, () -> studio.move(attempt, created.entityRef()));
            assertEquals(manual, studio.scene(PAGE));
            var read = new Read(owner, null);
            assertThrows(Failure.class, () -> studio.entity(read, created.entityRef()));
            String existing = manual.sprites().getFirst().entityRef();
            studio.entity(read, existing);
            assertThrows(Failure.class, () -> studio.move(attempt, existing));
            var replacement = project(app, directory.child("replacement"));
            open(app, replacement);
            app.render();
            assertThrows(Failure.class, () -> studio.captureRevision(read, app.getSceneEditorContext()));
            assertThrows(Failure.class, () -> studio.entity(read, existing));
            assertThrows(Failure.class, () -> studio.editableProperties(read, existing));
            assertThrows(Failure.class, () -> studio.select(owner, manual.revision(), java.util.List.of(existing)));
            assertThrows(Failure.class, () -> studio.setProperties(owner, existing, manual.revision(),
                    java.util.Map.of("visible", false)));
            assertNotEquals(owner, studio.scene(PAGE).sceneRef());
        });
    }
}
