package games.pixscape.studio.service;

import com.artemis.Aspect;
import com.artemis.World;
import com.artemis.WorldConfigurationBuilder;
import com.artemis.managers.WorldSerializationManager;
import com.artemis.utils.IntBag;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsDistanceJointComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.loading.SceneLoader;
import games.pixscape.runtime.loading.SceneMetaRuntime;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.property.PropertySet;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphCaptureService;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationResult;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService;
import games.pixscape.studio.ui.main.WorldCanvas;
import org.junit.Assert;
import org.junit.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;

public class ClipboardServiceFlowTest {
    @Test
    public void autonomousClipboardAndInternalLayerMoveAcceptFootprintsWithoutActivatingLayers() throws Exception {
        Harness h = new Harness(games.pixscape.studio.document.EditorDocumentType.GAME_OBJECT);
        try {
            h.sceneMeta.physicsEnabled = false;
            int source = createEntity(h.world, 10, 20, 0);
            h.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).create(source);
            h.world.process();
            h.selection.selectOnly(source);
            Assert.assertTrue(h.clipboard.copySelection());
            Assert.assertTrue(h.clipboard.paste());
            h.world.process();
            int pasted = h.selection.getFirstSelectedEntityId();
            Assert.assertTrue(h.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).has(pasted));
            int otherLayer = h.addLayer(1, false);
            var ops = new games.pixscape.studio.ops.EditorOpsImpl(h.canvas, h.identities);
            ops.applyLayer(IntArray.with(pasted), otherLayer);
            Assert.assertEquals(1, h.world.getMapper(EntityIndexComponent.class).get(pasted).layerIndex);
            h.history.undo();
            Assert.assertEquals(0, h.world.getMapper(EntityIndexComponent.class).get(pasted).layerIndex);
            h.history.redo();
            Assert.assertEquals(1, h.world.getMapper(EntityIndexComponent.class).get(pasted).layerIndex);
            Assert.assertFalse(h.world.getMapper(LayerComponent.class).get(h.classicLayer).spatialEnabled);
            Assert.assertFalse(h.world.getMapper(LayerComponent.class).get(otherLayer).spatialEnabled);
        } finally {
            h.world.dispose();
        }
    }

    @Test
    public void rejectedSpatialPasteKeepsSelectionClipboardAllocationsAndRedoWithPhysicsDisabled() throws Exception {
        Harness h = new Harness();
        try {
            h.sceneMeta.physicsEnabled = false;
            int spatialLayer = h.addLayer(1, true);
            int source = createEntity(h.world, 10, 20, 1);
            h.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).create(source);
            h.world.process();
            h.selection.selectOnly(source);
            Assert.assertTrue(h.clipboard.copySelection());
            h.selection.setActivelayerId(spatialLayer);
            Assert.assertTrue(h.clipboard.paste());
            h.history.undo();
            h.world.process();
            h.selection.setActivelayerId(h.classicLayer);
            h.selection.selectOnly(source);
            int nextId = h.sceneMeta.nextEntityStableId;
            int count = countAll(h.world);
            long nextHistory = h.history.historyIds().allocateHistoryId();
            long revision = h.history.getMutationRevision();
            Assert.assertFalse(h.clipboard.paste());
            Assert.assertTrue(((DiagnosticCanvas) h.canvas).diagnostic.contains("Spatial actor layer"));
            Assert.assertTrue(h.clipboard.hasContent());
            Assert.assertEquals(source, h.selection.getFirstSelectedEntityId());
            Assert.assertEquals(nextId, h.sceneMeta.nextEntityStableId);
            Assert.assertEquals(nextHistory + 1, h.history.historyIds().allocateHistoryId());
            Assert.assertEquals(revision, h.history.getMutationRevision());
            Assert.assertTrue(h.history.canRedo());
            h.world.process();
            Assert.assertEquals(count, countAll(h.world));
        } finally {
            h.world.dispose();
        }
    }

    @Test
    public void editorLayerMoveRejectsFootprintBeforeAllocatingHistoryIds() throws Exception {
        Harness h = new Harness();
        try {
            int spatialLayer = h.addLayer(1, true);
            int source = createEntity(h.world, 10, 20, 1);
            h.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).create(source);
            h.identities.ensureStableId(source);
            h.world.process();
            var ops = new games.pixscape.studio.ops.EditorOpsImpl(h.canvas, h.identities);
            long next = h.history.historyIds().allocateHistoryId();
            Assert.assertThrows(IllegalArgumentException.class,
                    () -> ops.applyLayer(IntArray.with(source), h.classicLayer));
            Assert.assertEquals(next + 1, h.history.historyIds().allocateHistoryId());
            Assert.assertEquals(1, h.world.getMapper(EntityIndexComponent.class).get(source).layerIndex);
            Assert.assertFalse(h.history.canUndo());
            ops.applyLayer(IntArray.with(source), spatialLayer);
            Assert.assertFalse(h.history.canUndo());
        } finally {
            h.world.dispose();
        }
    }

    @Test
    public void copiedTiledContourCanBeEditedWithoutChangingSourceAndSurvivesHistory() throws Exception {
        Harness h = new Harness();
        try {
            int source = createEntity(h.world, 10, 20, 0);
            float[] points = {0,0,80,0,80,80,40,20,0,80};
            h.world.getMapper(PolygonComponent.class).create(source).setVertices(points);
            h.world.getMapper(DimensionsComponent.class).create(source).width = 80;
            h.world.getMapper(DimensionsComponent.class).get(source).height = 80;
            h.world.process(); h.selection.selectOnly(source);
            Assert.assertTrue(h.clipboard.copySelection());
            Assert.assertTrue(h.clipboard.paste());
            h.world.process();
            int copy = h.selection.getFirstSelectedEntityId();
            var before = games.pixscape.studio.service.tiled.TiledObjectGeometry.capture(h.world, copy);
            float[] edited = points.clone(); edited[6] = -30;
            h.history.execute(new games.pixscape.studio.history.commands.EditTiledObjectGeometryCommand(
                    h.world, h.history.historyIds(), copy, before,
                    games.pixscape.studio.service.tiled.TiledObjectGeometry.withVertices(before, edited)));
            for (int i = 0; i < 3; i++) {
                Assert.assertArrayEquals(points, h.world.getMapper(PolygonComponent.class).get(source).vertices, 0);
                Assert.assertArrayEquals(edited, h.world.getMapper(PolygonComponent.class).get(copy).vertices, 0);
                h.history.undo(); h.world.process();
                Assert.assertArrayEquals(points, h.world.getMapper(PolygonComponent.class).get(copy).vertices, 0);
                h.history.redo(); h.world.process();
            }
        } finally { h.world.dispose(); }
    }

    @Test
    public void pasteWithoutActiveLayerPreservesClipboardHistoryAndEntities() throws Exception {
        Harness h = new Harness();
        try {
            int source = createEntity(h.world, 10f, 20f, 0);
            h.selection.selectOnly(source);
            Assert.assertTrue(h.clipboard.copySelection());
            int layer = h.selection.getActivelayerId();
            int cursor = h.history.getCursor();
            IntBag entities = h.world.getAspectSubscriptionManager().get(Aspect.all()).getEntities();
            int count = entities.size();

            h.selection.setActivelayerId(-1);
            Assert.assertFalse(h.clipboard.paste());
            Assert.assertTrue(h.clipboard.hasContent());
            Assert.assertEquals(cursor, h.history.getCursor());
            Assert.assertEquals(count, entities.size());
            Assert.assertEquals(source, h.selection.getFirstSelectedEntityId());

            h.selection.setActivelayerId(layer);
            Assert.assertTrue(h.clipboard.paste());
            TransformComponent pasted = h.world.getMapper(TransformComponent.class)
                    .get(h.selection.getFirstSelectedEntityId());
            Assert.assertEquals(26f, pasted.x, 0f);
            Assert.assertEquals(4f, pasted.y, 0f);
        } finally {
            h.world.dispose();
        }
    }

    @Test
    public void sceneMetadataEventsPreserveClipboardButProjectReplacementClearsIt() throws Exception {
        Harness h = new Harness();
        try {
            int source = createEntity(h.world, 13f, 17f, 0);
            h.selection.selectOnly(source);
            Assert.assertTrue(h.clipboard.copySelection());
            games.pixscape.studio.event.EventFlow.i().publish(
                    new games.pixscape.studio.event.EventFlow.CurrentSceneMeta("Other", "", 0));
            games.pixscape.studio.event.EventFlow.i().flush();
            Assert.assertTrue(h.clipboard.hasContent());
            Assert.assertTrue(h.clipboard.paste());
            ProjectConfig.setInstance(new ProjectConfig());
            Assert.assertFalse(h.clipboard.hasContent());
            Assert.assertFalse(h.clipboard.paste());
        } finally {
            h.world.dispose();
        }
    }

    @Test
    public void copySelection_keepsSelectionAndStoresPasteableSnapshot() throws Exception {
        Harness h = new Harness();
        int source = createEntity(h.world, 10f, 20f, 0);
        h.selection.selectOnly(source);

        Assert.assertTrue(h.clipboard.copySelection());
        Assert.assertTrue(h.clipboard.hasContent());
        Assert.assertEquals(source, h.selection.getFirstSelectedEntityId());
        Assert.assertTrue(h.clipboard.paste());

        int pasted = h.selection.getSelectionSnapshot().first();
        TransformComponent sourceTr = h.world.getMapper(TransformComponent.class).get(source);
        TransformComponent pastedTr = h.world.getMapper(TransformComponent.class).get(pasted);
        Assert.assertEquals(sourceTr.x + 16f, pastedTr.x, 0f);
        Assert.assertEquals(sourceTr.y - 16f, pastedTr.y, 0f);

        h.history.undo();
        h.world.process();
        Assert.assertFalse(h.world.getEntityManager().isActive(pasted));
    }

    @Test
    public void cutSelection_copiesThenDeletesAndUndoRestoresEntity() throws Exception {
        Harness h = new Harness();
        int source = createEntity(h.world, 4f, 5f, 0);
        h.selection.selectOnly(source);

        Assert.assertTrue(h.clipboard.cutSelection());
        h.world.process();
        Assert.assertTrue(h.clipboard.hasContent());
        Assert.assertFalse(h.world.getEntityManager().isActive(source));
        Assert.assertEquals(-1, h.selection.getFirstSelectedEntityId());

        h.history.undo();
        h.world.process();
        Assert.assertEquals(1, countEntitiesAt(h.world, 4f, 5f));
    }

    @Test
    public void copyPasteAnimationPreservesIndependentAnimationAssetIds() throws Exception {
        Harness h = new Harness();
        int source = createEntity(h.world, 7f, 9f, 0);
        AnimationComponent animation = h.world.getMapper(AnimationComponent.class).create(source);
        animation.animationAssetIds.add(17);
        animation.animationAssetIds.add(31);
        animation.currentClip = "run";
        h.selection.selectOnly(source);

        Assert.assertTrue(h.clipboard.copySelection());
        Assert.assertTrue(h.clipboard.paste());
        AnimationComponent pasted = h.world.getMapper(AnimationComponent.class)
                .get(h.selection.getSelectionSnapshot().first());
        Assert.assertEquals("run", pasted.currentClip);
        Assert.assertArrayEquals(new int[]{17, 31}, pasted.animationAssetIds.toArray());
        Assert.assertNotSame(animation.animationAssetIds, pasted.animationAssetIds);
    }

    @Test
    public void copyPastePreservesCompleteQuadDeformation() throws Exception {
        Harness h = new Harness();
        int source = createEntity(h.world, 7f, 9f, 0);
        QuadDeformComponent quad = h.world.getMapper(QuadDeformComponent.class).create(source);
        quad.blX = 1f;
        quad.blY = 2f;
        quad.brX = 3f;
        quad.brY = 4f;
        quad.trX = 5f;
        quad.trY = 6f;
        quad.tlX = 7f;
        quad.tlY = 8f;
        h.selection.selectOnly(source);

        Assert.assertTrue(h.clipboard.copySelection());
        Assert.assertTrue(h.clipboard.paste());

        QuadDeformComponent pasted = h.world.getMapper(QuadDeformComponent.class)
                .get(h.selection.getSelectionSnapshot().first());
        Assert.assertNotNull(pasted);
        Assert.assertArrayEquals(
                new float[]{1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f},
                new float[]{
                        pasted.blX, pasted.blY, pasted.brX, pasted.brY,
                        pasted.trX, pasted.trY, pasted.tlX, pasted.tlY},
                0f);
    }

    @Test
    public void copyPasteOfUndeformedEntityDoesNotAddQuadComponent() throws Exception {
        Harness h = new Harness();
        int source = createEntity(h.world, 7f, 9f, 0);
        h.selection.selectOnly(source);

        Assert.assertTrue(h.clipboard.copySelection());
        Assert.assertTrue(h.clipboard.paste());

        int pasted = h.selection.getSelectionSnapshot().first();
        Assert.assertFalse(h.world.getMapper(QuadDeformComponent.class).has(pasted));
    }

    @Test
    public void copyPasteGameObjectRootCapturesTheCompleteHierarchyAndSelectsOnlyTheNewRoot()
            throws Exception {
        Harness h = new Harness();
        int root = gameObject(h.world, 100, -1, 5f, 7f, 0.2f, 1.25f, 2, "source/tree");
        int child = gameObjectMember(h.world, 200, 100, 3f, -4f, 4);
        h.world.getMapper(CustomPropertiesComponent.class).create(child).properties = new PropertySet()
                .putObjectStableId("root", 100)
                .putList("targets", com.badlogic.gdx.utils.Array.with(
                        games.pixscape.runtime.property.PropertyValue.ofObjectStableId(100),
                        games.pixscape.runtime.property.PropertyValue.ofClass("Link", new PropertySet().putObjectStableId("self", 200))));
        h.world.process();
        h.selection.selectOnly(root);

        Assert.assertTrue(h.clipboard.copySelection());
        Assert.assertEquals(root, h.selection.getFirstSelectedEntityId());
        Assert.assertTrue(h.clipboard.paste());
        h.world.process();

        IntArray selected = h.selection.getSelectionSnapshot();
        Assert.assertEquals(1, selected.size);
        int copiedRoot = selected.first();
        int copiedChild = findMemberOf(h.world, copiedRoot);
        Assert.assertTrue(copiedChild >= 0);
        Assert.assertTrue(h.world.getMapper(GameObjectComponent.class).has(copiedRoot));
        Assert.assertEquals("source/tree", h.world.getMapper(GameObjectComponent.class)
                .get(copiedRoot).sourceAssetId);
        Assert.assertEquals(21f, h.world.getMapper(TransformComponent.class).get(copiedRoot).x, 0f);
        Assert.assertEquals(-9f, h.world.getMapper(TransformComponent.class).get(copiedRoot).y, 0f);
        Assert.assertEquals(3f, h.world.getMapper(TransformComponent.class).get(copiedChild).x, 0f);
        int copiedRootStableId = h.world.getMapper(PixscapeIdentityComponent.class)
                .get(copiedRoot).stableId;
        Assert.assertNotEquals(100, copiedRootStableId);
        Assert.assertEquals(copiedRootStableId, h.world.getMapper(GameObjectMemberComponent.class)
                .get(copiedChild).parentStableId);
        Assert.assertEquals(copiedRootStableId, h.world.getMapper(CustomPropertiesComponent.class)
                .get(copiedChild).properties.getObjectStableId("root", -1));
        var copiedProperties = h.world.getMapper(CustomPropertiesComponent.class).get(copiedChild).properties;
        Assert.assertEquals(copiedRootStableId, copiedProperties.getListValue("targets").getObjectStableId(0));
        Assert.assertEquals(h.world.getMapper(PixscapeIdentityComponent.class).get(copiedChild).stableId,
                copiedProperties.getListValue("targets").getClassValue(1).properties().getObjectStableId("self", -1));
        copiedProperties.putList("targets", new com.badlogic.gdx.utils.Array<>());
        Assert.assertEquals(2, h.world.getMapper(CustomPropertiesComponent.class).get(child).properties.getListValue("targets").size());
    }

    @Test
    public void copyPasteGameObjectBodyUsesFreshShapeIdsAndKeepsMemberLocalTransform()
            throws Exception {
        Harness h = new Harness();
        int root = gameObject(h.world, 100, -1, 5f, 7f, 0.2f, 1f, 2, "source/physical");
        int bodyMember = gameObjectMember(h.world, 200, 100, 3f, -4f, 4);
        TransformComponent memberTransform = h.world.getMapper(TransformComponent.class).get(bodyMember);
        memberTransform.scaleX = -1f;
        memberTransform.scaleY = 2f;
        h.world.getMapper(PhysicsBodyComponent.class).create(bodyMember)
                .type = PhysicsBodyComponent.DYNAMIC;
        PhysicsShapeData sourceShape = new PhysicsShapeData();
        sourceShape.physicsShapeId = 77;
        sourceShape.geometry = new PhysicsGeometryData();
        sourceShape.geometry.halfWidth = 2f;
        sourceShape.geometry.halfHeight = 3f;
        h.world.getMapper(PhysicsShapesComponent.class).create(bodyMember).shapes.add(sourceShape);
        h.world.process();
        h.selection.selectOnly(root);

        Assert.assertTrue(h.clipboard.copySelection());
        sourceShape.geometry.halfWidth = 99f;
        Assert.assertTrue(h.clipboard.paste());
        h.world.process();
        int firstRoot = h.selection.getFirstSelectedEntityId();
        int firstMember = findMemberOf(h.world, firstRoot);
        Assert.assertTrue(h.world.getMapper(PhysicsBodyComponent.class).has(firstMember));
        int firstShapeId = h.world.getMapper(PhysicsShapesComponent.class)
                .get(firstMember).shapes.first().physicsShapeId;
        Assert.assertNotEquals(77, firstShapeId);
        Assert.assertEquals(2f, h.world.getMapper(PhysicsShapesComponent.class)
                .get(firstMember).shapes.first().geometry.halfWidth, 0f);
        Assert.assertEquals(3f, h.world.getMapper(TransformComponent.class).get(firstMember).x, 0f);
        Assert.assertEquals(-1f, h.world.getMapper(TransformComponent.class).get(firstMember).scaleX, 0f);
        Assert.assertEquals(21f, h.world.getMapper(TransformComponent.class).get(firstRoot).x, 0f);

        Assert.assertTrue(h.clipboard.paste());
        h.world.process();
        int secondRoot = h.selection.getFirstSelectedEntityId();
        int secondMember = findMemberOf(h.world, secondRoot);
        int secondShapeId = h.world.getMapper(PhysicsShapesComponent.class)
                .get(secondMember).shapes.first().physicsShapeId;
        Assert.assertNotEquals(firstShapeId, secondShapeId);
        Assert.assertEquals(37f, h.world.getMapper(TransformComponent.class).get(secondRoot).x, 0f);
    }

    @Test
    public void copyPasteGameObjectWithInternalJointRemapsBothBodiesAndKeepsJointUnselected()
            throws Exception {
        Harness h = new Harness();
        int root = gameObject(h.world, 100, -1, 5f, 7f, 0f, 1f, 1, "source/jointed");
        int bodyA = gameObjectMember(h.world, 200, 100, 1f, 0f, 2);
        int bodyB = gameObjectMember(h.world, 300, 100, 3f, 0f, 3);
        h.world.getMapper(PhysicsBodyComponent.class).create(bodyA);
        h.world.getMapper(PhysicsBodyComponent.class).create(bodyB);
        h.world.getMapper(PhysicsShapesComponent.class).create(bodyA).shapes.add(
                physicsShape(701));
        h.world.getMapper(PhysicsShapesComponent.class).create(bodyB).shapes.add(
                physicsShape(702));
        int sourceJoint = h.world.create();
        PhysicsJointComponent base = h.world.getMapper(PhysicsJointComponent.class).create(sourceJoint);
        base.type = PhysicsJointComponent.TYPE_DISTANCE;
        base.aEid = bodyA;
        base.bEid = bodyB;
        PhysicsDistanceJointComponent distance = h.world.getMapper(
                PhysicsDistanceJointComponent.class).create(sourceJoint);
        distance.lengthM = 2f;
        distance.frequencyHz = 3f;
        distance.dampingRatio = .5f;
        h.world.process();
        h.selection.selectOnly(root);

        Assert.assertTrue(h.clipboard.copySelection());
        Assert.assertTrue(h.clipboard.paste());
        h.world.process();

        IntArray selected = h.selection.getSelectionSnapshot();
        Assert.assertEquals(1, selected.size);
        int pastedRoot = selected.first();
        int pastedJoint = onlyJointOtherThan(h.world, sourceJoint);
        PhysicsJointComponent pastedBase = h.world.getMapper(PhysicsJointComponent.class).get(pastedJoint);
        Assert.assertNotEquals(bodyA, pastedBase.aEid);
        Assert.assertNotEquals(bodyB, pastedBase.bEid);
        Assert.assertTrue(isMemberOf(h.world, pastedBase.aEid, pastedRoot));
        Assert.assertTrue(isMemberOf(h.world, pastedBase.bEid, pastedRoot));
        Assert.assertEquals(2f, h.world.getMapper(PhysicsDistanceJointComponent.class)
                .get(pastedJoint).lengthM, 0f);
    }

    @Test
    public void copyRootAndDescendantNormalizesAndMemberCanBeCopiedAlone()
            throws Exception {
        Harness h = new Harness();
        int root = gameObject(h.world, 100, -1, 0f, 0f, 0f, 1f, 1, "");
        int child = gameObjectMember(h.world, 200, 100, 1f, 2f, 2);
        h.world.process();
        h.selection.selectOnly(root);
        h.selection.selectAdd(child);

        Assert.assertTrue(h.clipboard.copySelection());
        Assert.assertTrue(h.clipboard.paste());
        h.world.process();
        Assert.assertEquals(1, h.selection.getSelectionSnapshot().size);
        Assert.assertEquals(5, countAll(h.world));

        h.selection.selectOnly(child);
        Assert.assertTrue(h.clipboard.copySelection());
        Assert.assertTrue(h.clipboard.hasContent());
        Assert.assertEquals(child, h.selection.getFirstSelectedEntityId());
        Assert.assertTrue(h.world.getEntityManager().isActive(root));
        Assert.assertTrue(h.world.getEntityManager().isActive(child));
    }

    @Test
    public void cutGameObjectRootDeletesTheSubtreeAndClipboardPasteCreatesFreshHierarchy()
            throws Exception {
        Harness h = new Harness();
        int root = gameObject(h.world, 100, -1, 3f, 4f, 0f, 1f, 1, "source/tree");
        int child = gameObjectMember(h.world, 200, 100, 5f, 6f, 2);
        h.world.process();
        h.selection.selectOnly(root);
        long originalRootHistory = h.history.historyIds().ensureForEntity(root);
        long originalChildHistory = h.history.historyIds().ensureForEntity(child);

        Assert.assertTrue(h.clipboard.cutSelection());
        h.world.process();
        Assert.assertFalse(h.world.getEntityManager().isActive(root));
        Assert.assertFalse(h.world.getEntityManager().isActive(child));
        Assert.assertTrue(h.clipboard.hasContent());

        h.history.undo();
        h.world.process();
        int restoredRoot = h.history.historyIds().entityOfHistoryId(originalRootHistory);
        int restoredChild = h.history.historyIds().entityOfHistoryId(originalChildHistory);
        Assert.assertTrue(restoredRoot >= 0);
        Assert.assertTrue(restoredChild >= 0);
        Assert.assertEquals(h.world.getMapper(PixscapeIdentityComponent.class).get(restoredRoot).stableId,
                h.world.getMapper(GameObjectMemberComponent.class).get(restoredChild).parentStableId);

        Assert.assertTrue(h.clipboard.paste());
        h.world.process();
        int pastedRoot = h.selection.getFirstSelectedEntityId();
        Assert.assertNotEquals(h.world.getMapper(PixscapeIdentityComponent.class).get(restoredRoot).stableId,
                h.world.getMapper(PixscapeIdentityComponent.class).get(pastedRoot).stableId);
        Assert.assertTrue(findMemberOf(h.world, pastedRoot) >= 0);
    }

    @Test
    public void cutNestedGameObjectDeletesOnlyItsSubtreeAndUndoRestoresItsParentRelation()
            throws Exception {
        Harness h = new Harness();
        int outer = gameObject(h.world, 100, -1, 0f, 0f, 0f, 1f, 1, "");
        int nested = gameObject(h.world, 200, 100, 2f, 3f, 0f, 1f, 2, "");
        int leaf = gameObjectMember(h.world, 300, 200, 4f, 5f, 3);
        h.world.process();
        long nestedHistory = h.history.historyIds().ensureForEntity(nested);
        h.selection.selectOnly(nested);

        Assert.assertTrue(h.clipboard.cutSelection());
        h.world.process();
        Assert.assertTrue(h.world.getEntityManager().isActive(outer));
        Assert.assertFalse(h.world.getEntityManager().isActive(nested));
        Assert.assertFalse(h.world.getEntityManager().isActive(leaf));

        h.history.undo();
        h.world.process();
        int restoredNested = h.history.historyIds().entityOfHistoryId(nestedHistory);
        Assert.assertTrue(restoredNested >= 0);
        Assert.assertEquals(h.world.getMapper(PixscapeIdentityComponent.class).get(outer).stableId,
                h.world.getMapper(GameObjectMemberComponent.class).get(restoredNested).parentStableId);
        Assert.assertTrue(findMemberOf(h.world, restoredNested) >= 0);
    }

    @Test
    public void copyPasteGameObjectHierarchySurvivesSceneSaveAndReload() throws Exception {
        Harness h = new Harness();
        int root = gameObject(h.world, 100, -1, 3f, 4f, 0f, 1f, 1, "source/tree");
        int child = gameObjectMember(h.world, 200, 100, 5f, 6f, 2);
        h.world.process();
        h.selection.selectOnly(root);
        Assert.assertTrue(h.clipboard.copySelection());
        Assert.assertTrue(h.clipboard.paste());
        h.world.process();

        int copiedRoot = h.selection.getFirstSelectedEntityId();
        int copiedChild = findMemberOf(h.world, copiedRoot);
        int copiedRootStableId = h.world.getMapper(PixscapeIdentityComponent.class)
                .get(copiedRoot).stableId;
        int copiedChildStableId = h.world.getMapper(PixscapeIdentityComponent.class)
                .get(copiedChild).stableId;
        Path path = Files.createTempFile("clipboard-game-object", ".json");
        World loaded = new World(new WorldConfigurationBuilder()
                .with(new WorldSerializationManager(), new DirtyTrackerSystem(32),
                        new GameObjectHierarchySystem(32))
                .build());
        try {
            SceneService.saveScene(h.world, new FileHandle(path.toFile()), false);
            SceneMetaRuntime meta = new SceneMetaRuntime();
            meta.nextEntityStableId = h.sceneMeta.nextEntityStableId;
            SceneLoader.loadScene(loaded, new FileHandle(path.toFile()), false, meta);
            IdentityRegistry loadedIdentities = new IdentityRegistry();
            loadedIdentities.bind(loaded, meta);
            loadedIdentities.rebuild();
            loaded.process();

            int restoredRoot = findByStableId(loaded, copiedRootStableId);
            int restoredChild = findByStableId(loaded, copiedChildStableId);
            Assert.assertTrue(restoredRoot >= 0);
            Assert.assertTrue(restoredChild >= 0);
            Assert.assertEquals("source/tree", loaded.getMapper(GameObjectComponent.class)
                    .get(restoredRoot).sourceAssetId);
            Assert.assertEquals(copiedRootStableId,
                    loaded.getMapper(GameObjectMemberComponent.class)
                            .get(restoredChild).parentStableId);
            Assert.assertEquals(5f, loaded.getMapper(TransformComponent.class)
                    .get(restoredChild).x, 0f);
            Assert.assertEquals(6f, loaded.getMapper(TransformComponent.class)
                    .get(restoredChild).y, 0f);
        } finally {
            loaded.dispose();
            Files.deleteIfExists(path);
        }
    }

    @Test
    public void copyPastePointLightPreservesCompleteLightStateInClassicLayer() throws Exception {
        Harness h = new Harness();
        int source = createEntity(h.world, 13f, 17f, 0);
        PointLightComponent light = h.world.getMapper(PointLightComponent.class).create(source);
        light.enabled = false;
        light.radius = 123f;
        light.intensity = 2.5f;
        light.falloff = 3.25f;
        light.r = 0.15f;
        light.g = 0.35f;
        light.b = 0.75f;
        h.selection.selectOnly(source);

        Assert.assertTrue(h.clipboard.copySelection());
        Assert.assertTrue(h.clipboard.paste());

        int pastedEntity = h.selection.getFirstSelectedEntityId();
        PointLightComponent pasted = h.world.getMapper(PointLightComponent.class).get(pastedEntity);
        Assert.assertNotNull(pasted);
        Assert.assertFalse(pasted.enabled);
        Assert.assertEquals(123f, pasted.radius, 0f);
        Assert.assertEquals(2.5f, pasted.intensity, 0f);
        Assert.assertEquals(3.25f, pasted.falloff, 0f);
        Assert.assertEquals(0.15f, pasted.r, 0f);
        Assert.assertEquals(0.35f, pasted.g, 0f);
        Assert.assertEquals(0.75f, pasted.b, 0f);
        Assert.assertEquals(0,
                h.world.getMapper(EntityIndexComponent.class).get(pastedEntity).layerIndex);
    }

    @Test
    public void clipboardAndEntityGraphShareOneIdentityRegistry() throws Exception {
        Harness h = new Harness();
        int source = createEntity(h.world, 1f, 2f, 0);
        h.identities.ensureStableId(source);
        h.selection.selectOnly(source);
        Assert.assertTrue(h.clipboard.copySelection());
        Assert.assertTrue(h.clipboard.paste());
        int clipboardEntity = h.selection.getFirstSelectedEntityId();
        int clipboardStableId = h.world.getMapper(PixscapeIdentityComponent.class)
                .get(clipboardEntity).stableId;

        EntityGraph graph = new EntityGraphCaptureService(h.world)
                .capture(new IntArray(new int[]{source}));
        EntityGraphInstantiationResult directResult =
                new EntityGraphInstantiationService(
                        h.world, h.history, h.identities, h.physicsService, () -> true)
                        .instantiate(graph, 0, 4f, 4f, "Direct graph path");
        int directEntity = directResult.createdIds().first();
        int directStableId = h.world.getMapper(PixscapeIdentityComponent.class)
                .get(directEntity).stableId;
        h.world.process();

        Assert.assertNotEquals(clipboardStableId, directStableId);
        Assert.assertEquals(clipboardEntity, h.identities.findByStableId(clipboardStableId));
        Assert.assertEquals(directEntity, h.identities.findByStableId(directStableId));
    }

    @Test
    public void pasteResolvesValidOrdinaryLayerAndKeepsPhysics() throws Exception {
        Harness h = new Harness();
        int source = physicalEntity(h.world, 0, false);
        h.selection.selectOnly(source);
        Assert.assertTrue(h.clipboard.copySelection());

        Assert.assertTrue(h.clipboard.paste());
        int pasted = h.selection.getFirstSelectedEntityId();
        Assert.assertEquals(0, h.world.getMapper(EntityIndexComponent.class).get(pasted).layerIndex);
        Assert.assertTrue(h.world.getMapper(PhysicsBodyComponent.class).has(pasted));
        Assert.assertEquals(1, h.world.getMapper(PhysicsShapesComponent.class).get(pasted).shapes.size);
    }

    @Test
    public void pasteResolvesSecondOrdinaryLayerAndKeepsPhysics() throws Exception {
        Harness h = new Harness();
        int ordinaryLayer = h.addLayer(1, false);
        int source = physicalEntity(h.world, 0, false);
        h.selection.selectOnly(source);
        Assert.assertTrue(h.clipboard.copySelection());
        h.selection.setActivelayerId(ordinaryLayer);

        Assert.assertTrue(h.clipboard.paste());
        int pasted = h.selection.getFirstSelectedEntityId();
        Assert.assertEquals(1, h.world.getMapper(EntityIndexComponent.class).get(pasted).layerIndex);
        Assert.assertTrue(h.world.getMapper(PhysicsBodyComponent.class).has(pasted));
        Assert.assertEquals(1, h.world.getMapper(PhysicsShapesComponent.class).get(pasted).shapes.size);
    }

    @Test
    public void pasteRejectsRetainedPhysicsGraphWhileScenePhysicsIsDisabled() throws Exception {
        Harness h = new Harness();
        int source = physicalEntity(h.world, 0, false);
        h.selection.selectOnly(source);
        Assert.assertTrue(h.clipboard.copySelection());
        h.world.delete(source);
        h.world.process();
        h.selection.clearSelection();
        h.sceneMeta.physicsEnabled = false;
        int entitiesBefore = countAll(h.world);
        int historyCursorBefore = h.history.getCursor();
        int nextStableIdBefore = h.sceneMeta.nextEntityStableId;

        Assert.assertFalse(h.clipboard.paste());

        Assert.assertTrue(h.clipboard.hasContent());
        Assert.assertEquals(entitiesBefore, countAll(h.world));
        Assert.assertEquals(historyCursorBefore, h.history.getCursor());
        Assert.assertEquals(nextStableIdBefore, h.sceneMeta.nextEntityStableId);

        h.sceneMeta.physicsEnabled = true;
        Assert.assertTrue(h.clipboard.paste());
        int pasted = h.selection.getFirstSelectedEntityId();
        Assert.assertTrue(h.world.getMapper(PhysicsBodyComponent.class).has(pasted));
        Assert.assertEquals(
                1,
                h.world.getMapper(PhysicsShapesComponent.class).get(pasted).shapes.size);
    }

    @Test
    public void ordinaryClipboardGraphPastesWhileScenePhysicsIsDisabled() throws Exception {
        Harness h = new Harness();
        int source = createEntity(h.world, 3f, 7f, 0);
        h.selection.selectOnly(source);
        Assert.assertTrue(h.clipboard.copySelection());
        h.sceneMeta.physicsEnabled = false;

        Assert.assertTrue(h.clipboard.paste());

        int pasted = h.selection.getFirstSelectedEntityId();
        Assert.assertFalse(h.world.getMapper(PhysicsBodyComponent.class).has(pasted));
        Assert.assertEquals(19f,
                h.world.getMapper(TransformComponent.class).get(pasted).x, 0f);
    }

    @Test
    public void pasteResolvesValidSpatialEnabledLayerAndKeepsSpatialState() throws Exception {
        Harness h = new Harness();
        int spatialLayer = h.addLayer(1, true);
        int source = physicalEntity(h.world, 0, true);
        SpatialRepresentationComponent height = h.world.getMapper(SpatialRepresentationComponent.class).create(source);
        h.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).create(source).altitude = 4f;
        games.pixscape.runtime.spatial.SpatialRectangleTestData.setHeight(height, 2f);
        h.selection.selectOnly(source);
        Assert.assertTrue(h.clipboard.copySelection());
        h.selection.setActivelayerId(spatialLayer);

        Assert.assertTrue(h.clipboard.paste());
        int pasted = h.selection.getFirstSelectedEntityId();
        Assert.assertEquals(1, h.world.getMapper(EntityIndexComponent.class).get(pasted).layerIndex);
        Assert.assertTrue(h.world.getMapper(PhysicsBodyComponent.class).has(pasted));
        Assert.assertTrue(h.world.getMapper(SpatialRepresentationComponent.class).has(pasted));
        Assert.assertTrue(hasCircleCollision(h.world.getMapper(PhysicsShapesComponent.class).get(pasted)));
    }

    @Test
    public void pasteRejectsActiveIndexWithoutRegisteredLayerWithoutAdvancingState() throws Exception {
        Harness h = new Harness();
        int source = createEntity(h.world, 5f, 6f, 0);
        h.selection.selectOnly(source);
        Assert.assertTrue(h.clipboard.copySelection());
        int rogueLayer = h.world.create();
        LayerComponent rogue = h.world.getMapper(LayerComponent.class).create(rogueLayer);
        rogue.layerIndex = 99;
        h.world.process();
        h.selection.setActivelayerId(rogueLayer);

        int entitiesBefore = countAll(h.world);
        int nextStableIdBefore = h.sceneMeta.nextEntityStableId;
        Assert.assertFalse(h.clipboard.paste());
        Assert.assertEquals(entitiesBefore, countAll(h.world));
        Assert.assertEquals(nextStableIdBefore, h.sceneMeta.nextEntityStableId);
        Assert.assertFalse(h.history.canUndo());
        Assert.assertEquals(source, h.selection.getFirstSelectedEntityId());

        h.selection.setActivelayerId(h.classicLayer);
        Assert.assertTrue(h.clipboard.paste());
        TransformComponent pasted = h.world.getMapper(TransformComponent.class)
                .get(h.selection.getFirstSelectedEntityId());
        Assert.assertEquals(21f, pasted.x, 0f);
        Assert.assertEquals(-10f, pasted.y, 0f);
    }

    @Test
    public void pasteRejectsLayerDeletedBetweenCopyAndPaste() throws Exception {
        Harness h = new Harness();
        int target = h.addLayer(1, false);
        int source = createEntity(h.world, 1f, 1f, 0);
        h.selection.selectOnly(source);
        Assert.assertTrue(h.clipboard.copySelection());
        h.selection.setActivelayerId(target);
        h.layers.removeLayerCascade(1);
        h.world.process();

        int entitiesBefore = countAll(h.world);
        int nextStableIdBefore = h.sceneMeta.nextEntityStableId;
        Assert.assertFalse(h.clipboard.paste());
        Assert.assertEquals(entitiesBefore, countAll(h.world));
        Assert.assertEquals(nextStableIdBefore, h.sceneMeta.nextEntityStableId);
        Assert.assertFalse(h.history.canUndo());
        Assert.assertEquals(source, h.selection.getFirstSelectedEntityId());
    }

    @Test
    public void tileObjectClipboardRestoresOnlyTheAuthoredAnimation() throws Exception {
        Harness h = new Harness();
        try {
            int source = createEntity(h.world, 10, 20, 0);
            var animations = h.world.getMapper(TiledAnimationComponent.class);
            var live = animations.create(source);
            live.animationId = 42;
            live.frameIndex = 1;
            live.frameElapsedMs = 217;
            live.appliedFrameAssetId = 99;
            h.world.process();
            h.selection.selectOnly(source);
            Assert.assertTrue(h.clipboard.copySelection());
            var snapshot = h.content.graph().entries().get(0).initializer().toSnapshotData(1);
            Assert.assertEquals(Integer.valueOf(42), snapshot.tileAnimationId);
            var restored = new games.pixscape.studio.history.initializer.GenericEntityInitializer(h.world)
                    .applySnapshotData(snapshot);
            Assert.assertEquals(snapshot.tileAnimationId, restored.toSnapshotData(1).tileAnimationId);
            live.animationId = 77;
            Assert.assertTrue(h.clipboard.paste());
            h.world.process();
            var copy = animations.get(h.selection.getFirstSelectedEntityId());
            Assert.assertNotNull("missing Tiled animation", copy);
            Assert.assertEquals(42, copy.animationId);
            Assert.assertEquals(0, copy.frameIndex);
            Assert.assertEquals(0, copy.frameElapsedMs);
            Assert.assertEquals(-1, copy.appliedFrameAssetId);
        } finally {
            h.world.dispose();
        }
    }

    @Test
    public void equalEntityAndStableIdsAcrossWorldsNeverResolveExternalLinks() throws Exception {
        Harness a = new Harness();
        Harness b = new Harness(a);
        try {
            int one = gameObjectMember(a.world, 101, -1, 7, 9, 3);
            int two = gameObjectMember(a.world, 102, -1, 9, 11, 4);
            Assert.assertEquals(one, gameObjectMember(b.world, 101, -1, 1, 1, 1));
            Assert.assertEquals(two, gameObjectMember(b.world, 102, -1, 2, 2, 2));
            var props = a.world.getMapper(CustomPropertiesComponent.class);
            props.create(one).properties = new PropertySet().putObjectStableId("next", 102);
            props.create(two).properties = new PropertySet().putObjectStableId("next", 101);
            a.world.process();
            b.world.process();
            a.selection.selectOnly(one);
            a.selection.selectAdd(two);
            Assert.assertTrue(a.clipboard.copySelection());
            props.get(one).properties.putObjectStableId("next", 500);
            Assert.assertFalse(a.clipboard.copySelection());
            Assert.assertTrue(b.clipboard.paste());
            b.world.process();
            var roots = b.selection.getSelectionSnapshot();
            Assert.assertEquals(2, roots.size);
            for (int i = 0; i < roots.size; i++) {
                int pasted = roots.get(i);
                int link = b.world.getMapper(CustomPropertiesComponent.class).get(pasted)
                        .properties.getObjectStableId("next", -1);
                Assert.assertEquals(b.identities.getStableId(roots.get(1 - i)), link);
                Assert.assertTrue(link >= 1000);
            }
            Assert.assertEquals(1, countEntitiesAt(b.world, 7, 9));
            Assert.assertEquals(1, countEntitiesAt(b.world, 9, 11));
        } finally {
            a.world.dispose();
            b.world.dispose();
        }
    }

    @Test
    public void deletedAndLockedLayerDoNotConsumeTheNextStep() throws Exception {
        Harness h = new Harness();
        try {
            int source = createEntity(h.world, 4, 8, 0);
            int removed = h.addLayer(1, false);
            h.selection.selectOnly(source);
            Assert.assertTrue(h.clipboard.copySelection());
            h.selection.setActivelayerId(removed);
            h.world.delete(removed);
            h.world.process();
            Assert.assertFalse(h.clipboard.paste());
            h.selection.setActivelayerId(h.classicLayer);
            h.layers.setLayerLocked(h.classicLayer, true);
            Assert.assertFalse(h.clipboard.paste());
            Assert.assertEquals(0, h.history.getCursor());
            Assert.assertEquals(1000, h.sceneMeta.nextEntityStableId);
            h.layers.setLayerLocked(h.classicLayer, false);
            Assert.assertTrue(h.clipboard.paste());
            h.world.process();
            Assert.assertEquals(1, countEntitiesAt(h.world, 20, -8));
        } finally {
            h.world.dispose();
        }
    }

    @Test
    public void failedSecondCreationRollsBackAndKeepsRedoAndTheFirstStep() throws Exception {
        Harness h = new Harness();
        try {
            int root = gameObject(h.world, 100, -1, 8, 24, 0, 1, 1, "");
            gameObjectMember(h.world, 200, 100, 2, 3, 2);
            h.world.process();
            h.selection.selectOnly(root);
            Assert.assertTrue(h.clipboard.copySelection());
            Assert.assertTrue(h.clipboard.paste());
            h.world.process();
            h.history.undo();
            h.world.process();
            h.selection.selectOnly(root);
            Assert.assertTrue(h.clipboard.copySelection());
            int count = countAll(h.world);
            long revision = h.history.getMutationRevision();
            var canvas = (DiagnosticCanvas) h.canvas;
            canvas.failAfter = 2;
            Assert.assertFalse(h.clipboard.paste());
            h.world.process();
            Assert.assertEquals("Injected creation failure", canvas.diagnostic);
            Assert.assertEquals(count, countAll(h.world));
            Assert.assertEquals(root, h.selection.getFirstSelectedEntityId());
            Assert.assertTrue(h.history.canRedo());
            Assert.assertEquals(revision, h.history.getMutationRevision());
            Assert.assertTrue(h.clipboard.paste());
            h.world.process();
            Assert.assertEquals(1, countEntitiesAt(h.world, 24, 8));
            Assert.assertEquals(count + 2, countAll(h.world));
        } finally {
            h.world.dispose();
        }
    }

    @Test
    public void deferredLightRejectsChangedCopyLayerOrDetachedContextAndOnlyRunsOnce() throws Exception {
        Harness h = new Harness();
        try {
            int source = createEntity(h.world, 12, 12, 0);
            h.world.getMapper(PointLightComponent.class).create(source).enabled = true;
            h.history.historyIds().ensureForEntity(source);
            h.world.process();
            h.selection.selectOnly(source);
            h.sceneMeta.forwardLighting = h.sceneMeta.lightingEnabled = true;
            var confirm = new java.util.concurrent.atomic.AtomicReference<Runnable>();
            h.history.configureSceneLighting(h.world, h.sceneMeta, confirm::set);
            Assert.assertTrue(h.clipboard.copySelection());
            Assert.assertFalse(h.clipboard.paste());
            Assert.assertTrue(h.clipboard.copySelection());
            confirm.get().run();
            Assert.assertFalse(h.clipboard.paste());
            h.selection.setActivelayerId(-1);
            confirm.get().run();
            h.selection.setActivelayerId(h.classicLayer);
            h.selection.selectOnly(source);
            Assert.assertFalse(h.clipboard.paste());
            var context = h.canvas.getSceneEditorContext();
            var count = SceneEditorContext.class.getDeclaredField("attachCount");
            count.setAccessible(true);
            count.setInt(context, context.attachCount() + 1);
            confirm.get().run();
            Assert.assertEquals(0, h.history.getCursor());
            Assert.assertTrue(h.sceneMeta.forwardLighting);
            Assert.assertFalse(h.clipboard.paste());
            confirm.get().run();
            confirm.get().run();
            h.world.process();
            Assert.assertEquals(1, h.history.getCursor());
            Assert.assertEquals(1, countEntitiesAt(h.world, 28, -4));
            Assert.assertFalse(h.sceneMeta.forwardLighting);
        } finally {
            h.world.dispose();
        }
    }

    @Test
    public void crossSceneHierarchyRebuildsJointAfterPhysicsRefusalAndSourceDisposal() throws Exception {
        Harness a = new Harness();
        Harness b = new Harness(a);
        try {
            int root = gameObject(a.world, 100, -1, 15, 22, 0, 1, 1, "");
            int nested = gameObject(a.world, 200, 100, 5, 6, 0, 1, 2, "");
            int left = gameObjectMember(a.world, 300, 200, 1, 2, 3);
            int right = gameObjectMember(a.world, 400, 200, 3, 4, 4);
            for (int entity : new int[]{left, right}) {
                a.world.getMapper(PhysicsBodyComponent.class).create(entity);
                a.world.getMapper(PhysicsShapesComponent.class).create(entity).shapes.add(physicsShape(700 + entity));
            }
            int joint = a.world.create();
            var base = a.world.getMapper(PhysicsJointComponent.class).create(joint);
            base.type = PhysicsJointComponent.TYPE_DISTANCE;
            base.aEid = left;
            base.bEid = right;
            a.world.getMapper(PhysicsDistanceJointComponent.class).create(joint).lengthM = 2;
            a.world.process();
            a.selection.selectOnly(root);
            a.selection.selectAdd(nested);
            Assert.assertTrue(a.clipboard.copySelection());
        } finally {
            a.world.dispose();
        }
        try {
            b.sceneMeta.physicsEnabled = false;
            Assert.assertFalse(b.clipboard.paste());
            Assert.assertFalse(b.sceneMeta.physicsEnabled);
            Assert.assertEquals(1000, b.sceneMeta.nextEntityStableId);
            b.sceneMeta.physicsEnabled = true;
            Assert.assertTrue(b.clipboard.paste());
            b.world.process();
            int parent = b.selection.getFirstSelectedEntityId();
            Assert.assertEquals(1, b.selection.getSelectionSnapshot().size);
            Assert.assertEquals(1, countEntitiesAt(b.world, 15, 22));
            int nested = findMemberOf(b.world, parent);
            Assert.assertEquals(5, b.world.getMapper(TransformComponent.class).get(nested).x, 0);
            var joint = b.world.getMapper(PhysicsJointComponent.class).get(onlyJointOtherThan(b.world, -1));
            Assert.assertTrue(isMemberOf(b.world, joint.aEid, nested));
            Assert.assertTrue(isMemberOf(b.world, joint.bEid, nested));
            Assert.assertNotEquals(joint.aEid, joint.bEid);
            var shapes = b.world.getMapper(PhysicsShapesComponent.class);
            int shape = shapes.get(joint.aEid).shapes.first().physicsShapeId;
            Assert.assertTrue(shape > 0 && shape < 700);
            Assert.assertNotEquals(shape, shapes.get(joint.bEid).shapes.first().physicsShapeId);
            b.history.undo();
            b.world.process();
            b.history.redo();
            b.world.process();
            joint = b.world.getMapper(PhysicsJointComponent.class).get(onlyJointOtherThan(b.world, -1));
            Assert.assertEquals(shape, shapes.get(joint.aEid).shapes.first().physicsShapeId);
        } finally {
            b.world.dispose();
        }
    }

    private static int createEntity(World world, float x, float y, int layerIndex) {
        int entity = world.create();
        TransformComponent transform = world.getMapper(TransformComponent.class).create(entity);
        transform.x = x;
        transform.y = y;
        EntityIndexComponent index = world.getMapper(EntityIndexComponent.class).create(entity);
        index.layerIndex = layerIndex;
        index.zIndex = 1;
        return entity;
    }

    private static int gameObject(
            World world, int stableId, int parentStableId, float x, float y,
            float rotation, float scale, int z, String sourceAssetId) {
        int entity = gameObjectMember(world, stableId, parentStableId, x, y, z);
        TransformComponent transform = world.getMapper(TransformComponent.class).get(entity);
        transform.rotationRad = rotation;
        transform.scaleX = scale;
        transform.scaleY = scale;
        world.getMapper(GameObjectComponent.class).create(entity).sourceAssetId = sourceAssetId;
        return entity;
    }

    private static int gameObjectMember(
            World world, int stableId, int parentStableId, float x, float y, int z) {
        int entity = createEntity(world, x, y, 0);
        world.getMapper(EntityIndexComponent.class).get(entity).zIndex = z;
        world.getMapper(PixscapeIdentityComponent.class).create(entity).stableId = stableId;
        if (parentStableId >= 0) {
            world.getMapper(GameObjectMemberComponent.class).create(entity)
                    .parentStableId = parentStableId;
        }
        return entity;
    }

    private static int findMemberOf(World world, int rootEntityId) {
        PixscapeIdentityComponent root = world.getMapper(PixscapeIdentityComponent.class)
                .getSafe(rootEntityId, null);
        if (root == null) return -1;
        com.artemis.utils.IntBag members = world.getAspectSubscriptionManager()
                .get(Aspect.all(GameObjectMemberComponent.class)).getEntities();
        for (int i = 0; i < members.size(); i++) {
            int entityId = members.get(i);
            if (world.getMapper(GameObjectMemberComponent.class)
                    .get(entityId).parentStableId == root.stableId) {
                return entityId;
            }
        }
        return -1;
    }

    private static boolean isMemberOf(World world, int entityId, int rootEntityId) {
        PixscapeIdentityComponent root = world.getMapper(PixscapeIdentityComponent.class)
                .getSafe(rootEntityId, null);
        GameObjectMemberComponent member = world.getMapper(GameObjectMemberComponent.class)
                .getSafe(entityId, null);
        return root != null && member != null && member.parentStableId == root.stableId;
    }

    private static int onlyJointOtherThan(World world, int sourceJoint) {
        IntBag joints = world.getAspectSubscriptionManager().get(
                Aspect.all(PhysicsJointComponent.class)).getEntities();
        int result = -1;
        for (int i = 0; i < joints.size(); i++) {
            int entityId = joints.get(i);
            if (entityId == sourceJoint) continue;
            Assert.assertEquals(-1, result);
            result = entityId;
        }
        Assert.assertTrue(result >= 0);
        return result;
    }

    private static int findByStableId(World world, int stableId) {
        IntBag identities = world.getAspectSubscriptionManager()
                .get(Aspect.all(PixscapeIdentityComponent.class)).getEntities();
        for (int i = 0; i < identities.size(); i++) {
            int entityId = identities.get(i);
            if (world.getMapper(PixscapeIdentityComponent.class).get(entityId).stableId == stableId) {
                return entityId;
            }
        }
        return -1;
    }

    private static int physicalEntity(World world, int layerIndex, boolean circleCollision) {
        int entity = createEntity(world, 0f, 0f, layerIndex);
        world.getMapper(PhysicsBodyComponent.class).create(entity);
        PhysicsShapesComponent shapes = world.getMapper(PhysicsShapesComponent.class).create(entity);
        PhysicsShapeData shape = new PhysicsShapeData();
        shape.physicsShapeId = 100 + entity;
        shape.geometry = new PhysicsGeometryData();
        shape.geometry.shapeType = circleCollision
                ? PhysicsGeometryData.SHAPE_CIRCLE
                : PhysicsGeometryData.SHAPE_BOX;
        shapes.shapes.add(shape);
        return entity;
    }

    private static PhysicsShapeData physicsShape(int id) {
        PhysicsShapeData shape = new PhysicsShapeData();
        shape.physicsShapeId = id;
        shape.geometry = new PhysicsGeometryData();
        shape.geometry.shapeType = PhysicsGeometryData.SHAPE_BOX;
        shape.geometry.halfWidth = 1f;
        shape.geometry.halfHeight = 1f;
        return shape;
    }

    private static boolean hasCircleCollision(PhysicsShapesComponent shapes) {
        for (PhysicsShapeData shape : shapes.shapes) {
            if (shape != null && shape.geometry.shapeType == PhysicsGeometryData.SHAPE_CIRCLE) {
                return true;
            }
        }
        return false;
    }

    private static int countAll(World world) {
        return world.getAspectSubscriptionManager().get(Aspect.all()).getEntities().size();
    }

    private static int countEntitiesAt(World world, float x, float y) {
        com.artemis.utils.IntBag entities = world.getAspectSubscriptionManager()
                .get(Aspect.all(TransformComponent.class, EntityIndexComponent.class))
                .getEntities();
        int count = 0;
        int[] data = entities.getData();
        for (int i = 0; i < entities.size(); i++) {
            TransformComponent transform = world.getMapper(TransformComponent.class)
                    .getSafe(data[i], null);
            if (transform != null && transform.x == x && transform.y == y) count++;
        }
        return count;
    }

    private static final class Harness {
        final World world = new World(new WorldConfigurationBuilder()
                .with(new WorldSerializationManager(), new DirtyTrackerSystem(32),
                        new GameObjectHierarchySystem(32))
                .build());
        final HistoryManager history = new HistoryManager(32);
        final SceneMeta sceneMeta;
        final IdentityRegistry identities = new IdentityRegistry();
        final PhysicsService physicsService;
        final LayerService layers;
        final SelectionService selection;
        final WorldCanvas canvas;
        final ClipboardService clipboard;
        final SceneClipboard content;
        final int classicLayer;

        Harness() throws Exception {
            this(games.pixscape.studio.document.EditorDocumentType.SCENE);
        }

        Harness(games.pixscape.studio.document.EditorDocumentType documentType) throws Exception {
            this(documentType, null);
        }

        Harness(Harness source) throws Exception {
            this(games.pixscape.studio.document.EditorDocumentType.SCENE, source);
        }

        Harness(games.pixscape.studio.document.EditorDocumentType documentType, Harness source) throws Exception {
            ProjectConfig config = source == null ? new ProjectConfig() : ProjectConfig.getInstance();
            config.createSceneMeta(source == null ? "Main" : "Other");
            ProjectConfig.setInstance(config);
            sceneMeta = config.getCurrentSceneMeta();
            sceneMeta.physicsEnabled = true;
            sceneMeta.nextEntityStableId = 1_000;
            identities.bind(world, sceneMeta);
            identities.rebuild();
            physicsService = new PhysicsService(world, null, sceneMeta);
            layers = new LayerService(world, null, history.historyIds(), identities, documentType);
            classicLayer = addLayer(0, false);
            selection = new SelectionService(world, layers);
            selection.setActivelayerId(classicLayer);
            canvas = newTestCanvas(
                    world, selection, history, layers, physicsService);
            content = source == null ? new SceneClipboard() : source.content;
            clipboard = new ClipboardService(canvas, identities, content);
        }

        int addLayer(int index, boolean spatialEnabled) {
            int entity = world.create();
            LayerComponent layer = world.getMapper(LayerComponent.class).create(entity);
            layer.layerIndex = index;
            layer.spatialEnabled = spatialEnabled;
            world.getMapper(LayerMetaComponent.class).create(entity);
            world.process();
            return entity;
        }
    }

    private static final class DiagnosticCanvas extends WorldCanvas {
        String diagnostic;
        int failAfter;

        @Override
        public void requestParticleRuntimeAvailabilityRefreshIfParticleEntity(SceneEditorContext context, int entity) {
            if (--failAfter == 0) {
                throw new IllegalStateException("Injected creation failure");
            }
        }

        private DiagnosticCanvas() {
            super(null, null, null, null);
        }

        @Override
        public void showCompositionDiagnostic(String message) {
            diagnostic = message;
        }
    }

    private static WorldCanvas newTestCanvas(
            World world,
            SelectionService selection,
            HistoryManager history,
            LayerService layers,
            PhysicsService physicsService) throws Exception {
        Unsafe unsafe = getUnsafe();
        WorldCanvas canvas = (WorldCanvas) unsafe.allocateInstance(DiagnosticCanvas.class);
        SceneEditorContext context = (SceneEditorContext) unsafe.allocateInstance(SceneEditorContext.class);
        setFieldUnsafe(unsafe, context, "world", world);
        setFieldUnsafe(unsafe, context, "documentType", layers.documentType());
        setFieldUnsafe(unsafe, context, "sceneIdentity", ProjectConfig.getInstance().canonicalSceneTagCurrent());
        setFieldUnsafe(unsafe, context, "active", true);
        setFieldUnsafe(unsafe, context, "sceneMeta", ProjectConfig.getInstance().getCurrentSceneMeta());
        setFieldUnsafe(unsafe, context, "selectionService", selection);
        setFieldUnsafe(unsafe, context, "historyManager", history);
        setFieldUnsafe(unsafe, context, "layerService", layers);
        setFieldUnsafe(unsafe, canvas, "sceneEditorContext", context);
        setFieldUnsafe(unsafe, canvas, "physicsService", physicsService);
        setFieldUnsafe(unsafe, canvas, "sceneBindings", new java.util.IdentityHashMap<>());
        return canvas;
    }

    private static Unsafe getUnsafe() throws Exception {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }

    private static void setFieldUnsafe(
            Unsafe unsafe, Object target, String fieldName, Object value) throws Exception {
        Field field = (target instanceof WorldCanvas ? WorldCanvas.class : target.getClass()).getDeclaredField(fieldName);
        field.setAccessible(true);
        if (field.getType() == boolean.class) {
            unsafe.putBoolean(target, unsafe.objectFieldOffset(field), (Boolean) value);
        } else {
            unsafe.putObject(target, unsafe.objectFieldOffset(field), value);
        }
    }
}
