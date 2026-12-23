package games.pixscape.studio.service.entitygraph;

import com.artemis.Aspect;
import com.artemis.ComponentMapper;
import com.artemis.World;
import com.artemis.WorldConfigurationBuilder;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.hierarchy.WorldTransformState;
import games.pixscape.runtime.property.PropertySet;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.initializer.GenericEntityInitializer;
import org.junit.Test;

import static org.junit.Assert.*;

public class EntityGraphGameObjectInstantiationTest {
    @Test
    public void destinationConversionIsPrivateAndUndoRedoKeepTheClipboardIndependent() {
        Fixture f = new Fixture();
        try {
            int owner = f.root(98, -1, 30, 0, 0, 1, 0, 0, 1, "");
            int root = f.root(100, -1, 10, 0, 0, 1, 0, 0, 0, "");
            int child = f.member(200, 100, 4, 0, 0, 1, 0, 0, 1);
            var layer = f.world.getMapper(LayerComponent.class).create(f.world.create());
            layer.layerIndex = 0;
            layer.spatialEnabled = true;
            f.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).create(owner);
            f.world.getMapper(games.pixscape.studio.component.EntityMetaComponent.class).create(child).kind =
                    games.pixscape.studio.model.EntityKind.SPRITE;
            f.world.getMapper(TextureRegionComponent.class).create(child);
            f.world.getMapper(RenderMaterialComponent.class).create(child);
            var surfaces = f.world.getMapper(SurfaceLightingComponent.class);
            var light = surfaces.create(child);
            light.surface = SurfaceLightingComponent.Surface.GROUND;
            light.altitude = 81;
            f.process();
            f.identityRegistry.rebuild();
            var source = f.capture(root);
            int count = f.activeEntityCount();
            int next = f.sceneMeta.nextEntityStableId;
            var stale = f.instantiator.preparePasteInto(source, owner, 5, 0);
            assertEquals(1, stale.visuals().size());
            assertEquals(next, f.sceneMeta.nextEntityStableId);
            assertEquals(count, f.activeEntityCount());
            f.transforms.get(owner).x++;
            assertThrows(IllegalArgumentException.class, () -> stale.accept().get());
            assertEquals(next, f.sceneMeta.nextEntityStableId);
            assertFalse(f.history.canUndo());
            f.transforms.get(owner).x--;
            int[] initialized = {0};
            var failing = new EntityGraphInstantiationService(f.world, f.history, f.identityRegistry,
                    null, () -> true, entity -> {
                        if (++initialized[0] == 2) throw new IllegalStateException("Injected child failure");
                    });
            var interrupted = failing.preparePasteInto(source, owner, 5, 0);
            assertThrows(IllegalStateException.class, () -> interrupted.accept().get());
            f.process();
            assertEquals(2, initialized[0]);
            assertEquals(count, f.activeEntityCount());
            assertEquals(-1, f.identityRegistry.findByStableId(next));
            assertFalse(f.history.isDirty());
            assertEquals(SurfaceLightingComponent.Surface.GROUND, surfaces.get(child).surface);
            var intent = f.instantiator.preparePasteInto(source, owner, 5, 0);
            var placed = intent.accept().get();
            f.process();
            assertEquals(count + 2, f.activeEntityCount());
            assertEquals(98, f.members.get(placed.createdRootIds().first()).parentStableId);
            assertEquals(-15, f.transforms.get(placed.createdRootIds().first()).x, .001f);
            int created = placed.sourceToCreated().get(child, -1);
            assertEquals(SurfaceLightingComponent.Surface.SPRITE, surfaces.get(created).surface);
            assertEquals(81, surfaces.get(created).altitude, 0);
            assertEquals(1, f.history.getCursor());
            surfaces.get(created).altitude = 82;
            f.history.undo();
            assertEquals(1, f.history.getCursor());
            assertEquals(count + 2, f.activeEntityCount());
            surfaces.get(created).altitude = 81;
            f.history.undo();
            f.process();
            assertEquals(count, f.activeEntityCount());
            f.history.redo();
            f.process();
            assertEquals(count + 2, f.activeEntityCount());
            assertEquals(SurfaceLightingComponent.Surface.SPRITE,
                    surfaces.get(placed.sourceToCreated().get(child, -1)).surface);
            var ordinary = f.instantiate(source, 0, 0, 0);
            f.process();
            assertEquals(SurfaceLightingComponent.Surface.GROUND,
                    surfaces.get(ordinary.sourceToCreated().get(child, -1)).surface);
            assertEquals(SurfaceLightingComponent.Surface.GROUND, surfaces.get(child).surface);
        } finally {
            f.dispose();
        }
    }

    @Test
    public void groundSurvivesIndependentPastesAndHistory() {
        assertAuthoredClipboardState(3);
    }

    @Test
    public void duplicateInitializerAndSnapshotKeepIndependentSurfaceSettings() {
        for (var mode : SurfaceLightingComponent.Surface.values()) {
            checkDuplicate(mode);
        }
    }

    private void checkDuplicate(SurfaceLightingComponent.Surface mode) {
        Fixture f = new Fixture();
        try {
            int id = f.root(100, -1, 0, 0, 0, 1, 0, 0, 0, "");
            setAuthoredState(f.world, id, 1, 3);
            f.world.getMapper(SurfaceLightingComponent.class).get(id).surface = mode;
            f.process();
            var initializer = new GenericEntityInitializer(f.world);
            initializer.syncFrom(id);
            var duplicate = initializer.duplicate();
            setAuthoredState(f.world, id, 9, 3);
            initializer.syncFrom(id);
            var snapshot = duplicate.toSnapshotData(id);
            assertEquals(mode, snapshot.surfaceLighting.surface);
            assertTrue(snapshot.surfaceLighting.receiveLight);
            assertEquals(.375f, snapshot.surfaceLighting.altitude, 0);
            snapshot.surfaceLighting.altitude = 35;
            assertEquals(.375f, duplicate.toSnapshotData(id).surfaceLighting.altitude, 0);
        } finally {
            f.dispose();
        }
    }

    @Test
    public void incompatibleClipboardIsRejectedBeforeAllocationEvenForAnAutonomousDocument() {
        Fixture f = new Fixture();
        try {
            int root = f.root(100, -1, 0, 0, 0, 1, 0, 0, 0, "");
            int child = f.member(200, 100, 0, 0, 0, 1, 0, 0, 1);
            f.process();
            var footprints = f.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class);
            footprints.create(root);
            var surfaces = f.world.getMapper(SurfaceLightingComponent.class);
            surfaces.create(child).surface = SurfaceLightingComponent.Surface.GROUND;
            EntityGraph graph = f.capture(root);
            footprints.remove(root);
            int next = f.sceneMeta.nextEntityStableId;
            var all = f.world.getAspectSubscriptionManager().get(Aspect.all()).getEntities();
            int count = all.size();
            var failure = assertThrows(IllegalArgumentException.class, () -> f.instantiate(graph, 1, 0, 0));
            assertTrue(failure.getMessage(), failure.getMessage().contains("Ground"));
            assertThrows(IllegalArgumentException.class,
                    () -> games.pixscape.studio.service.spatial.SpatialActorAdmission.requireGraphDestination(
                            f.world, graph, -1, games.pixscape.studio.document.EditorDocumentType.GAME_OBJECT));
            f.process();
            assertEquals(count, all.size());
            assertEquals(next, f.sceneMeta.nextEntityStableId);
            assertFalse(f.history.canUndo());
            assertFalse(footprints.has(root));
            assertEquals(SurfaceLightingComponent.Surface.GROUND, surfaces.get(child).surface);
        } finally {
            f.dispose();
        }
    }

    @Test
    public void clipboardPreservesRepeatAcrossIndependentPastesAndHistory() {
        assertAuthoredClipboardState(0);
    }

    @Test
    public void clipboardPreservesTagsAcrossIndependentPastesAndHistory() {
        assertAuthoredClipboardState(1);
    }

    @Test
    public void clipboardPreservesNotesAcrossIndependentPastesAndHistory() {
        assertAuthoredClipboardState(2);
    }

    private static void assertAuthoredClipboardState(int field) {
        Fixture f = new Fixture();
        try {
            int root = f.root(100, -1, 0f, 0f, 0f, 1f, 0f, 0f, 0, "source");
            int child = f.member(200, 100, 3f, 4f, 0f, 1f, 0f, 0f, 1);
            int standalone = f.ordinary(300, 8f, 9f, 2);
            int[] sources = {root, child, standalone};
            for (int i = 0; i < sources.length; i++) {
                setAuthoredState(f.world, sources[i], i, field);
            }
            f.process();
            EntityGraph graph = f.capture(root, standalone);
            for (int source : sources) {
                setAuthoredState(f.world, source, 9, field);
            }
            EntityGraphInstantiationResult first = f.instantiate(graph, 1, 10f, 20f);
            f.process();
            for (int i = 0; i < sources.length; i++) {
                assertAuthoredState(f.world, first.sourceToCreated().get(i + 1, -1), i, field);
                setAuthoredState(f.world, first.sourceToCreated().get(i + 1, -1), 8, field);
            }
            EntityGraphInstantiationResult second = f.instantiate(graph, 1, 30f, 40f);
            f.process();
            long[] historyIds = new long[3];
            int[] stableIds = new int[3];
            for (int i = 0; i < sources.length; i++) {
                int pasted = second.sourceToCreated().get(i + 1, -1);
                historyIds[i] = f.history.historyIds().historyIdOfEntity(pasted);
                stableIds[i] = f.identities.get(pasted).stableId;
                assertNotEquals(f.identities.get(sources[i]).stableId, stableIds[i]);
            }
            for (int cycle = 0; cycle < 3; cycle++) {
                for (int i = 0; i < sources.length; i++) {
                    int pasted = second.sourceToCreated().get(i + 1, -1);
                    assertAuthoredState(f.world, pasted, i, field);
                    assertEquals(historyIds[i], f.history.historyIds().historyIdOfEntity(pasted));
                    assertEquals(stableIds[i], f.identities.get(pasted).stableId);
                    assertAuthoredState(f.world, sources[i], 9, field);
                    assertAuthoredState(f.world, first.sourceToCreated().get(i + 1, -1), 8, field);
                }
                assertEquals(stableIds[0], f.members.get(second.sourceToCreated().get(2, -1)).parentStableId);
                f.history.undo();
                f.process();
                f.history.redo();
                f.process();
            }
            for (int i = 0; i < sources.length; i++) {
                assertAuthoredState(f.world, second.sourceToCreated().get(i + 1, -1), i, field);
            }
            // Exercise the flat clipboard path as well as the mixed hierarchy above.
            EntityGraph flat = new EntityGraphCaptureService(f.world).capture(IntArray.with(standalone));
            EntityGraphInstantiationResult flatPaste = f.instantiate(flat, 1, 0f, 0f);
            f.process();
            assertAuthoredState(f.world, flatPaste.createdIds().first(), 9, field);
            f.history.undo();
            f.process();
            f.history.redo();
            f.process();
            assertAuthoredState(f.world, flatPaste.createdIds().first(), 9, field);
        } finally {
            f.dispose();
        }
    }

    private static void setAuthoredState(World world, int entity, int value, int field) {
        if (field == 0) {
            RenderRepeatComponent repeat = world.getMapper(RenderRepeatComponent.class).create(entity);
            repeat.repeatX = value == 0;
            repeat.repeatY = value == 1;
        } else if (field == 1) {
            PixscapeTagComponent tags = world.getMapper(PixscapeTagComponent.class).create(entity);
            tags.tags.clear();
            tags.tags.add("tag-" + value);
            tags.tags.add("shared");
        } else if (field == 3) {
            var s = world.getMapper(SurfaceLightingComponent.class).create(entity);
            s.surface = SurfaceLightingComponent.Surface.GROUND;
            s.receiveLight = value == 1;
            s.altitude = value - .625f;
            s.alphaThreshold = .31f;
            s.anchorU = .42f;
            s.anchorV = .25f;
            s.directionX = 7;
            s.directionY = -4;
        } else {
            world.getMapper(EntityMetaComponent.class).create(entity).note = "note-" + value;
        }
    }

    private static void assertAuthoredState(World world, int entity, int value, int field) {
        if (field == 0) {
            RenderRepeatComponent repeat = world.getMapper(RenderRepeatComponent.class).getSafe(entity, null);
            assertNotNull("Repeat component", repeat);
            assertEquals(value == 0, repeat.repeatX);
            assertEquals(value == 1, repeat.repeatY);
        } else if (field == 1) {
            PixscapeTagComponent tags = world.getMapper(PixscapeTagComponent.class).getSafe(entity, null);
            assertNotNull("Tags component", tags);
            assertEquals(2, tags.tags.size);
            assertEquals("tag-" + value, tags.tags.get(0));
            assertEquals("shared", tags.tags.get(1));
        } else if (field == 3) {
            var s = world.getMapper(SurfaceLightingComponent.class).get(entity);
            assertEquals(SurfaceLightingComponent.Surface.GROUND, s.surface);
            assertEquals(value == 1, s.receiveLight);
            assertFalse(s.shadowCaster);
            assertEquals(value - .625f, s.altitude, 0);
            assertEquals(.31f, s.alphaThreshold, 0);
            assertEquals(.42f, s.anchorU, 0);
            assertEquals(.25f, s.anchorV, 0);
            assertEquals(7, s.directionX, 0);
            assertEquals(-4, s.directionY, 0);
        } else {
            assertEquals("note-" + value, world.getMapper(EntityMetaComponent.class).get(entity).note);
        }
    }

    @Test
    public void clipboardContoursAreIndependentAcrossEditsAndRepeatedPasteUndoRedo() {
        Fixture f = new Fixture();
        try {
            int root = f.root(100, -1, 10, 20, .3f, 2, 7, 9, 0, "");
            int polygon = f.member(101, 100, 3, 4, .6f, 1.5f, 2, 5, 0);
            int line = f.member(102, 100, 6, 7, -.2f, .5f, 1, 3, 1);
            float[] closed = {0, 0, 20, 0, 20, 10, 10, 5, 0, 10};
            float[] open = {-10, 5, 20, -7, 40, 12};
            f.world.getMapper(PolygonComponent.class).create(polygon).setVertices(closed);
            f.world.getMapper(PolylineComponent.class).create(line).setVertices(open);
            f.properties.create(polygon).properties.putObjectStableId("route", 102);
            f.process();
            EntityGraph graph = f.capture(root);
            EntityGraphInstantiationResult first = f.instantiate(graph, 0, 30, 40);
            f.process();
            int copyPolygon = first.sourceToCreated().get(2, -1);
            int copyLine = first.sourceToCreated().get(3, -1);
            int polygonStable = f.identities.get(copyPolygon).stableId;
            int lineStable = f.identities.get(copyLine).stableId;
            float[] editedClosed = closed.clone();
            float[] editedOpen = open.clone();
            for (int cycle = 0; cycle < 3; cycle++) {
                assertArrayEquals(editedClosed, f.world.getMapper(PolygonComponent.class).get(copyPolygon).vertices, 0f);
                assertArrayEquals(editedOpen, f.world.getMapper(PolylineComponent.class).get(copyLine).vertices, 0f);
                assertFalse(f.world.getMapper(PolygonComponent.class).has(copyLine));
                assertEquals(lineStable, f.properties.get(copyPolygon).properties.getObjectStableId("route", -1));
                f.world.getMapper(PolygonComponent.class).get(copyPolygon).vertices[0] = 999;
                f.world.getMapper(PolylineComponent.class).get(copyLine).vertices[0] = 999;
                editedClosed[0] = 999;
                editedOpen[0] = 999;
                assertArrayEquals(closed, f.world.getMapper(PolygonComponent.class).get(polygon).vertices, 0f);
                assertArrayEquals(open, f.world.getMapper(PolylineComponent.class).get(line).vertices, 0f);
                f.history.undo();
                f.process();
                f.history.redo();
                f.process();
                copyPolygon = f.identityRegistry.findByStableId(polygonStable);
                copyLine = f.identityRegistry.findByStableId(lineStable);
            }
            EntityGraphInstantiationResult second = f.instantiate(graph, 0, 50, 60);
            f.process();
            assertArrayEquals(closed, f.world.getMapper(PolygonComponent.class)
                    .get(second.sourceToCreated().get(2, -1)).vertices, 0f);
            assertArrayEquals(open, f.world.getMapper(PolylineComponent.class)
                    .get(second.sourceToCreated().get(3, -1)).vertices, 0f);
        } finally {
            f.dispose();
        }
    }


    @Test
    public void duplicateLightWaitsBeforeIdentityReservationAndUndoRestoresForward() {
        Fixture f = new Fixture();
        try {
            int source = f.ordinary(50, 0, 0, 0);
            f.world.getMapper(games.pixscape.runtime.component.light.PointLightComponent.class).create(source);
            f.history.historyIds().ensureForEntity(source);
            f.process();
            EntityGraph graph = f.capture(source);
            assertEquals(1, graph.activeLightCount());
            f.sceneMeta.forwardLighting = true;
            Runnable[] accept = {null};
            f.history.configureSceneLighting(f.world, f.sceneMeta, action -> accept[0] = action);
            int next = f.sceneMeta.nextEntityStableId, entities = f.activeEntityCount();
            assertEquals(0, f.instantiate(graph, 0, 10, 10).createdIds().size);
            assertNotNull(accept[0]);
            assertEquals(next, f.sceneMeta.nextEntityStableId);
            assertEquals(entities, f.activeEntityCount());
            assertEquals(0, f.history.getCursor());
            accept[0].run();
            f.process();
            assertFalse(f.sceneMeta.forwardLighting);
            assertEquals(entities + 1, f.activeEntityCount());
            assertEquals(1, f.history.getCursor());
            f.history.undo();
            f.process();
            assertTrue(f.sceneMeta.forwardLighting);
            assertEquals(entities, f.activeEntityCount());
            f.history.redo();
            f.process();
            assertFalse(f.sceneMeta.forwardLighting);
            assertEquals(entities + 1, f.activeEntityCount());
        } finally {
            f.dispose();
            games.pixscape.studio.event.EventFlow.i().discardPending();
        }
    }

    @Test
    public void capturedHierarchyCanBePastedAfterItsSourceWorldIsDisposed() {
        Fixture source = new Fixture();
        int root = source.root(100, -1, 5f, 7f, 0f, 1f, 0f, 0f, 1, "asset");
        int child = source.member(200, 100, 3f, 4f, 0f, 1f, 0f, 0f, 2);
        source.properties.create(child).properties = new PropertySet().putObjectStableId("root", 100);
        source.process();
        EntityGraph graph = source.capture(root);
        source.dispose();
        Fixture target = new Fixture();
        try {
            int existing = target.ordinary(500, 99f, 99f, 0);
            target.process();
            var result = target.instantiate(graph, 2, 10f, 20f);
            target.process();
            int pastedRoot = result.sourceToCreated().get(1, -1);
            int pastedChild = result.sourceToCreated().get(2, -1);
            assertHierarchy(target, pastedRoot, pastedChild, 2, 15f, 27f, 3f, 4f, 1, 2);
            assertEquals(target.identities.get(pastedRoot).stableId,
                    target.properties.get(pastedChild).properties.getObjectStableId("root", -1));
            assertEquals(99f, target.transforms.get(existing).x, 0f);
            target.history.undo();
            target.process();
            target.history.redo();
            target.process();
            assertHierarchy(target, result.sourceToCreated().get(1, -1), result.sourceToCreated().get(2, -1),
                    2, 15f, 27f, 3f, 4f, 1, 2);
        } finally {
            target.dispose();
        }
    }

    @Test
    public void pasteBuildsHierarchyWithFreshStableAndHistoryIdsAndUndoRedoRestoresThem() {
        Fixture f = new Fixture();
        try {
            int root = f.root(100, -1, 5f, 7f, 0.4f, 1.5f, 2f, 3f, 9, "source/tree");
            int child = f.member(200, 100, 4f, -2f, 0.2f, 1f, 0f, 0f, 3);
            f.properties.create(child).properties = new PropertySet()
                    .putObjectStableId("root", 100)
                    .putObjectStableId("unset", -1)
                    .putClass("links", "References",
                            new PropertySet().putObjectStableId("nestedRoot", 100));
            f.process();
            EntityGraph graph = f.capture(root);

            EntityGraphInstantiationResult result = f.instantiate(graph, 7, 20f, 30f);
            f.process();
            int copiedRoot = result.sourceToCreated().get(1, -1);
            int copiedChild = result.sourceToCreated().get(2, -1);
            assertEquals(2, result.createdIds().size);
            assertIds(result.createdRootIds(), copiedRoot);
            assertHierarchy(f, copiedRoot, copiedChild, 7, 25f, 37f, 4f, -2f, 9, 3);
            int rootStableId = f.identities.get(copiedRoot).stableId;
            int childStableId = f.identities.get(copiedChild).stableId;
            assertNotEquals(100, rootStableId);
            assertNotEquals(200, childStableId);
            assertNotEquals(1, rootStableId);
            assertNotEquals(2, childStableId);
            assertEquals("source/tree", f.gameObjects.get(copiedRoot).sourceAssetId);
            assertEquals(rootStableId, f.members.get(copiedChild).parentStableId);
            assertEquals(rootStableId, f.properties.get(copiedChild).properties
                    .getObjectStableId("root", -2));
            assertEquals(rootStableId, f.properties.get(copiedChild).properties
                    .getClassValue("links").properties().getObjectStableId("nestedRoot", -2));
            assertEquals(-1, f.properties.get(copiedChild).properties
                    .getObjectStableId("unset", -2));
            long rootHistoryId = f.history.historyIds().historyIdOfEntity(copiedRoot);
            long childHistoryId = f.history.historyIds().historyIdOfEntity(copiedChild);

            f.history.undo();
            f.process();
            assertFalse(f.world.getEntityManager().isActive(copiedRoot));
            assertFalse(f.world.getEntityManager().isActive(copiedChild));
            assertFalse(f.history.canUndo());

            f.history.redo();
            f.process();
            int restoredRoot = result.sourceToCreated().get(1, -1);
            int restoredChild = result.sourceToCreated().get(2, -1);
            assertEquals(2, result.createdIds().size);
            assertIds(result.createdRootIds(), restoredRoot);
            assertEquals(rootStableId, f.identities.get(restoredRoot).stableId);
            assertEquals(childStableId, f.identities.get(restoredChild).stableId);
            assertEquals(rootHistoryId, f.history.historyIds().historyIdOfEntity(restoredRoot));
            assertEquals(childHistoryId, f.history.historyIds().historyIdOfEntity(restoredChild));
            assertHierarchy(f, restoredRoot, restoredChild, 7, 25f, 37f, 4f, -2f, 9, 3);

            f.history.undo();
            f.process();
            f.history.redo();
            f.process();
            int secondRedoRoot = result.sourceToCreated().get(1, -1);
            int secondRedoChild = result.sourceToCreated().get(2, -1);
            assertEquals(2, result.createdIds().size);
            assertIds(result.createdIds(), secondRedoRoot, secondRedoChild);
            assertIds(result.createdRootIds(), secondRedoRoot);
            assertEquals(rootHistoryId, f.history.historyIds().historyIdOfEntity(secondRedoRoot));
            assertEquals(childHistoryId, f.history.historyIds().historyIdOfEntity(secondRedoChild));
        } finally {
            f.dispose();
        }
    }

    @Test
    public void repeatedPasteUsesIndependentStableIdsAndObjectReferencesWithoutMutatingGraph() {
        Fixture f = new Fixture();
        try {
            int root = f.root(100, -1, 0f, 0f, 0f, 1f, 0f, 0f, 2, "");
            int first = f.member(200, 100, 1f, 2f, 0f, 1f, 0f, 0f, 3);
            int sibling = f.member(300, 100, 3f, 4f, 0f, 1f, 0f, 0f, 4);
            f.properties.create(first).properties = new PropertySet()
                    .putObjectStableId("sibling", 300);
            f.process();
            EntityGraph graph = f.capture(root);

            EntityGraphInstantiationResult firstPaste = f.instantiate(graph, 1, 10f, 0f);
            f.process();
            EntityGraphInstantiationResult secondPaste = f.instantiate(graph, 1, 20f, 0f);
            f.process();
            int firstSibling = firstPaste.sourceToCreated().get(3, -1);
            int secondSibling = secondPaste.sourceToCreated().get(3, -1);
            int firstChild = firstPaste.sourceToCreated().get(2, -1);
            int secondChild = secondPaste.sourceToCreated().get(2, -1);
            int firstSiblingStable = f.identities.get(firstSibling).stableId;
            int secondSiblingStable = f.identities.get(secondSibling).stableId;
            assertNotEquals(firstSiblingStable, secondSiblingStable);
            assertEquals(firstSiblingStable, f.properties.get(firstChild).properties
                    .getObjectStableId("sibling", -1));
            assertEquals(secondSiblingStable, f.properties.get(secondChild).properties
                    .getObjectStableId("sibling", -1));
            assertEquals(3, graph.entries().get(1).customProperties()
                    .getObjectStableId("sibling", -1));
        } finally {
            f.dispose();
        }
    }

    @Test
    public void nestedClipboardRootReceivesOffsetOnceWhileItsDescendantsStayLocal() {
        Fixture f = new Fixture();
        try {
            int outer = f.root(100, -1, 10f, 20f, 0.5f, 1.5f, 2f, 1f, 4, "");
            int nested = f.root(200, 100, 3f, -2f, 0.2f, 1f, 0f, 0f, 5, "");
            int leaf = f.member(300, 200, 6f, 7f, 0.1f, 1f, 0f, 0f, 6);
            f.process();
            WorldTransformState sourceWorld = f.hierarchy.worldTransforms();
            float nestedWorldX = sourceWorld.x[nested];
            float nestedWorldY = sourceWorld.y[nested];
            EntityGraph graph = f.capture(nested);

            EntityGraphInstantiationResult result = f.instantiate(graph, 8, 11f, -9f);
            f.process();
            int copiedRoot = result.sourceToCreated().get(1, -1);
            int copiedLeaf = result.sourceToCreated().get(2, -1);
            assertEquals(nestedWorldX + 11f, f.transforms.get(copiedRoot).x, 0.0001f);
            assertEquals(nestedWorldY - 9f, f.transforms.get(copiedRoot).y, 0.0001f);
            assertEquals(6f, f.transforms.get(copiedLeaf).x, 0f);
            assertEquals(7f, f.transforms.get(copiedLeaf).y, 0f);
            assertEquals(f.identities.get(copiedRoot).stableId,
                    f.members.get(copiedLeaf).parentStableId);
            assertTrue(outer >= 0);
        } finally {
            f.dispose();
        }
    }

    @Test
    public void pastePreservesNestedGameObjectParentageAndLocalZValues() {
        Fixture f = new Fixture();
        try {
            int root = f.root(100, -1, 1f, 2f, 0f, 1f, 0f, 0f, 10, "");
            int nested = f.root(200, 100, 3f, 4f, 0.25f, 1f, 1f, 2f, 4, "nested/source");
            int leaf = f.member(300, 200, 5f, 6f, 0.5f, 1f, 0f, 0f, 2);
            f.process();
            EntityGraphInstantiationResult result = f.instantiate(f.capture(root), 9, 8f, -3f);
            f.process();

            int copiedRoot = result.sourceToCreated().get(1, -1);
            int copiedNested = result.sourceToCreated().get(2, -1);
            int copiedLeaf = result.sourceToCreated().get(3, -1);
            assertTrue(f.gameObjects.has(copiedNested));
            assertEquals(f.identities.get(copiedRoot).stableId,
                    f.members.get(copiedNested).parentStableId);
            assertEquals(f.identities.get(copiedNested).stableId,
                    f.members.get(copiedLeaf).parentStableId);
            assertEquals("nested/source", f.gameObjects.get(copiedNested).sourceAssetId);
            assertEquals(9f, f.transforms.get(copiedRoot).x, 0f);
            assertEquals(-1f, f.transforms.get(copiedRoot).y, 0f);
            assertEquals(3f, f.transforms.get(copiedNested).x, 0f);
            assertEquals(4f, f.transforms.get(copiedNested).y, 0f);
            assertEquals(5f, f.transforms.get(copiedLeaf).x, 0f);
            assertEquals(6f, f.transforms.get(copiedLeaf).y, 0f);
            assertEquals(10, f.indexes.get(copiedRoot).zIndex);
            assertEquals(4, f.indexes.get(copiedNested).zIndex);
            assertEquals(2, f.indexes.get(copiedLeaf).zIndex);
        } finally {
            f.dispose();
        }
    }

    @Test
    public void multipleGraphRootsReceiveTheSameOffsetAndKeepTheirRelativeLayout() {
        Fixture f = new Fixture();
        try {
            int firstRoot = f.root(100, -1, 2f, 3f, 0f, 1f, 0f, 0f, 1, "");
            int secondRoot = f.root(200, -1, 20f, -4f, 0f, 1f, 0f, 0f, 2, "");
            f.process();
            EntityGraph graph = f.capture(firstRoot, secondRoot);

            EntityGraphInstantiationResult result = f.instantiate(graph, 6, 9f, 11f);
            f.process();
            int copiedFirst = result.sourceToCreated().get(1, -1);
            int copiedSecond = result.sourceToCreated().get(2, -1);
            assertIds(result.createdRootIds(), copiedFirst, copiedSecond);
            assertEquals(11f, f.transforms.get(copiedFirst).x, 0f);
            assertEquals(14f, f.transforms.get(copiedFirst).y, 0f);
            assertEquals(29f, f.transforms.get(copiedSecond).x, 0f);
            assertEquals(7f, f.transforms.get(copiedSecond).y, 0f);
            assertEquals(18f, f.transforms.get(copiedSecond).x - f.transforms.get(copiedFirst).x, 0f);
            assertEquals(-7f, f.transforms.get(copiedSecond).y - f.transforms.get(copiedFirst).y, 0f);
        } finally {
            f.dispose();
        }
    }

    @Test
    public void ordinaryFlatGraphKeepsExistingPasteBehaviorAndReportsItsRoot() {
        Fixture f = new Fixture();
        try {
            int source = f.ordinary(100, 3f, 4f, 7);
            f.process();
            EntityGraph graph = new EntityGraphCaptureService(f.world)
                    .capture(new IntArray(new int[]{source}));

            EntityGraphInstantiationResult result = f.instantiate(graph, 5, 8f, -2f);
            f.process();
            int copied = result.sourceToCreated().get(source, -1);
            assertIds(result.createdIds(), copied);
            assertIds(result.createdRootIds(), copied);
            assertEquals(5, f.indexes.get(copied).layerIndex);
            assertEquals(11f, f.transforms.get(copied).x, 0f);
            assertEquals(2f, f.transforms.get(copied).y, 0f);
            assertEquals(7, f.indexes.get(copied).zIndex);
            assertNotEquals(f.identities.get(source).stableId, f.identities.get(copied).stableId);
        } finally {
            f.dispose();
        }
    }

    @Test
    public void cyclicPreparedHierarchyRejectsBeforeHistoryPublication() {
        Fixture f = new Fixture();
        try {
            int first = f.root(100, -1, 0f, 0f, 0f, 1f, 0f, 0f, 0, "");
            int second = f.root(200, -1, 0f, 0f, 0f, 1f, 0f, 0f, 0, "");
            f.process();
            GenericEntityInitializer firstInitializer = new GenericEntityInitializer(f.world);
            firstInitializer.syncFrom(first);
            GenericEntityInitializer secondInitializer = new GenericEntityInitializer(f.world);
            secondInitializer.syncFrom(second);
            EntityGraph graph = new EntityGraph(java.util.List.of(
                    new EntityGraphEntry(1, 2, true, firstInitializer, null),
                    new EntityGraphEntry(2, 1, true, secondInitializer, null)));
            int activeBefore = f.activeEntityCount();

            try {
                f.instantiate(graph, 0, 0f, 0f);
                fail("Expected cyclic graph rejection.");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("cycle"));
            }
            assertEquals(activeBefore, f.activeEntityCount());
            assertFalse(f.history.canUndo());
        } finally {
            f.dispose();
        }
    }

    private static void assertHierarchy(Fixture f, int root, int child, int layer,
                                        float rootX, float rootY, float childX, float childY,
                                        int rootZ, int childZ) {
        assertTrue(f.gameObjects.has(root));
        assertFalse(f.members.has(root));
        assertTrue(f.members.has(child));
        assertEquals(layer, f.indexes.get(root).layerIndex);
        assertEquals(layer, f.indexes.get(child).layerIndex);
        assertEquals(rootX, f.transforms.get(root).x, 0f);
        assertEquals(rootY, f.transforms.get(root).y, 0f);
        assertEquals(childX, f.transforms.get(child).x, 0f);
        assertEquals(childY, f.transforms.get(child).y, 0f);
        assertEquals(rootZ, f.indexes.get(root).zIndex);
        assertEquals(childZ, f.indexes.get(child).zIndex);
    }

    private static void assertIds(IntArray actual, int... expected) {
        assertEquals(expected.length, actual.size);
        for (int i = 0; i < expected.length; i++) assertEquals(expected[i], actual.get(i));
    }

    private static final class Fixture {
        final SceneMeta sceneMeta = new SceneMeta();
        final DirtyTrackerSystem dirty = new DirtyTrackerSystem(32);
        final GameObjectHierarchySystem hierarchy = new GameObjectHierarchySystem(32);
        final World world = new World(new WorldConfigurationBuilder().with(dirty, hierarchy).build());
        final HistoryManager history = new HistoryManager(32);
        final IdentityRegistry identityRegistry = new IdentityRegistry();
        final ComponentMapper<PixscapeIdentityComponent> identities = world.getMapper(PixscapeIdentityComponent.class);
        final ComponentMapper<TransformComponent> transforms = world.getMapper(TransformComponent.class);
        final ComponentMapper<EntityIndexComponent> indexes = world.getMapper(EntityIndexComponent.class);
        final ComponentMapper<GameObjectComponent> gameObjects = world.getMapper(GameObjectComponent.class);
        final ComponentMapper<GameObjectMemberComponent> members = world.getMapper(GameObjectMemberComponent.class);
        final ComponentMapper<CustomPropertiesComponent> properties = world.getMapper(CustomPropertiesComponent.class);
        final EntityGraphInstantiationService instantiator;

        Fixture() {
            sceneMeta.nextEntityStableId = 1_000;
            identityRegistry.bind(world, sceneMeta);
            instantiator = new EntityGraphInstantiationService(
                    world, history, identityRegistry, new PhysicsService(world, null, sceneMeta), () -> true);
        }

        int root(int stableId, int parentStableId, float x, float y, float rotation,
                 float scale, float originX, float originY, int z, String sourceAssetId) {
            int entity = base(stableId, parentStableId, x, y, rotation, scale, originX, originY, z);
            gameObjects.create(entity).sourceAssetId = sourceAssetId;
            return entity;
        }

        int member(int stableId, int parentStableId, float x, float y, float rotation,
                   float scale, float originX, float originY, int z) {
            return base(stableId, parentStableId, x, y, rotation, scale, originX, originY, z);
        }

        int ordinary(int stableId, float x, float y, int z) {
            return base(stableId, -1, x, y, 0f, 1f, 0f, 0f, z);
        }

        EntityGraph capture(int... entityIds) {
            return new EntityGraphCaptureService(world)
                    .captureGameObjectClipboard(new IntArray(entityIds));
        }

        EntityGraphInstantiationResult instantiate(EntityGraph graph, int layer, float dx, float dy) {
            return instantiator.instantiate(graph, layer, dx, dy, "Paste");
        }

        void process() {
            world.process();
        }

        int activeEntityCount() {
            return world.getAspectSubscriptionManager().get(Aspect.all()).getEntities().size();
        }

        void dispose() {
            world.dispose();
        }

        private int base(int stableId, int parentStableId, float x, float y, float rotation,
                         float scale, float originX, float originY, int z) {
            int entity = world.create();
            identities.create(entity).stableId = stableId;
            TransformComponent transform = transforms.create(entity);
            transform.x = x;
            transform.y = y;
            transform.rotationRad = rotation;
            transform.scaleX = scale;
            transform.scaleY = scale;
            transform.originX = originX;
            transform.originY = originY;
            indexes.create(entity).layerIndex = 0;
            indexes.get(entity).zIndex = z;
            if (parentStableId >= 0) members.create(entity).parentStableId = parentStableId;
            return entity;
        }
    }
}
