package games.pixscape.studio.document;

import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.hud.document.HudChild;
import games.pixscape.runtime.hud.document.HudDocumentV1;
import games.pixscape.runtime.hud.document.HudNode;
import games.pixscape.runtime.hud.document.HudNodeKind;
import games.pixscape.studio.service.hud.HudEditRejectedException;
import org.junit.Test;

import static org.junit.Assert.*;

public class HudScreenEditorDocumentTest {
    @Test
    public void existingAssetWithoutDocumentIdIsRejectedWithoutMutation() {
        HudScreenAsset asset = new HudScreenAsset();

        try {
            new HudScreenEditorDocument("hud/main", "Main", asset,
                    new HudDocumentV1(new HudNode("root", HudNodeKind.GROUP)));
            fail("Expected a document ID validation failure.");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("documentId is required"));
        }

        assertNull(asset.documentId);
    }

    @Test
    public void selectedNodeIdSurvivesRebuildWhilePresentAndClearsWhenRemoved() {
        HudNode root = new HudNode("root", HudNodeKind.GROUP);
        root.children.add(HudChild.direct(new HudNode("child", HudNodeKind.GROUP)));
        HudScreenAsset asset = new HudScreenAsset();
        asset.documentId = "hud/main.json";
        HudScreenEditorDocument document = new HudScreenEditorDocument(
                "hud/main", "Main", asset, new HudDocumentV1(root));
        document.setSelectedNodeId("child");

        document.editSession().edit("Resize root", candidate -> {
            candidate.root.actor.width = 10f;
            return candidate;
        });
        assertEquals("child", document.selectedNodeId());

        document.editSession().edit("Remove child", candidate -> {
            candidate.root.children.clear();
            return candidate;
        });
        assertNull(document.selectedNodeId());
    }

    @Test
    public void detachedSelectionUsesOnlyTheCurrentPublicationOfItsOwnTab() {
        var first = tabWithChild("first");
        var second = tabWithChild("second");
        first.setSelectedNodeId("child");
        second.setSelectedNodeId("child");
        first.document().root.children.clear();
        first.editSession().markSaved();
        assertEquals("child", first.selectedNodeId());

        first.editSession().edit("Remove child", candidate -> {
            candidate.root.children.clear();
            return candidate;
        });
        first.setSelectedNodeId("child");
        assertNull(first.selectedNodeId());
        assertEquals("child", second.selectedNodeId());

        assertTrue(first.editSession().undo());
        assertNull(first.selectedNodeId());
        first.setSelectedNodeId("child");
        assertEquals("child", first.selectedNodeId());
        assertTrue(first.editSession().redo());
        assertNull(first.selectedNodeId());
        assertEquals("child", second.selectedNodeId());
    }

    @Test
    public void selectionCannotReadAnInstallingOrRejectedCandidate() {
        var tab = tabWithChild("first");
        tab.setSelectedNodeId("child");
        tab.editSession().bindActivePreview((asset, candidate, validation) -> {
            assertThrows(IllegalStateException.class, () -> tab.setSelectedNodeId("child"));
            throw new IllegalStateException("Preview unavailable");
        });

        assertThrows(HudEditRejectedException.class, () -> tab.editSession().edit("Remove child", candidate -> {
            candidate.root.children.clear();
            return candidate;
        }));

        assertEquals("child", tab.selectedNodeId());
        assertEquals(0, tab.editSession().historySize());
        tab.setSelectedNodeId("missing");
        assertNull(tab.selectedNodeId());
        tab.setSelectedNodeId("child");
        assertEquals("child", tab.selectedNodeId());
    }

    private static HudScreenEditorDocument tabWithChild(String name) {
        HudNode root = new HudNode("root", HudNodeKind.GROUP);
        root.children.add(HudChild.direct(new HudNode("child", HudNodeKind.GROUP)));
        HudScreenAsset asset = new HudScreenAsset();
        asset.documentId = "hud/" + name + ".json";
        return new HudScreenEditorDocument("hud/" + name, name, asset, new HudDocumentV1(root));
    }

    @Test
    public void rootHistoryAndSelectionRemainIsolatedPerHudDocument() {
        HudScreenAsset firstAsset = new HudScreenAsset();
        firstAsset.documentId = "hud/first.json";
        HudScreenAsset secondAsset = new HudScreenAsset();
        secondAsset.documentId = "hud/second.json";
        HudScreenEditorDocument first = new HudScreenEditorDocument(
                "hud/first", "First", firstAsset, new HudDocumentV1(new HudNode("root", HudNodeKind.GROUP)));
        HudScreenEditorDocument second = new HudScreenEditorDocument(
                "hud/second", "Second", secondAsset, new HudDocumentV1(new HudNode("root", HudNodeKind.GROUP)));

        first.editSession().edit("Resize root", candidate -> {
            candidate.root.actor.width = 10f;
            return candidate;
        });
        first.setSelectedNodeId("root");

        assertEquals("root", first.document().root.id);
        assertEquals("root", first.selectedNodeId());
        assertTrue(first.isDirty());
        assertEquals("root", second.document().root.id);
        assertNull(second.selectedNodeId());
        assertFalse(second.isDirty());
        assertEquals(0, second.editSession().historySize());
    }
}
