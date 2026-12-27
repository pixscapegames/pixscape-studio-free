package games.pixscape.studio.ui.hud;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.automation.HudReads;
import games.pixscape.studio.automation.StudioAutomation;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.document.HudScreenEditorDocument;
import games.pixscape.studio.service.hud.HudEditorSession;
import games.pixscape.studio.service.hud.HudLayoutAuthoring;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class HudReadsTest {
    private final EditorDocumentManager documents = new EditorDocumentManager();
    private final HudScreenEditorDocument tab = documents.openHudScreen("hud/test", "Test");
    private final ProjectConfig previous = ProjectConfig.getInstance();
    private final HudReads.Query screen = new HudReads.Query("screen", null, 0, null, null, null, 0, 50);
    private HudEditorSession session;
    private HudReads reads;

    @Before
    public void project() throws Exception {
        var config = new ProjectConfig();
        config.projectDirectoryPath = "test-project";
        ProjectConfig.setInstance(config);
        session = HudPanelTestSupport.projectedSession(tab);
        HudPanelTestSupport.projectDirectory(session, new FileHandle(config.projectDirectoryPath));
        reads = client();
    }

    private HudReads client() {
        return new StudioAutomation(documents, context -> false, () -> null, () -> false, null)
                .withHud(() -> session).hud();
    }

    @After
    public void restore() {
        ProjectConfig.setInstance(previous);
        documents.clearForTeardown();
    }

    private HudReads.Query hierarchy(Map<String, Object> context) {
        return new HudReads.Query("hierarchy", (String) context.get("hudRef"), (long) context.get("revision"),
                null, null, null, 0, 50);
    }

    @Test
    public void oneEmptyCellIsDiscoverableWithoutSelectingOrOpeningAWorld() {
        var context = reads.read(screen, null);
        var query = hierarchy(context);
        var rows = (List<?>) reads.read(query, null).get("rows");
        assertEquals(2, rows.size());
        var cell = (Map<?, ?>) rows.getLast();
        assertEquals("cell", cell.get("record"));
        assertEquals(context.get("rootRef"), cell.get("parentRef"));
        assertEquals(true, cell.get("empty"));
        assertEquals(rows, reads.read(query, null).get("rows"));
        assertEquals(context, reads.read(screen, null));
        assertNull(session.selectedNodeId());
        assertNull(session.selectedCellId());
        assertFalse(tab.editSession().canUndo());
        assertThrows(StudioAutomation.Failure.class, () -> client().read(query, null));
    }

    @Test
    public void revisitingTheSameTabAndChangingProjectInvalidateReferences() {
        var before = reads.read(screen, null);
        documents.openHudScreen("hud/other", "Test");
        documents.activate(tab.key());
        assertThrows(StudioAutomation.Failure.class, () -> reads.read(hierarchy(before), null));
        var after = reads.read(screen, null);
        assertNotEquals(before.get("hudRef"), after.get("hudRef"));
        ProjectConfig.getInstance().projectDirectoryPath = "different";
        assertThrows(StudioAutomation.Failure.class, () -> reads.read(screen, null));
    }

    @Test
    public void publicationAdvancesAcrossUndoAndRedoButSavingOnlyUpdatesDirty() {
        var old = reads.read(screen, null);
        var edit = tab.editSession();
        edit.edit("Insert", doc -> {
            HudLayoutAuthoring.addLabel(doc, "root", "Count", null);
            return doc;
        });
        var changed = reads.read(screen, null);
        assertEquals(1L, changed.get("revision"));
        assertTrue(edit.undo());
        assertEquals(0, edit.currentRevision());
        var restored = reads.read(screen, null);
        assertEquals(2L, restored.get("revision"));
        assertNotEquals(old.get("rootRef"), restored.get("rootRef"));
        assertThrows(StudioAutomation.Failure.class, () -> reads.read(hierarchy(old), null));
        assertTrue(edit.canRedo());
        assertTrue(edit.redo());
        assertEquals(3L, reads.read(screen, null).get("revision"));
        edit.markSaved();
        var saved = reads.read(screen, null);
        assertEquals(false, saved.get("dirty"));
        assertEquals(3L, saved.get("revision"));
    }
}
