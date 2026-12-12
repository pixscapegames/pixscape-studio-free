package games.pixscape.studio.document;

import com.artemis.World;
import com.badlogic.gdx.files.FileHandle;
import games.pixscape.runtime.component.RenderMaterialComponent;
import games.pixscape.runtime.component.SurfaceLightingComponent;
import games.pixscape.runtime.component.TextureRegionComponent;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.history.commands.EditLightingCommand;
import games.pixscape.studio.history.commands.EditLightingSurfaceCommand;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class EditorDocumentManagerTest {
    @Test
    public void sceneAndDistinctHudDocumentsHaveStableOrderAndDuplicateOpenActivates() {
        EditorDocumentManager manager = new EditorDocumentManager();
        SceneEditorDocument scene = manager.registerMaterializedScene("scene0", "World", context());
        HudScreenEditorDocument first = manager.openHudScreen("hud/main", "main");
        HudScreenEditorDocument second = manager.openHudScreen("hud/pause", "pause");

        assertEquals(List.of(scene, first, second), manager.documents());
        assertSame(second, manager.activeDocument());

        HudScreenEditorDocument reopened = manager.openHudScreen("hud/main", "ignored title");
        assertSame(first, reopened);
        assertSame(first, manager.activeDocument());
        assertEquals(3, manager.documents().size());
    }

    @Test
    public void closingDocumentsUsesRecentFallbackAndCleanSceneDisposesItsContext() {
        EditorDocumentManager manager = new EditorDocumentManager();
        SceneEditorDocument scene = manager.registerMaterializedScene("scene0", "World", context());
        HudScreenEditorDocument first = manager.openHudScreen("hud/main", "main");
        HudScreenEditorDocument second = manager.openHudScreen("hud/pause", "pause");
        manager.activate(first.key());
        manager.activate(second.key());

        assertTrue(manager.requestClose(second.key()));
        assertSame(first, manager.activeDocument());
        assertNull(manager.find(second.key()));
        assertTrue(manager.requestClose(scene.key()));
        assertTrue(scene.context().isDisposed());
        assertSame(first, manager.activeDocument());
    }

    @Test
    public void multipleSceneDocumentsKeepDistinctLiveContextsAndReopenActivatesExisting() {
        EditorDocumentManager manager = new EditorDocumentManager();
        SceneEditorContext firstContext = context("scene0");
        SceneEditorContext secondContext = context("scene1");
        SceneEditorDocument oldScene = manager.openScene("scene0", "First", firstContext);
        HudScreenEditorDocument hud = manager.openHudScreen("hud/main", "main");

        SceneEditorDocument newScene = manager.openScene("scene1", "Second", secondContext);

        assertSame(oldScene, manager.find(oldScene.key()));
        assertEquals(List.of(oldScene, hud, newScene), manager.documents());
        assertSame(newScene, manager.activeDocument());
        assertNotSame(firstContext, secondContext);
        assertEquals(2, manager.documents().stream()
                .filter(document -> document.type() == EditorDocumentType.SCENE).count());

        assertSame(oldScene, manager.openScene("scene0", "First", firstContext));
        assertSame(oldScene, manager.activeDocument());
        assertEquals(3, manager.documents().size());
    }

    @Test
    public void listenerOrderingIsOpenThenActivateAndCloseThenFallbackActivate() {
        EditorDocumentManager manager = new EditorDocumentManager();
        List<String> events = new ArrayList<>();
        manager.addListener(new EditorDocumentManager.Listener() {
            @Override
            public void documentOpened(OpenEditorDocument document) {
                events.add("open:" + document.key().domainId());
            }

            @Override
            public void documentActivated(OpenEditorDocument previous, OpenEditorDocument current) {
                events.add("active:" + (current == null ? "none" : current.key().domainId()));
            }

            @Override
            public void documentClosed(OpenEditorDocument document) {
                events.add("close:" + document.key().domainId());
            }
        });

        manager.registerMaterializedScene("scene0", "World", context());
        HudScreenEditorDocument hud = manager.openHudScreen("hud/main", "main");
        manager.requestClose(hud.key());

        assertEquals(List.of("open:scene0", "active:scene0", "open:hud/main", "active:hud/main",
                "active:scene0", "close:hud/main"), events);
    }

    @Test
    public void dirtySceneCloseWaitsForSaveDiscardOrCancelDecision() {
        EditorDocumentManager manager = new EditorDocumentManager();
        SceneEditorContext context = context();
        context.markExplicitSaveRequired();
        SceneEditorDocument scene = manager.openScene("scene0", "World", context);
        AtomicReference<SceneEditorDocument> pending = new AtomicReference<>();
        manager.setDirtySceneCloseHandler(pending::set);

        assertFalse(manager.requestClose(scene.key()));
        assertSame(scene, pending.get());
        assertSame(scene, manager.find(scene.key()));
        assertFalse(context.isDisposed());

        // CANCEL is represented by doing nothing; DISCARD/SAVE authorize closeNow.
        assertTrue(manager.closeNow(scene.key()));
        assertNull(manager.find(scene.key()));
        assertTrue(context.isDisposed());
    }

    @Test
    public void dirtyHudCloseTargetsExactDocumentAndWaitsForDecision() {
        EditorDocumentManager manager = new EditorDocumentManager();
        HudScreenEditorDocument first = manager.openHudScreen("hud/first", "First");
        HudScreenEditorDocument second = manager.openHudScreen("hud/second", "Second");
        first.editSession().edit("Resize root", candidate -> {
            candidate.root.actor.width = 1f;
            return candidate;
        });
        AtomicReference<HudScreenEditorDocument> pending = new AtomicReference<>();
        manager.setDirtyHudCloseHandler(pending::set);
        assertFalse(manager.requestClose(first.key()));
        assertSame(first, pending.get());
        assertSame(first, manager.find(first.key()));
        assertSame(second, manager.activeDocument());
        assertTrue(manager.closeNow(first.key()));
        assertNull(manager.find(first.key()));
        assertSame(second, manager.activeDocument());
    }

    @Test
    public void dirtyHudSaveFailureOrCancelLeavesDocumentAndHistoryAlive() {
        EditorDocumentManager manager = new EditorDocumentManager();
        HudScreenEditorDocument hud = manager.openHudScreen("hud/main", "HUD");
        hud.editSession().edit("Resize root", candidate -> {
            candidate.root.actor.width = 1f;
            return candidate;
        });
        AtomicReference<HudScreenEditorDocument> pending = new AtomicReference<>();
        manager.setDirtyHudCloseHandler(pending::set);

        assertFalse(manager.requestClose(hud.key()));
        assertSame(hud, pending.get());
        // A failed save and Cancel both deliberately omit closeNow.
        assertSame(hud, manager.find(hud.key()));
        assertTrue(hud.isDirty());
        assertTrue(hud.editSession().canUndo());
    }

    @Test
    public void returningToSavedHistoryDoesNotClearAnExplicitSaveRequest() {
        SceneEditorContext scene = context();
        try {
            int id = addSprite(scene);
            var history = scene.historyManager();
            history.execute(new EditLightingSurfaceCommand(scene.world(), history.historyIds(), id,
                    SurfaceLightingComponent.Surface.GROUND));
            scene.markExplicitSaveRequired();
            history.undo();
            assertFalse(history.isDirty());
            assertTrue(scene.isDirty());
            scene.markSaved();
            assertFalse(scene.isDirty());
        } finally {
            scene.dispose();
        }
    }

    @Test
    public void divergentLightingEditsRequireSavingOnlyTheAffectedDocument() {
        EditorDocumentManager manager = new EditorDocumentManager();
        SceneEditorContext scene = context();
        SceneEditorContext asset = new SceneEditorContext(null, new StudioEditingModeService(), EditorDocumentType.GAME_OBJECT);
        int image = addSprite(scene);
        int root = addSprite(asset);
        var sceneTab = manager.openScene("scene0", "Scene", scene);
        var assetTab = manager.openGameObject(new GameObjectEditorDocument("enemy", "Enemy",
                new FileHandle("build/test-gameobjects/enemy.gameobject"), asset, root));
        try {
            var commands = asset.historyManager();
            commands.execute(new EditLightingSurfaceCommand(asset.world(), commands.historyIds(), root,
                    SurfaceLightingComponent.Surface.GROUND));
            asset.markSaved();
            commands.undo();
            commands.execute(new EditLightingCommand(asset.world(), commands.historyIds(), root,
                    EditLightingCommand.Property.CAST, 1));
            assertTrue(asset.world().getMapper(SurfaceLightingComponent.class).get(root).shadowCaster);
            assertTrue(assetTab.isDirty());
            assertFalse(sceneTab.isDirty());

            manager.activate(sceneTab.key());
            scene.selectionService().selectOnly(image);
            var history = scene.historyManager();
            history.execute(new EditLightingSurfaceCommand(scene.world(), history.historyIds(), image,
                    SurfaceLightingComponent.Surface.GROUND));
            history.execute(new EditLightingCommand(scene.world(), history.historyIds(), image,
                    EditLightingCommand.Property.ALTITUDE, 4));
            scene.markSaved();
            assertFalse(sceneTab.isDirty());
            assertTrue(assetTab.isDirty());
            history.undo();
            history.execute(new EditLightingCommand(scene.world(), history.historyIds(), image,
                    EditLightingCommand.Property.ALTITUDE, -2.5f));
            scene.selectionService().clearSelection();
            assertTrue(sceneTab.isDirty());
            assertEquals(-2.5f, scene.world().getMapper(SurfaceLightingComponent.class).get(image).altitude, 0);

            AtomicReference<GameObjectEditorDocument> pending = new AtomicReference<>();
            manager.setDirtyGameObjectCloseHandler(pending::set);
            assertFalse(manager.requestClose(assetTab.key()));
            assertSame(assetTab, pending.get());
            asset.markSaved();
            assertTrue(manager.requestClose(assetTab.key()));
            assertTrue(asset.isDisposed());
            assertSame(sceneTab, manager.activeDocument());
            assertTrue(sceneTab.isDirty());
            assertFalse(manager.requestClose(sceneTab.key()));
            scene.markSaved();
            assertTrue(manager.requestClose(sceneTab.key()));
        } finally {
            manager.clearForTeardown();
        }
    }

    private static int addSprite(SceneEditorContext context) {
        World world = new World();
        context.initializeWorld(world, new TiledAllocatorService(), new SceneMeta());
        int id = world.create();
        world.getMapper(EntityMetaComponent.class).create(id).kind = EntityKind.SPRITE;
        world.getMapper(RenderMaterialComponent.class).create(id);
        world.getMapper(TextureRegionComponent.class).create(id);
        world.process();
        return id;
    }

    @Test
    public void gameObjectDocumentsUseAssetIdentityAndDiscardOnlyTheirIsolatedContext() {
        EditorDocumentManager manager = new EditorDocumentManager();
        SceneEditorContext firstContext = context("game-object-first");
        GameObjectEditorDocument first = gameObject("enemy", firstContext);
        assertSame(first, manager.openGameObject(first));

        GameObjectEditorDocument duplicate = gameObject("gameobjects/enemy.gameobject",
                context("game-object-duplicate"));
        assertSame(first, manager.openGameObject(duplicate));
        assertTrue(duplicate.context().isDisposed());
        assertEquals(1, manager.documents().size());

        firstContext.markExplicitSaveRequired();
        AtomicReference<GameObjectEditorDocument> pending = new AtomicReference<>();
        manager.setDirtyGameObjectCloseHandler(pending::set);
        assertFalse(manager.requestClose(first.key()));
        assertSame(first, pending.get());
        assertFalse(firstContext.isDisposed());

        assertTrue(manager.closeNow(first.key()));
        assertTrue(firstContext.isDisposed());
    }

    @Test
    public void teardownClearsAndDisposesWithoutActivationOrUiCallbacks() {
        EditorDocumentManager manager = new EditorDocumentManager();
        List<String> events = new ArrayList<>();
        manager.addListener(new EditorDocumentManager.Listener() {
            @Override
            public void documentActivated(OpenEditorDocument previous, OpenEditorDocument current) {
                events.add("activate");
            }

            @Override
            public void documentClosed(OpenEditorDocument document) {
                events.add("close");
            }
        });
        SceneEditorContext first = context("scene0");
        SceneEditorContext second = context("scene1");
        manager.openScene("scene0", "First", first);
        manager.openScene("scene1", "Second", second);
        manager.openHudScreen("hud/main", "HUD");
        int eventsBeforeTeardown = events.size();

        manager.clearForTeardown();

        assertTrue(manager.documents().isEmpty());
        assertNull(manager.activeDocument());
        assertNull(manager.activeKey());
        assertEquals(eventsBeforeTeardown, events.size());
        assertTrue(first.isDisposed());
        assertTrue(second.isDisposed());
        assertEquals(1, first.disposeCount());
        assertEquals(1, second.disposeCount());

        manager.clearForTeardown();
        assertEquals(1, first.disposeCount());
        assertEquals(1, second.disposeCount());
    }

    private static SceneEditorContext context() {
        return context("scene0");
    }

    @Test
    public void ownershipIncludesGameObjectsAndEndsAtClose() {
        EditorDocumentManager manager = new EditorDocumentManager();
        SceneEditorContext assetContext = context(null);
        GameObjectEditorDocument asset = manager.openGameObject(gameObject("asset", assetContext));
        SceneEditorContext temporary = context(null);
        assertTrue(manager.ownsContext(assetContext));
        assertFalse(manager.ownsContext(temporary));
        assertSame(asset, manager.openGameObject(asset));
        assertFalse(assetContext.isDisposed());
        manager.closeNow(asset.key());
        assertFalse(manager.ownsContext(assetContext));
        assertEquals(1, assetContext.disposeCount());
        temporary.dispose();
    }

    @Test
    public void failedActivationCompensatesPartialObserversWithoutReplayingThem() {
        EditorDocumentManager manager = new EditorDocumentManager();
        var first = manager.openHudScreen("first", "First");
        var second = manager.openHudScreen("second", "Second");
        manager.activate(first.key());
        AtomicReference<OpenEditorDocument> canvas = new AtomicReference<>(first);
        AtomicReference<OpenEditorDocument> tab = new AtomicReference<>(first);
        int[] failures = {0};
        manager.addListener(new EditorDocumentManager.Listener() {
            @Override
            public void documentActivated(OpenEditorDocument previous, OpenEditorDocument current) {
                canvas.set(current);
            }

            @Override
            public void activationFailed(OpenEditorDocument previous, OpenEditorDocument attempted) {
                canvas.set(previous);
            }
        });
        manager.addListener(new EditorDocumentManager.Listener() {
            @Override
            public void documentActivated(OpenEditorDocument previous, OpenEditorDocument current) {
                tab.set(current);
                failures[0]++;
                throw new IllegalStateException("Inspector failed after changing state");
            }

            @Override
            public void activationFailed(OpenEditorDocument previous, OpenEditorDocument attempted) {
                tab.set(previous);
            }
        });
        assertThrows(IllegalStateException.class, () -> manager.activate(second.key()));
        assertSame(first, manager.activeDocument());
        assertSame(first, canvas.get());
        assertSame(first, tab.get());
        assertEquals(1, failures[0]);
        manager.clearForTeardown();
    }

    @Test
    public void failedOpeningRemovesRegistrationAndReleasesOnlyTheCandidate() {
        EditorDocumentManager manager = new EditorDocumentManager();
        var first = manager.openGameObject(gameObject("first", context(null)));
        var candidate = gameObject("failed", context(null));
        manager.addListener(new EditorDocumentManager.Listener() {
            @Override
            public void documentActivated(OpenEditorDocument previous, OpenEditorDocument current) {
                throw new IllegalStateException("Activation failure");
            }
        });
        assertThrows(IllegalStateException.class, () -> manager.openGameObject(candidate));
        assertSame(first, manager.activeDocument());
        assertEquals(List.of(first), manager.documents());
        assertTrue(candidate.isClosed());
        assertEquals(1, candidate.context().disposeCount());
        assertFalse(first.context().isDisposed());
        manager.clearForTeardown();
    }

    @Test
    public void failedOpenedNotificationRemovesPartialRegistration() {
        EditorDocumentManager manager = new EditorDocumentManager();
        var candidate = gameObject("failed", context(null));
        int[] closed = {0};
        manager.addListener(new EditorDocumentManager.Listener() {
            @Override
            public void documentOpened(OpenEditorDocument document) {
                throw new IllegalStateException("Tab creation failure");
            }

            @Override
            public void documentClosed(OpenEditorDocument document) {
                closed[0]++;
            }
        });
        assertThrows(IllegalStateException.class, () -> manager.openGameObject(candidate));
        assertNull(manager.activeDocument());
        assertTrue(manager.documents().isEmpty());
        assertTrue(candidate.isClosed());
        assertEquals(1, closed[0]);
    }

    @Test
    public void rejectedCloseFallbackPreservesTheActiveDocumentAndItsWorld() {
        EditorDocumentManager manager = new EditorDocumentManager();
        manager.openGameObject(gameObject("first", context(null)));
        var second = manager.openGameObject(gameObject("second", context(null)));
        manager.addListener(new EditorDocumentManager.Listener() {
            @Override
            public void validateActivation(OpenEditorDocument current) {
                throw new IllegalStateException("Fallback cannot activate");
            }
        });
        assertThrows(IllegalStateException.class, () -> manager.closeNow(second.key()));
        assertSame(second, manager.activeDocument());
        assertSame(second, manager.find(second.key()));
        assertFalse(second.context().isDisposed());
        manager.clearForTeardown();
    }

    private static SceneEditorContext context(String identity) {
        return new SceneEditorContext(identity, new StudioEditingModeService());
    }

    private static GameObjectEditorDocument gameObject(String assetId, SceneEditorContext context) {
        FileHandle file = new FileHandle("build/test-gameobjects/enemy.gameobject");
        return new GameObjectEditorDocument(assetId, "enemy", file, context, 1);
    }
}
