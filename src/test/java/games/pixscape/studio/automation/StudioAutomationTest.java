package games.pixscape.studio.automation;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.studio.automation.StudioAutomation.Edit;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.automation.StudioAutomation.Page;
import games.pixscape.studio.automation.StudioAutomation.Position;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

public class StudioAutomationTest {
    private final EditorDocumentManager documents = new EditorDocumentManager();
    private final Page page = new Page(0, 50);
    private final StudioAutomation studio = new StudioAutomation(documents, ctx -> true,
            () -> { throw new AssertionError("Unexpected write"); }, () -> false, null);
    private SceneEditorContext context;
    private Edit edit;

    @Before
    public void open() {
        context = new SceneEditorContext("scene", new StudioEditingModeService());
        context.initializeWorld(new World(new WorldConfiguration()), new TiledAllocatorService(),
                new SceneMeta("Scene", "scene.json"));
        context.layerService().addLayerTop("Layer");
        context.world().process();
        context.selectionService().setActivelayerId(context.layerService().getFirstLayerEntity());
        documents.openScene("scene", "Scene", context);
        context.attached();
        var scene = studio.scene(page);
        edit = new Edit(scene.sceneRef(), scene.activeLayer().layerRef(), scene.revision(), new Position(1, 2));
    }

    @After
    public void close() {
        context.dispose();
    }

    private void refused(String code, Edit request) {
        var history = context.historyManager();
        int cursor = history.getCursor();
        long revision = history.getMutationRevision();
        assertEquals(code, assertThrows(Failure.class, () -> studio.move(request, "unknown")).getMessage());
        assertEquals(cursor, history.getCursor());
        assertEquals(revision, history.getMutationRevision());
        assertFalse(history.isDirty());
    }

    @Test
    public void hudDoesNotActivateAnExistingScene() {
        var hud = documents.openHudScreen("hud", "HUD");
        refused("NO_ACTIVE_SCENE", edit);
        assertSame(hud, documents.activeDocument());
    }

    @Test
    public void reopeningSameNameInvalidatesHandles() {
        var previous = edit;
        documents.closeNow(documents.activeKey());
        open();
        assertNotEquals(previous.sceneRef(), edit.sceneRef());
        refused("INVALID_REFERENCE", previous);
    }

    @Test
    public void replacementAndReattachmentRevokeSceneHandles() {
        context.detached();
        context.attached();
        var second = studio.scene(page);
        assertNotEquals(edit.sceneRef(), second.sceneRef());
        context.resetForSceneReplacement(0);
        context.bindSceneIdentity("scene");
        assertNotEquals(second.sceneRef(), studio.scene(page).sceneRef());
    }

    @Test
    public void changingLayerAndBackRevokesOldReference() {
        int initial = context.selectionService().getActivelayerId();
        int index = context.layerService().addLayerTop("Other");
        context.selectionService().setActivelayerId(context.layerService().getLayerEntity(index));
        context.selectionService().setActivelayerId(initial);
        assertNotEquals(edit.layerRef(), studio.scene(page).activeLayer().layerRef());
        refused("INVALID_REFERENCE", edit);
    }

    @Test
    public void lockAndSpatialLayerAreCheckedAtExecution() {
        int id = context.selectionService().getActivelayerId();
        context.layerService().setLayerLocked(id, true);
        assertTrue(studio.scene(page).activeLayer().locked());
        refused("LAYER_LOCKED", edit);
        context.layerService().setLayerLocked(id, false);
        context.world().getMapper(LayerComponent.class).get(id).spatialEnabled = true;
        refused("INCOMPATIBLE_LAYER", edit);
    }

    @Test
    public void staleRevisionUnknownEntityAndOpenGroupAreAtomic() {
        refused("STALE_REVISION", new Edit(edit.sceneRef(), edit.layerRef(), 99, edit.position()));
        refused("INVALID_REFERENCE", edit);
        context.historyManager().beginGroup("manual");
        refused("BUSY", edit);
        context.historyManager().endGroup();
    }

    @Test
    public void invalidCoordinatesAndPagesFailBeforeDispatch() {
        assertThrows(Failure.class, () -> new Position(Float.NaN, 0));
        assertThrows(Failure.class, () -> new Position(0, Float.POSITIVE_INFINITY));
        assertThrows(Failure.class, () -> new Page(-1, 1));
        assertThrows(Failure.class, () -> new Page(0, 101));
    }
}
