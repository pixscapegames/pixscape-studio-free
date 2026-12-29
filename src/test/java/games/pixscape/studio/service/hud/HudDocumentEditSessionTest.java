package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.hud.document.*;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class HudDocumentEditSessionTest {
    @Test
    public void previewCopiesFollowTheDestinationRevisionAcrossNavigationAndBranching() {
        var session = session(document("root"));
        var previews = new java.util.ArrayList<HudDocumentV1>();
        session.bindActivePreview((asset, candidate, validation) -> {
            assertNotSame(validation.validatedDocument().document(), candidate);
            previews.add(candidate);
        });

        resize(session, 10f);
        resize(session, 20f);
        previews.get(0).root.actor.width = 99f;
        assertTrue(session.undo());
        assertEquals(10f, previews.get(2).root.actor.width, 0f);
        previews.get(2).root.actor.width = 98f;
        assertTrue(session.redo());
        assertEquals(20f, previews.get(3).root.actor.width, 0f);
        assertTrue(session.undo());

        session.edit("Branch", candidate -> {
            assertEquals(10f, candidate.root.actor.width, 0f);
            candidate.root.actor.width += 5f;
            return candidate;
        });
        assertFalse(session.canRedo());
        assertEquals(15f, previews.get(5).root.actor.width, 0f);
        assertEquals(10f, previews.get(4).root.actor.width, 0f);
        assertEquals(15f, session.document().root.actor.width, 0f);
    }

    @Test
    public void publishedMembershipFollowsTheCurrentRevisionAcrossSkinAndHistoryBranches() {
        var session = session(document("root"));
        var observed = new java.util.ArrayList<Boolean>();
        session.addListener(() -> observed.add(session.containsPublishedNode("child")));
        assertTrue(session.containsPublishedNode("root"));
        assertFalse(session.containsPublishedNode("child"));

        session.edit("Add child", candidate -> {
            candidate.root.children.add(HudChild.direct(new HudNode("child", HudNodeKind.GROUP)));
            return candidate;
        });
        session.document().root.children.clear();
        session.markSaved();
        session.editSkin("Assign skin", "orig/skins/7/game.json");
        assertTrue(session.undo());
        assertTrue(session.undo());
        assertTrue(session.redo());
        assertTrue(session.undo());
        resize(session, 80f);

        assertFalse(session.canRedo());
        assertFalse(session.containsPublishedNode("child"));
        assertEquals(java.util.List.of(true, true, true, true, false, true, false, false), observed);
    }

    @Test
    public void publishedMembershipRejectsInstallationAndClosedReads() {
        var session = session(document("root"));
        var installs = new AtomicInteger();
        session.bindActivePreview((asset, candidate, validation) -> {
            installs.incrementAndGet();
            assertThrows(IllegalStateException.class, () -> session.containsPublishedNode("root"));
            throw new IllegalStateException("Preview unavailable");
        });

        session.edit("No change", candidate -> candidate);
        assertEquals(0, installs.get());
        assertThrows(HudEditRejectedException.class, () -> resize(session, 90f));
        assertEquals(1, installs.get());
        assertTrue(session.containsPublishedNode("root"));
        session.close();
        assertThrows(IllegalArgumentException.class, () -> session.containsPublishedNode("root"));
        assertThrows(IllegalArgumentException.class, session::document);
    }

    @Test
    public void inspectingPublishedDataPreservesRedoAndPreviousSnapshots() {
        var edit = session(HudLayoutAuthoring.newScreenDocument());
        edit.edit("Insert", candidate -> {
            HudLayoutAuthoring.addLabel(candidate, "root", "Diamonds", null);
            return candidate;
        });
        var occupied = edit.inspect();
        assertTrue(edit.undo());
        var read = edit.inspect();
        assertFalse(edit.isDirty());
        assertTrue(edit.canRedo());
        assertEquals(2, read.hierarchy().size());
        var cell = (HudInspection.Cell) read.hierarchy().get(1);
        assertTrue(cell.constraints().expandX());
        assertTrue(cell.constraints().expandY());
        assertNull(cell.contentId());
        assertNotNull(occupied.cell(cell.id()).contentId());
        assertTrue(edit.redo());
        assertEquals(occupied.hierarchy(), edit.inspect().hierarchy());
    }

    @Test
    public void cleanLoadAcceptsAtomicEditAndKeepsCallerAwayFromAuthoritativeDto() {
        HudDocumentEditSession session = session(document("root"));
        assertFalse(session.isDirty());
        assertEquals(0, session.historySize());
        HudDocumentV1 leaked = session.document();
        leaked.root.id = "outside";
        assertEquals("root", session.document().root.id);

        resize(session, 320f);

        assertEquals(320f, session.document().root.actor.width, 0f);
        assertEquals(1, session.historySize());
        assertTrue(session.isDirty());
    }

    @Test
    public void invalidCandidateRetainsModelHistoryDirtyAndPreview() {
        HudDocumentEditSession session = session(document("root"));
        AtomicInteger previewInstalls = new AtomicInteger();
        session.bindActivePreview((asset, candidate, validation) -> previewInstalls.incrementAndGet());
        try {
            session.edit("Duplicate root", candidate -> {
                candidate.root.children.add(HudChild.direct(new HudNode("root", HudNodeKind.GROUP)));
                return candidate;
            });
            fail("Expected invalid candidate rejection");
        } catch (HudEditRejectedException expected) {
            assertTrue(expected.getMessage().contains("DUPLICATE_NODE_ID"));
        }
        assertEquals("root", session.document().root.id);
        assertEquals(0, session.historySize());
        assertFalse(session.isDirty());
        assertEquals(0, previewInstalls.get());
    }

    @Test
    public void retainedNestedEditsAndPreviewsCannotRewriteThePublishedTreeOrHistory() {
        var source = new HudDocumentV1(new HudNode("grid", HudNodeKind.TABLE));
        source.root.table = new HudTableLayout();
        source.root.table.columns = 1;
        var row = new HudTableRow();
        source.root.table.rows.add(row);
        var cell = new HudTableCell();
        row.cells.add(cell);
        cell.id = "slot";
        cell.constraints.uniformX = true;
        cell.constraints.padLeft = 1.25f;
        cell.content = new HudNode("choices", HudNodeKind.LIST);
        cell.content.list = new HudListData();
        cell.content.list.items.add("first");
        cell.content.list.selectedIndex = 0;
        var codec = new HudDocumentCodec();
        String initial = codec.write(source);
        var session = session(source);
        var retained = new AtomicReference<HudDocumentV1>();
        var preview = new AtomicReference<HudDocumentV1>();
        session.bindActivePreview((asset, candidate, validation) -> {
            assertEquals(codec.write(validation.validatedDocument().document()), codec.write(candidate));
            preview.set(candidate);
        });
        session.edit("Add choice", candidate -> {
            retained.set(candidate);
            candidate.root.table.rows.get(0).cells.get(0).content.list.items.add("second");
            return candidate;
        });
        assertEquals(initial, codec.write(source));
        cell.content.list.items.add("second");
        String expected = codec.write(source);
        assertEquals(expected, codec.write(retained.get()));
        retained.get().root.table.rows.get(0).cells.get(0).content.list.items.clear();
        assertEquals(expected, codec.write(preview.get()));
        preview.get().root.table.rows.get(0).cells.get(0).constraints.padLeft = 99f;
        assertEquals(1.25f, retained.get().root.table.rows.get(0).cells.get(0).constraints.padLeft, 0f);
        session.document().root.table.rows.clear();
        assertEquals(expected, codec.write(session.document()));
        assertTrue(session.undo());
        assertEquals(initial, codec.write(session.document()));
        assertTrue(session.redo());
        assertEquals(expected, codec.write(session.document()));
    }

    @Test
    public void unchangedSnapshotSkipsInstallationAndUndoDoesNotReviveAnOldProposal() {
        var session = session(HudLayoutAuthoring.newScreenDocument());
        var installs = new AtomicInteger();
        session.bindActivePreview((asset, candidate, validation) -> installs.incrementAndGet());
        session.edit("Unchanged", candidate -> candidate);
        assertEquals(0, installs.get());
        assertEquals(0, session.currentRevision());
        assertEquals(0, session.historySize());

        var edit = new HudPropertyEdit("root", false, java.util.List.of(HudPropertyEdit.VISIBLE.set(false)));
        var plan = session.properties("Hide", edit, null, 1, true, null, null);
        session.properties("Hide", edit, null, 1, false, plan, null);
        assertTrue(session.undo());
        assertThrows(HudEditRejectedException.class,
                () -> session.properties("Hide", edit, null, 1, false, plan, null));
        assertTrue(session.canRedo());
        assertEquals(2, installs.get());
        assertFalse(session.isDirty());
    }

    @Test
    public void dialogInWindowFieldIsRejectedBeforeInstallationAndKeepsRedo() {
        var session = session(document("root"));
        var installs = new AtomicInteger();
        session.bindActivePreview((asset, candidate, validation) -> installs.incrementAndGet());
        session.edit("Window", candidate -> {
            HudLayoutAuthoring.addChild(candidate, "root", HudNodeKind.WINDOW);
            candidate.root.children.get(0).node.window.title = "Settings";
            return candidate;
        });
        session.edit("Dialog", candidate -> {
            String id = HudLayoutAuthoring.addChild(candidate, "root", HudNodeKind.DIALOG);
            HudLayoutAuthoring.addDialogResultButton(candidate, id, HudNodeKind.TEXT_BUTTON);
            candidate.root.children.get(1).node.dialog.title = "Confirm";
            return candidate;
        });
        assertTrue(session.undo());
        session.markSaved();
        long revision = session.currentRevision();

        assertThrows(HudEditRejectedException.class, () -> session.edit("Wrong payload", candidate -> {
            candidate.root.children.get(0).node.window = new HudDialogData();
            return candidate;
        }));

        assertEquals(3, installs.get());
        assertEquals(revision, session.currentRevision());
        assertFalse(session.isDirty());
        assertEquals("Settings", session.document().root.children.get(0).node.window.title);
        assertTrue(session.canRedo());
        assertTrue(session.redo());
        var dialog = session.document().root.children.get(1).node.dialog;
        assertEquals("Confirm", dialog.title);
        assertEquals(1, dialog.resultButtons.size());
    }

    @Test
    public void publishedEditIsIndependentOfRetainedMutationAndPreviewInputs() {
        var session = session(document("root"));
        var mutation = new AtomicReference<HudDocumentV1>();
        var preview = new AtomicReference<HudDocumentV1>();
        var metadata = new AtomicReference<HudScreenAsset>();
        session.bindActivePreview((asset, candidate, validation) -> {
            metadata.set(asset);
            preview.set(candidate);
        });

        session.edit("Resize", candidate -> {
            mutation.set(candidate);
            candidate.root.actor.width = 80f;
            return candidate;
        });
        mutation.get().root.actor.width = 21f;
        preview.get().root.actor.width = 22f;
        metadata.get().documentId = "hud/other.json";

        assertEquals(80f, session.document().root.actor.width, 0f);
        assertEquals("hud/main.json", session.asset().documentId);
        assertEquals(1, session.publicationGeneration());
        assertTrue(session.undo());
        assertTrue(session.redo());
        assertEquals(80f, session.document().root.actor.width, 0f);
        assertEquals("hud/main.json", session.asset().documentId);
    }

    @Test
    public void rejectedPreviewCannotChangeMetadataOrConsumeRedo() {
        var session = session(document("root"));
        resize(session, 80f);
        assertTrue(session.undo());
        long generation = session.publicationGeneration();
        var notices = new AtomicInteger();
        session.addListener(notices::incrementAndGet);
        HudDocumentEditSession.ActivePreview reject = (asset, candidate, validation) -> {
            asset.documentId = "hud/other.json";
            candidate.root.actor.width = 11f;
            throw new IllegalStateException("Preview unavailable");
        };
        session.bindActivePreview(reject);

        assertThrows(HudEditRejectedException.class, () -> resize(session, 95f));

        assertEquals("hud/main.json", session.asset().documentId);
        assertEquals(0f, session.document().root.actor.width, 0f);
        assertEquals(generation, session.publicationGeneration());
        assertEquals(0, notices.get());
        assertFalse(session.isDirty());
        assertTrue(session.canRedo());
        session.unbindActivePreview(reject);
        assertTrue(session.redo());
        assertEquals(80f, session.document().root.actor.width, 0f);
    }

    @Test
    public void previewFailureRejectsWithoutPublishingOrAdvancingHistory() {
        HudDocumentEditSession session = session(document("root"));
        session.bindActivePreview((asset, candidate, validation) -> {
            throw new IllegalStateException("materialization failed");
        });
        try {
            resize(session, 100f);
            fail("Expected preview rejection");
        } catch (HudEditRejectedException expected) {
            assertTrue(expected.getMessage().contains("materialization failed"));
        }
        assertEquals(0f, session.document().root.actor.width, 0f);
        assertEquals(0, session.historySize());
        assertFalse(session.isDirty());
    }

    @Test
    public void undoRedoBranchingAndSavedRevisionHaveExactDirtySemantics() {
        HudDocumentEditSession session = session(document("root"));
        resize(session, 10f);
        assertTrue(session.isDirty());
        assertTrue(session.undo());
        assertFalse(session.isDirty());
        assertTrue(session.redo());
        assertTrue(session.isDirty());
        resize(session, 20f);
        session.markSaved();
        assertFalse(session.isDirty());
        assertTrue(session.undo());
        assertTrue(session.isDirty());
        assertTrue(session.redo());
        assertFalse(session.isDirty());
        assertTrue(session.undo());
        resize(session, 30f);
        assertFalse(session.canRedo());
        assertEquals(30f, session.document().root.actor.width, 0f);
        assertTrue(session.isDirty());
    }

    @Test
    public void skinChangeIsOneUndoableMetadataTransaction() {
        HudDocumentV1 document = document("root");
        HudNode label = new HudNode("label", HudNodeKind.LABEL);
        label.label = new HudLabelData();
        label.label.text = "Label";
        label.label.fontAssetId = 42;
        HudNode image = new HudNode("image", HudNodeKind.IMAGE);
        image.image = new games.pixscape.runtime.hud.document.HudImageData();
        image.image.source = games.pixscape.runtime.hud.document.HudImageSource.REGION;
        image.image.resourceName = "icon__a7";
        document.root.children.add(HudChild.direct(label));
        document.root.children.add(HudChild.direct(image));
        String authoredBefore = new games.pixscape.runtime.hud.document.HudDocumentCodec()
                .write(document);
        HudDocumentEditSession session = session(document);
        java.util.List<String> installed = new java.util.ArrayList<>();
        AtomicInteger publications = new AtomicInteger();
        session.bindActivePreview((asset, candidate, validation) -> installed.add(asset.skinId));
        session.addAuthoredPublicationListener(ignored -> publications.incrementAndGet());

        session.editSkin("Assign HUD Screen Skin", "orig/skins/7/game.json");

        assertEquals("orig/skins/7/game.json", session.asset().skinId);
        assertEquals("root", session.document().root.id);
        assertEquals(authoredBefore, new games.pixscape.runtime.hud.document.HudDocumentCodec()
                .write(session.document()));
        assertEquals(1, session.historySize());
        assertEquals(1, publications.get());
        assertTrue(session.isDirty());
        assertEquals(java.util.Arrays.asList("orig/skins/7/game.json"), installed);

        assertTrue(session.undo());
        assertNull(session.asset().skinId);
        assertFalse(session.isDirty());
        assertTrue(session.redo());
        assertEquals("orig/skins/7/game.json", session.asset().skinId);
        assertEquals(java.util.Arrays.asList("orig/skins/7/game.json", null,
                "orig/skins/7/game.json"), installed);
        assertEquals(3, publications.get());
    }

    @Test
    public void rejectedSkinPreviewKeepsMetadataHistoryAndDirtyState() {
        HudDocumentEditSession session = session(document("root"));
        session.bindActivePreview((asset, candidate, validation) -> {
            throw new HudEditRejectedException("Label style 'missing' is unavailable.");
        });

        HudEditRejectedException failure = assertThrows(HudEditRejectedException.class,
                () -> session.editSkin("Assign HUD Screen Skin", "orig/skins/8/bad.json"));

        assertTrue(failure.getMessage().contains("missing"));
        assertNull(session.asset().skinId);
        assertEquals(0, session.historySize());
        assertFalse(session.isDirty());
    }

    @Test
    public void documentChangeListenersObserveEditUndoAndRedoAfterEachPublication() {
        HudDocumentEditSession session = session(document("root"));
        AtomicInteger notifications = new AtomicInteger();
        session.addListener(notifications::incrementAndGet);

        resize(session, 10f);
        assertEquals(1, notifications.get());
        assertTrue(session.undo());
        assertEquals(2, notifications.get());
        assertTrue(session.redo());
        assertEquals(3, notifications.get());
    }

    @Test
    public void authoredPublicationListenersObserveOnlyEditUndoAndRedoAfterTheNewStateIsCurrent() {
        HudDocumentEditSession session = session(document("root"));
        AtomicInteger notifications = new AtomicInteger();
        session.addAuthoredPublicationListener(published -> {
            notifications.incrementAndGet();
            assertSame(session, published);
            assertEquals(notifications.get() % 2 == 1 ? 10f : 0f,
                    published.document().root.actor.width, 0f);
        });

        resize(session, 10f);
        session.markSaved();
        assertEquals(1, notifications.get());
        assertTrue(session.undo());
        assertEquals(2, notifications.get());
        assertTrue(session.redo());
        assertEquals(3, notifications.get());
    }

    @Test
    public void authoredPublicationListenerFailureCannotRollBackPublishedHistory() {
        HudDocumentEditSession session = session(document("root"));
        session.addAuthoredPublicationListener(ignored -> {
            throw new IllegalStateException("observer failed");
        });
        resize(session, 10f);
        assertEquals(1, session.historySize());
        assertEquals(10f, session.document().root.actor.width, 0f);
        assertTrue(session.isDirty());
    }

    @Test
    public void multipleSessionsKeepIndependentHistoryAndPreviewBindings() {
        HudDocumentEditSession first = session(document("first"));
        HudDocumentEditSession second = session(document("second"));
        AtomicInteger firstPreview = new AtomicInteger();
        first.bindActivePreview((asset, candidate, validation) -> firstPreview.incrementAndGet());
        resize(first, 11f);
        resize(second, 22f);
        assertEquals(1, firstPreview.get());
        assertTrue(first.undo());
        assertEquals(2, firstPreview.get());
        assertEquals(22f, second.document().root.actor.width, 0f);
        assertTrue(second.isDirty());
        assertFalse(first.isDirty());
    }

    @Test
    public void explicitResourceCatalogRejectsUnavailableRuntimeResourceBeforePreview() {
        HudDocumentEditSession session = session(document("root"));
        HudResourceCatalog none = new HudResourceCatalog() {
            @Override
            public boolean hasRegion(String name) {
                return false;
            }

            @Override
            public boolean hasDrawable(String name) {
                return false;
            }

            @Override
            public boolean hasLabelStyle(String name) {
                return false;
            }

            @Override
            public boolean hasTextButtonStyle(String name) {
                return false;
            }
        };
        try {
            session.edit("Add label", candidate -> {
                HudNode label = new HudNode("label", HudNodeKind.LABEL);
                label.label = new HudLabelData();
                label.label.text = "Status";
                label.label.styleName = "missing-style";
                candidate.root.children.add(HudChild.direct(label));
                return candidate;
            }, none);
            fail("Expected missing resource rejection");
        } catch (HudEditRejectedException expected) {
            assertTrue(expected.getMessage().contains("missing-style"));
        }
        assertTrue(session.document().root.children.isEmpty());
        assertFalse(session.isDirty());
        assertEquals(0, session.historySize());
    }

    private static HudDocumentEditSession session(HudDocumentV1 document) {
        HudScreenAsset asset = new HudScreenAsset();
        asset.documentId = "hud/main.json";
        return new HudDocumentEditSession(asset, document);
    }

    private static HudDocumentV1 document(String id) {
        return new HudDocumentV1(new HudNode(id, HudNodeKind.GROUP));
    }

    private static void resize(HudDocumentEditSession session, float width) {
        session.edit("Resize", candidate -> {
            candidate.root.actor.width = width;
            return candidate;
        });
    }
}
