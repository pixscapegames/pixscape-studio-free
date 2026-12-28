package games.pixscape.studio.service.hud;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class SceneHudAssociationServiceTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();
    private ProjectConfig previous;

    @After
    public void restoreConfiguration() {
        if (previous != null) ProjectConfig.setInstance(previous);
    }

    @Test
    public void lastAccessCheckPrecedesHistoryAndPreservesRedo() throws Exception {
        Fixture f = fixture();
        var history = f.sceneA.context().historyManager();
        assertTrue(f.service.associate(f.sceneA, "hud/a"));
        history.undo();
        var plan = f.service.prepare(f.sceneA, "hud/b");
        long revision = history.getMutationRevision();
        assertThrows(IllegalStateException.class, () -> f.service.apply(plan, () -> {
            throw new IllegalStateException("Access revoked");
        }));
        assertEquals(revision, history.getMutationRevision());
        assertNull(f.metaA().defaultHudScreenId);
        assertEquals(2, f.invalidations.size());
        history.redo();
        assertEquals("hud/a", f.metaA().defaultHudScreenId);
    }

    @Test
    public void associationReplacementRemovalAndHistoryStayBoundToOwningScene()
            throws Exception {
        Fixture f = fixture();
        f.configuration.setCurrentSceneByName("Scene B");

        assertTrue(f.service.associate(f.sceneA, "hud\\a"));
        assertEquals("hud/a", f.metaA().defaultHudScreenId);
        assertTrue(f.sceneA.isDirty());
        assertEquals(List.of("scene1"), f.invalidations);

        f.sceneA.context().markSaved();
        int cursor = f.sceneA.context().historyManager().getCursor();
        assertFalse(f.service.associate(f.sceneA, "hud/a"));
        assertEquals(cursor, f.sceneA.context().historyManager().getCursor());
        assertFalse(f.sceneA.isDirty());
        assertEquals(1, f.invalidations.size());

        assertTrue(f.service.associate(f.sceneA, "hud/b"));
        assertEquals("hud/b", f.metaA().defaultHudScreenId);
        f.sceneA.context().historyManager().undo();
        assertEquals("hud/a", f.metaA().defaultHudScreenId);
        f.sceneA.context().historyManager().redo();
        assertEquals("hud/b", f.metaA().defaultHudScreenId);

        assertTrue(f.service.remove(f.sceneA));
        assertNull(f.metaA().defaultHudScreenId);
        f.sceneA.context().historyManager().undo();
        assertEquals("hud/b", f.metaA().defaultHudScreenId);
        f.sceneA.context().historyManager().redo();
        assertNull(f.metaA().defaultHudScreenId);
        assertNull(f.metaB().defaultHudScreenId);
        assertEquals(7, f.invalidations.size());
        assertTrue(f.invalidations.stream().allMatch("scene1"::equals));
        assertEquals(7, f.notifications.size());
        assertEquals("scene1=null", f.notifications.get(f.notifications.size() - 1));
    }

    @Test
    public void invalidReferenceIsRejectedAndPersistedAssociationReloads() throws Exception {
        Fixture f = fixture();

        assertFalse(f.service.associate(f.sceneA, "hud/missing"));
        assertNull(f.metaA().defaultHudScreenId);
        assertEquals(0, f.sceneA.context().historyManager().getCursor());
        assertTrue(f.service.associate(f.sceneA, "hud/a"));

        FileHandle projectFile = f.root.child("project.json");
        ProjectConfig.ProjectIO.saveProject(f.configuration, projectFile);
        ProjectConfig reloaded = ProjectConfig.ProjectIO.loadProject(projectFile);
        assertEquals("hud/a", reloaded.getSceneMeta("Scene A").defaultHudScreenId);
    }

    @Test
    public void preparedDropIsDetachedAndCannotOverwriteAChangedSource() throws Exception {
        Fixture f = fixture();
        var plan = f.service.prepare(f.sceneA, "hud\\a");
        assertNull(plan.change().before());
        assertEquals("hud/a", plan.change().after());
        assertFalse(f.sceneA.isDirty());
        f.metaA().defaultHudScreenId = "hud/missing";
        assertNull(f.service.apply(plan));
        assertEquals(0, f.sceneA.context().historyManager().getCursor());
        assertTrue(f.notifications.isEmpty());
    }

    @Test
    public void latePresentationFailuresPreserveEachTransitionAndExactRawValue() throws Exception {
        Fixture f = fixture();
        var history = f.sceneA.context().historyManager();
        var service = new SceneHudAssociationService(() -> f.root, () -> f.configuration,
                new HudDocumentPersistenceService(), tag -> {
                    f.invalidations.add(tag);
                    throw new IllegalStateException("Refresh unavailable");
                }, (tag, id) -> {
                    f.notifications.add(tag);
                    throw new IllegalStateException("Observer unavailable");
                });
        f.metaA().defaultHudScreenId = "hud\\missing";
        assertTrue(service.remove(f.sceneA));
        var entry = history.undoHead();
        for (int i = 0; i < 3; i++) {
            history.undo();
            assertEquals("hud\\missing", f.metaA().defaultHudScreenId);
            assertFalse(f.sceneA.isDirty());
            history.redo();
            assertNull(f.metaA().defaultHudScreenId);
            assertSame(entry, history.undoHead());
        }
        assertEquals(7, history.getMutationRevision());
        assertEquals(7, f.notifications.size());
        assertEquals(f.notifications, f.invalidations);
    }

    @Test
    public void undoRefusesAnUnexpectedAssociationWithoutMovingTheCursor() throws Exception {
        Fixture f = fixture();
        var history = f.sceneA.context().historyManager();
        assertTrue(f.service.associate(f.sceneA, "hud/a"));
        f.metaA().defaultHudScreenId = "hud/b";
        history.undo();
        assertEquals("hud/b", f.metaA().defaultHudScreenId);
        assertEquals(1, history.getMutationRevision());
        assertTrue(history.canUndo());
        assertEquals(1, f.notifications.size());
    }

    @Test
    public void descriptorAndOpenPublicationDoNotRequireAValidClosedDocument() throws Exception {
        Fixture f = fixture();
        var saved = new HudDocumentPersistenceService().load(f.root, "hud/a");
        var open = new games.pixscape.studio.document.HudScreenEditorDocument(
                "hud/a", "A", saved.asset(), saved.document());
        var directory = f.root.file().toPath();
        f.root.child(saved.asset().documentId).writeString("{}", false);
        assertTrue(f.service.canAssociate(f.sceneA, "a"));
        var closed = SceneHudSource.capture(directory, "a", null);
        assertThrows(RuntimeException.class, () -> closed.verify(() -> {}));
        var proof = SceneHudSource.capture(directory, "a", open).verify(() -> {});
        var plan = f.service.prepareVerified(f.sceneA, proof);
        assertNotNull(f.service.apply(plan));
        assertEquals("hud/a", f.metaA().defaultHudScreenId);
        assertFalse(open.isDirty());
    }

    @Test
    public void proofChecksContentEvenWhenFileMetadataIsPreserved() throws Exception {
        Fixture f = fixture();
        var directory = f.root.file().toPath();
        var source = SceneHudSource.capture(directory, "a", null);
        var proof = source.verify(() -> {});
        var descriptor = f.root.child("hud/a.hudscreen");
        var path = descriptor.file().toPath();
        var time = java.nio.file.Files.getLastModifiedTime(path);
        String previous = descriptor.readString("UTF-8");
        String changed = previous.replaceFirst("\\s", " ");
        if (previous.equals(changed)) {
            changed = previous.replaceFirst("\\s", "\t");
        }
        assertNotEquals(previous, changed);
        descriptor.writeString(changed, false, "UTF-8");
        java.nio.file.Files.setLastModifiedTime(path, time);
        assertNotEquals(proof, source.verify(() -> {}));
    }

    @Test
    public void verifiedDocumentRemainsDetachedAfterDiskReplacement() throws Exception {
        Fixture f = fixture();
        var source = SceneHudSource.capture(f.root.file().toPath(), "a", null);
        var verified = source.verified(() -> {});
        assertEquals(source.verify(() -> {}), verified.proof());
        var loaded = verified.loaded();
        f.root.child(loaded.asset().documentId).writeString("{}", false);
        assertFalse(verified.proof().current());
        assertThrows(games.pixscape.runtime.hud.document.HudDocumentLoadException.class,
                () -> source.verified(() -> {}));
        assertEquals("cell-1", loaded.document().root.table.rows.getFirst().cells.getFirst().id);
    }

    private Fixture fixture() throws Exception {
        previous = ProjectConfig.getInstance();
        ProjectConfig configuration = new ProjectConfig();
        configuration.projectTitle = "HUD association";
        configuration.projectFileName = "project";
        configuration.exportRootPathDir = "build/export";
        configuration.createSceneMeta("Scene A");
        configuration.createSceneMeta("Scene B");
        ProjectConfig.setInstance(configuration);

        FileHandle root = new FileHandle(temporary.newFolder());
        HudScreenAssetAuthoringService authoring = new HudScreenAssetAuthoringService();
        authoring.create(root, "a");
        authoring.create(root, "b");

        SceneEditorContext contextA = new SceneEditorContext(
                "scene1", new StudioEditingModeService());
        SceneEditorContext contextB = new SceneEditorContext(
                "scene2", new StudioEditingModeService());
        SceneEditorDocument sceneA = new SceneEditorDocument("scene1", "Scene A", contextA);
        SceneEditorDocument sceneB = new SceneEditorDocument("scene2", "Scene B", contextB);
        ArrayList<String> invalidations = new ArrayList<>();
        ArrayList<String> notifications = new ArrayList<>();
        SceneHudAssociationService service = new SceneHudAssociationService(
                () -> root, () -> configuration, new HudDocumentPersistenceService(),
                invalidations::add,
                (sceneTag, screenId) -> notifications.add(sceneTag + "=" + screenId));
        return new Fixture(root, configuration, sceneA, sceneB, service,
                invalidations, notifications);
    }

    private record Fixture(FileHandle root, ProjectConfig configuration,
                           SceneEditorDocument sceneA, SceneEditorDocument sceneB,
                           SceneHudAssociationService service,
                           ArrayList<String> invalidations,
                           ArrayList<String> notifications) {
        private games.pixscape.studio.configuration.SceneMeta metaA() {
            return configuration.getSceneMeta("Scene A");
        }

        private games.pixscape.studio.configuration.SceneMeta metaB() {
            return configuration.getSceneMeta("Scene B");
        }
    }
}
