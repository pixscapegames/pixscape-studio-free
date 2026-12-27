package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.hud.document.*;
import org.junit.Test;

import static games.pixscape.studio.service.hud.HudPropertyEdit.*;
import static org.junit.Assert.*;

public class HudPropertyEditTest {
    private final HudDocumentV1 doc = new HudDocumentV1(new HudNode("root", HudNodeKind.GROUP));
    private final String bar = HudLayoutAuthoring.addProgressBar(doc, "root", null);

    private HudDocumentEditSession session() {
        var asset = new HudScreenAsset();
        asset.documentId = "hud/main.json";
        return new HudDocumentEditSession(asset, doc);
    }

    private static HudPropertyEdit.Plan preview(HudDocumentEditSession e, HudPropertyEdit change) {
        return e.properties("Update", change, null, 2, true, null, () -> {});
    }

    @Test
    public void mergedRangeHasOneHistoryEntryAndNoPreviewSideEffects() {
        var e = session();
        int[] installs = {0};
        e.bindActivePreview((a, d, v) -> installs[0]++);
        var change = node(bar, MIN.set(200f), MAX.set(300f), VALUE.set(250f), STEP_SIZE.set(5f));
        var plan = preview(e, change);
        assertEquals(0, installs[0]);
        assertFalse(e.isDirty());
        assertEquals(plan, e.properties("Update", change, null, 2, false, plan, () -> {}));
        assertEquals(1, installs[0]);
        assertEquals(1, e.publicationGeneration());
        assertEquals(1, e.historySize());
        assertEquals(0, e.previousRevision());
        assertTrue(e.undo());
        assertTrue(e.canRedo());
        assertFalse(preview(e, node(bar, MIN.set(0f))).changed());
        assertThrows(HudEditRejectedException.class, () -> preview(e, node(bar, MIN.set(200f))));
        assertThrows(HudEditRejectedException.class,
                () -> e.properties("Update", change, null, 2, false, plan, () -> {}));
        assertTrue(e.canRedo());
        assertEquals(2, installs[0]);
        assertTrue(e.redo());
        assertEquals(3, e.publicationGeneration());
    }

    @Test
    public void rejectsWrongDomainDuplicateNonFiniteAndUnsupportedPayload() {
        var e = session();
        assertThrows(HudEditRejectedException.class, () -> MIN.set(Float.NaN));
        assertThrows(HudEditRejectedException.class, () -> VALUE.set(Float.POSITIVE_INFINITY));
        assertThrows(HudEditRejectedException.class, () -> WIDTH.set(null));
        assertThrows(HudEditRejectedException.class, () -> node(bar, MIN.set(1f), MIN.set(1f)));
        assertThrows(HudEditRejectedException.class, () -> preview(e, cell(bar, PAD_TOP.set(2f))));
        assertThrows(HudEditRejectedException.class, () -> preview(e, node(bar, PAD_TOP.set(2f))));
        assertThrows(HudEditRejectedException.class, () -> preview(e, node("root", WIDTH.set(2f))));
        assertThrows(HudEditRejectedException.class, () -> preview(e, node(bar, VISIBLE.set(false), TEXT.set("x"))));
        assertThrows(HudEditRejectedException.class, () -> preview(e, node(bar, PIVOT_Y.set(1.1f))));
        assertThrows(HudEditRejectedException.class, () -> preview(e, node(bar, STEP_SIZE.set(0f))));
        assertFalse(e.isDirty());
        var dialog = new HudNode("dialog", HudNodeKind.DIALOG);
        doc.root.children.add(HudChild.free(dialog, new HudFreePlacement()));
        assertThrows(HudEditRejectedException.class, () -> node("dialog", VISIBLE.set(true)).apply(doc));
    }

    @Test
    public void naturalZeroAndOmittedDimensionsAreDistinct() {
        String table = HudLayoutAuthoring.addTable(doc, "root", 1, 2);
        var first = HudLayoutAuthoring.node(doc, table).table.rows.getFirst().cells.getFirst();
        first.constraints.maxHeight = 75f;
        first.constraints.prefWidth = 19f;
        var plan = preview(session(), cell(first.id, MIN_HEIGHT.set(0f), PREF_WIDTH.set(null)));
        assertEquals(2, plan.values().size());
        assertEquals(0f, plan.values().getFirst().after());
        assertNull(plan.values().getLast().after());
        assertEquals(19f, first.constraints.prefWidth, 0f);
    }

    @Test
    public void installationAndLateObserverCannotReenterTheTransaction() {
        var e = session();
        e.bindActivePreview((a, d, v) -> {
            assertThrows(IllegalStateException.class, e::inspect);
            assertThrows(HudEditRejectedException.class, e::undo);
            e.afterPublication(() -> {
                assertEquals(1, e.currentRevision());
                assertThrows(HudEditRejectedException.class, e::undo);
                throw new IllegalStateException("late observer");
            });
        });
        e.properties("Disable", node(bar, DISABLED.set(true)), null, 1, false, null, () -> {});
        assertEquals(1, e.publicationGeneration());
        assertFalse(e.busy());
        e.bindActivePreview((a, d, v) -> {
            throw new IllegalArgumentException("candidate");
        });
        assertThrows(HudEditRejectedException.class, e::undo);
        assertTrue(e.canUndo());
        assertEquals(1, e.publicationGeneration());
    }
}
