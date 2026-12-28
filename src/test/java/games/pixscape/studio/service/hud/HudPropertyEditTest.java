package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.hud.document.*;
import org.junit.Test;

import static games.pixscape.studio.service.hud.HudPropertyEdit.*;
import static org.junit.Assert.*;

public class HudPropertyEditTest {
    @Test
    public void modalActivationOnlyOnImmediateFreeDialogButLegacyContentRemainsEditable() {
        var direct = HudLayoutAuthoring.addChild(doc, "root", HudNodeKind.DIALOG);
        node(direct, MODAL.set(false)).apply(doc);
        node(direct, MODAL.set(true)).apply(doc);
        var window = HudLayoutAuthoring.addChild(doc, "root", HudNodeKind.WINDOW);
        node(window, MODAL.set(true)).apply(doc);
        for (String parent : java.util.List.of(window,
                HudLayoutAuthoring.addChild(doc, "root", HudNodeKind.GROUP),
                HudLayoutAuthoring.addChild(doc, "root", HudNodeKind.TABLE))) {
            var id = HudLayoutAuthoring.addChild(doc, parent, HudNodeKind.DIALOG);
            var dialog = HudLayoutAuthoring.node(doc, id).dialog;
            assertFalse(dialog.modal);
            assertThrows(HudEditRejectedException.class, () -> node(id, MODAL.set(true)).apply(doc));
            dialog.modal = true;
            node(id, TITLE.set("")).apply(doc);
            assertTrue(dialog.modal);
            node(id, MODAL.set(false)).apply(doc);
            assertFalse(dialog.modal);
        }
    }

    @Test
    public void windowActionsUseExplicitTargetsAndPreserveOrder() {
        String source = HudLayoutAuthoring.addTextButton(doc, "root", "Pause", null);
        String window = HudLayoutAuthoring.addChild(doc, "root", HudNodeKind.WINDOW);
        String dialog = HudLayoutAuthoring.addChild(doc, window, HudNodeKind.DIALOG);
        var result = HudLayoutAuthoring.addDialogResultButton(doc, dialog, HudNodeKind.TEXT_BUTTON);
        var show = HudWindowActionKind.SHOW;
        new HudStructureEdit.WindowAction(source, null, dialog, show).apply(doc);
        new HudStructureEdit.WindowAction(source, null, window, show).apply(doc);
        new HudStructureEdit.WindowAction(source, dialog, dialog, HudWindowActionKind.HIDE).apply(doc);
        var actions = HudLayoutAuthoring.node(doc, source).windowActions;
        assertEquals(HudWindowActionKind.HIDE, actions.getFirst().action);
        assertEquals(window, actions.getLast().targetId);
        assertThrows(HudEditRejectedException.class,
                () -> new HudStructureEdit.WindowAction(source, dialog, window, show).apply(doc));
        assertThrows(HudEditRejectedException.class,
                () -> new HudStructureEdit.WindowAction(result, null, window, show).apply(doc));
        assertThrows(HudEditRejectedException.class,
                () -> new HudStructureEdit.WindowAction(source, null, bar, show).apply(doc));
    }

    @Test
    public void choiceSelectionFollowsRowsRatherThanStrings() {
        var id = HudLayoutAuthoring.addList(doc, "root", null);
        var list = HudLayoutAuthoring.node(doc, id).list;
        node(id, ITEMS.set(new Items.Values(java.util.List.of("A", "A", "B"))), SELECTED_INDEX.set(1)).apply(doc);
        node(id, ITEMS.set(new Items.Move(1, 2))).apply(doc);
        assertEquals(java.util.List.of("A", "B", "A"), list.items);
        assertEquals(2, list.selectedIndex);
        node(id, ITEMS.set(new Items.Remove(0))).apply(doc);
        assertEquals(1, list.selectedIndex);
        node(id, ITEMS.set(new Items.Remove(1))).apply(doc);
        assertEquals(0, list.selectedIndex);
        node(id, REQUIRED.set(false), SELECTED_INDEX.set(-1)).apply(doc);
        var change = node(id, REQUIRED.set(true)).apply(doc);
        assertEquals(new Difference("selectedIndex", -1, 0), change.getLast());
        assertThrows(HudEditRejectedException.class, () -> preview(session(), node(id, SELECTED_INDEX.set(-1))));
    }

    @Test
    public void rejectsDuplicateSelectBoxAndPreservesRedo() {
        var id = HudLayoutAuthoring.addSelectBox(doc, "root", null);
        var session = session();
        session.bindActivePreview((a, d, v) -> {});
        var edit = node(id, ITEMS.set(new Items.Add(0, "New")));
        var plan = preview(session, edit);
        assertEquals(new Difference("selectedIndex", 0, 1), plan.values().getLast());
        session.properties("Add", edit, null, 2, false, plan, () -> {});
        assertTrue(session.undo());
        assertThrows(HudEditRejectedException.class,
                () -> preview(session, node(id, ITEMS.set(new Items.Rename(1, "Option 1")))));
        assertTrue(session.redo());
        assertEquals(1, HudLayoutAuthoring.node(session.document(), id).selectBox.selectedIndex);
    }

    @Test
    public void sliderUsesFinalRangeAndKeepsAuthoredPrecision() {
        var id = HudLayoutAuthoring.addSlider(doc, "root", null);
        var session = session();
        session.bindActivePreview((a, d, v) -> {});
        var edit = node(id, MAX.set(300f), MIN.set(200f), VALUE.set(251.125f), STEP_SIZE.set(5f));
        var plan = preview(session, edit);
        session.properties("Volume", edit, null, 2, false, plan, () -> {});
        assertEquals(251.125f, HudLayoutAuthoring.node(session.document(), id).slider.value, 0f);
        assertThrows(HudEditRejectedException.class, () -> preview(session, node(id, MIN.set(260f))));
        assertTrue(session.undo());
        assertFalse(session.isDirty());
    }

    @Test
    public void maskedInputRejectsTextWithoutReadingItIntoDifferences() {
        var id = HudLayoutAuthoring.addTextField(doc, "root", null);
        HudLayoutAuthoring.node(doc, id).textField.passwordMode = true;
        assertThrows(HudEditRejectedException.class, () -> preview(session(), node(id, TEXT.set("blocked"))));
        assertEquals(1, preview(session(), node(id, MESSAGE_TEXT.set("Name"))).values().size());
    }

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
