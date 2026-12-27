package games.pixscape.studio.history.commands;

import games.pixscape.runtime.component.SurfaceLightingComponent;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;

import com.artemis.World;
import com.artemis.WorldConfigurationBuilder;
import com.artemis.managers.WorldSerializationManager;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.utils.GdxNativesLoader;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.physics.*;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.loading.SceneLoader;
import games.pixscape.runtime.service.Box2dWorldService;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.system.Box2dSyncSystem;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.initializer.GameObjectRootInitializer;
import games.pixscape.studio.history.initializer.GenericEntityInitializer;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import games.pixscape.studio.service.zorder.LayerLogicalOrderService;
import org.junit.Test;

import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class MoveItemsCommandTest {
    @Test
    public void spatialSubtreeMoveRejectsOrdinaryLayerWithoutChangingSelectionOrHistory() {
        try (F f = new F()) {
            int group = f.root(0, 0), nested = f.root(1, 0), actor = f.root(1, 0);
            f.attach(nested, group, 0);
            f.attach(actor, nested, 0);
            f.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).create(actor);
            f.world.getMapper(LayerComponent.class).get(f.context.layerService().getLayerEntity(0)).spatialEnabled = true;
            f.publish();
            f.context.selectionService().selectOnly(actor);
            var history = f.context.historyManager();
            int stable = f.meta.nextEntityStableId;
            long nextHistory = history.historyIds().allocateHistoryId();
            var pose = f.pose(group);
            var refusal = f.result(1, 0, 0, group);
            assertFalse(refusal.accepted());
            assertTrue(refusal.refusal().contains("Spatial actor layer"));
            assertEquals(stable, f.meta.nextEntityStableId);
            assertEquals(nextHistory + 1, history.historyIds().allocateHistoryId());
            assertEquals(pose, f.pose(group));
            assertEquals(IntArray.with(actor), f.context.selectionService().getSelectionSnapshot());
            assertFalse(history.canUndo());
            assertFalse(history.canRedo());
            // The selected descendant's stored layer is historical; Add Spatial uses the root.
            assertNull(ToggleSpatialActorCommand.activationRejection(f.world, nested));
            f.execute(f.prepare(0, 0, 0, actor));
            history.undo();
            f.publish();
            long revision = history.getMutationRevision();
            assertFalse(f.result(1, 0, 0, group).accepted());
            assertTrue(history.canRedo());
            assertEquals(revision, history.getMutationRevision());
            var spatialLayer = f.world.getMapper(LayerComponent.class).get(f.context.layerService().getLayerEntity(0));
            spatialLayer.spatialEnabled = false;
            history.redo();
            assertTrue(history.canRedo());
            assertEquals(revision, history.getMutationRevision());
            spatialLayer.spatialEnabled = true;
            history.redo();
            assertEquals(0, f.parent(actor));
        }
    }

    @Test
    public void detachingInheritedVisualToOrdinaryLayerKeepsDormantRepresentation() {
        try (F f = new F()) {
            int parent = f.root(0, 0), middle = f.root(1, 0), visual = f.sprite(1, 0);
            f.attach(middle, parent, 0);
            f.attach(visual, middle, 0);
            f.world.getMapper(LayerComponent.class).get(f.context.layerService().getLayerEntity(0)).spatialEnabled = true;
            f.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).create(parent);
            games.pixscape.runtime.spatial.SpatialRectangleTestData.setHeight(
                    f.world.getMapper(SpatialRepresentationComponent.class).create(visual), 2f);
            f.publish();
            f.execute(f.prepare(1, 0, 0, middle));
            for (int cycle = 0; cycle < 3; cycle++) {
                assertEquals(0, f.parent(middle));
                assertEquals(1, f.index(middle).layerIndex);
                assertEquals(2, f.world.getMapper(SpatialRepresentationComponent.class).get(visual).rectangles.staticRectangle.height, 0);
                f.context.historyManager().undo();
                f.publish();
                assertEquals(f.stable(parent), f.parent(middle));
                f.context.historyManager().redo();
                f.publish();
            }
        }
    }

    @Test
    public void tileLayerTransferPreservesContentWorldPosePhysicsAndSurvivesSourceLayerDeletion() {
        try (F f = new F()) {
            int from = f.map(), to = f.map(), tiles = f.tileLayer(from);
            f.index(to).layerIndex = 1;
            f.t(from).x = 130;
            f.t(to).x = -45;
            f.t(tiles).x = 12.5f;
            var tiled = f.world.getMapper(TiledLayerComponent.class).get(tiles);
            var paint = new games.pixscape.studio.service.tiled.TiledPaintService();
            paint.setActiveTileAssetId(404);
            paint.paintTile(tiled, 2, 3);
            var blocks = f.world.getMapper(games.pixscape.runtime.component.spatial.SpatialBlocksComponent.class).create(tiles);
            var block = new games.pixscape.runtime.spatial.SpatialBlockData();
            block.id = blocks.allocateNextSpatialBlockId();
            block.x = 2;
            block.y = 3;
            block.width = block.depth = 1;
            block.altitude = 4;
            block.height = 6;
            blocks.blocks.add(block);
            f.physics.ensurePhysics(tiles);
            f.world.getMapper(PhysicsBodyComponent.class).get(tiles).type = PhysicsBodyComponent.STATIC;
            f.publish();
            var body = f.world.getMapper(PhysicsRuntimeBodyComponent.class).get(tiles).body;
            var bodyPosition = body.getPosition().cpy();
            var pose = f.pose(tiles);
            var gridOrigin = new Vector2(tiled.data.originX, tiled.data.originY);
            int stable = f.stable(tiles);
            int fromStable = f.stable(from);
            int toStable = f.stable(to);
            var history = f.context.historyManager();
            f.execute(f.prepare(1, to, 0, tiles));
            for (int cycle = 0; cycle < 3; cycle++) {
                f.publish();
                assertEquals(toStable, f.parent(tiles));
                assertEquals(pose, f.pose(tiles));
                assertEquals(gridOrigin, new Vector2(tiled.data.originX, tiled.data.originY));
                assertEquals(bodyPosition, body.getPosition());
                assertSame(body, f.world.getMapper(PhysicsRuntimeBodyComponent.class).get(tiles).body);
                assertEquals(stable, f.stable(tiles));
                assertSame(block, blocks.blocks.first());
                assertEquals(404, tiled.data.getTile(2, 3));
                history.undo();
                f.publish();
                assertEquals(fromStable, f.parent(tiles));
                assertEquals(pose, f.pose(tiles));
                history.redo();
            }
            int sourceLayer = f.context.layerService().getLayerEntity(0);
            history.execute(new DeleteLayerCommand(f.context.layerService(), sourceLayer, null));
            f.publish();
            assertEquals(-1, f.context.identityRegistry().findByStableId(fromStable));
            assertEquals(tiles, f.context.identityRegistry().findByStableId(stable));
            assertEquals(toStable, f.parent(tiles));
            f.context.selectionService().setTiledMapEditingTarget(tiles, games.pixscape.studio.service.SelectionService.SelectionSource.TREE);
            assertEquals(tiles, f.context.selectionService().getTiledMapEditingTargetEntityId());
            assertEquals(f.context.layerService().getLayerEntity(0), f.context.selectionService().getActivelayerId());
            history.undo();
            f.publish();
            history.undo();
            f.publish();
            assertEquals(fromStable, f.parent(tiles));
            assertEquals(pose, f.pose(tiles));
        }
    }

    @Test
    public void tileTransferRejectsIncompatibleOrChangedMapBeforeMutation() {
        try (F f = new F()) {
            int from = f.map(), to = f.map(), tiles = f.tileLayer(from);
            f.publish();
            var target = f.world.getMapper(TiledMapComponent.class).get(to);
            var plan = f.prepare(0, to, 0, tiles);
            int nextId = f.meta.nextEntityStableId;
            target.tileWidth++;
            assertFalse(f.result(0, to, 0, tiles).accepted());
            assertFalse(plan.isCurrent());
            f.execute(plan);
            assertEquals(0, f.context.historyManager().getCursor());
            assertEquals(f.stable(from), f.parent(tiles));
            assertEquals(nextId, f.meta.nextEntityStableId);
            target.tileWidth--;
            target.width++;
            assertFalse(f.result(0, to, 0, tiles).accepted());
            target.width--;
            target.projection = games.pixscape.runtime.tiled.TiledProjection.ORTHO;
            assertFalse(f.result(0, to, 0, tiles).accepted());
        }
    }

    @Test
    public void tileTransferRequiresSpatialDepthLayersToRemainOnOneMap() {
        try (F f = new F()) {
            int from = f.map(), to = f.map(), first = f.tileLayer(from), second = f.tileLayer(from);
            for (int layer : new int[]{first, second}) {
                var tiled = f.world.getMapper(TiledLayerComponent.class).get(layer);
                tiled.spatialEnabled = tiled.data.spatialEnabled = true;
            }
            f.publish();
            assertFalse(f.result(0, to, 0, first).accepted());
            f.execute(f.prepare(0, to, 0, first, second));
            for (int cycle = 0; cycle < 3; cycle++) {
                assertEquals(f.stable(to), f.parent(first));
                assertEquals(f.stable(to), f.parent(second));
                f.context.historyManager().undo();
                assertEquals(f.stable(from), f.parent(first));
                assertEquals(f.stable(from), f.parent(second));
                f.context.historyManager().redo();
            }
        }
    }

    @Test
    public void missingAnchorNeverAppendsButAMovingSiblingKeepsItsOriginalGap() {
        try (F f = new F()) {
            int a = f.sprite(0, 20), b = f.sprite(0, 10), other = f.sprite(1, 0);
            f.publish();
            int layer = f.stable(f.context.layerService().getLayerEntity(0));
            var sources = List.of(f.stable(a));
            assertFalse(ItemMovePreparation.prepareDrop(f.document, sources, layer, 0, f.stable(other), false).accepted());
            assertFalse(ItemMovePreparation.prepareRelative(f.document, sources, layer, 0, -1, true).accepted());
            var plan = ItemMove.prepare(f.document, sources, layer, 0, f.stable(a), true);
            assertTrue(plan.projection().changes().isEmpty());
            assertEquals(20, f.z(a));
            assertEquals(10, f.z(b));
            assertFalse(f.context.historyManager().canUndo());
        }
    }

    @Test
    public void explicitMoveProjectsPromotionAndRejectsAnUnpublishedAncestorChange() {
        try (F f = new F()) {
            int parent = f.sprite(0, 3), child = f.sprite(0, 1);
            f.publish();
            var plan = ItemMove.prepare(f.document, List.of(f.stable(child)), 0, f.stable(parent), 0, false);
            var view = plan.projection();
            assertTrue(view.matches(f.document, false));
            assertFalse(f.world.getMapper(GameObjectComponent.class).has(parent));
            var history = f.context.historyManager();
            history.execute(plan.command());
            assertTrue(view.matches(f.document, true));
            f.publish();
            assertTrue(view.matches(f.document, true));
            var tr = f.world.getMapper(TransformComponent.class).get(parent);
            float old = tr.x;
            tr.x += 8;
            assertFalse(view.matches(f.document, true));
            tr.x = old;
            history.undo();
            assertTrue(view.matches(f.document, false));
            assertFalse(f.world.getMapper(GameObjectComponent.class).has(parent));
            f.publish();
            history.redo();
            assertTrue(view.matches(f.document, true));
        }
    }

    @Test
    public void dropDefersConversionAndMovesOverlappingSelectionOnlyOnce() {
        try (F f = new F()) {
            int owner = f.root(0, 0), parent = f.root(1, 0), group = f.root(0, 1);
            int child = f.sprite(0, 0), other = f.sprite(0, 3);
            f.attach(parent, owner, 0);
            f.attach(child, group, 0);
            f.world.getMapper(SpatialFootprintComponent.class).create(owner);
            int layer = f.context.layerService().getLayerEntity(0);
            f.world.getMapper(LayerComponent.class).get(layer).spatialEnabled = true;
            var surfaces = f.world.getMapper(SurfaceLightingComponent.class);
            surfaces.create(child).surface = SurfaceLightingComponent.Surface.GROUND;
            surfaces.create(other).surface = SurfaceLightingComponent.Surface.GROUND;
            f.publish();
            var history = f.context.historyManager();
            var pose = f.pose(other);
            int z = f.z(other);
            var hover = ItemMovePreparation.prepareDrop(f.document,
                    List.of(f.stable(group), f.stable(child), f.stable(other)), f.stable(layer),
                    f.stable(parent), 0, false);
            assertTrue(hover.refusal(), hover.accepted());
            var sources = List.of(f.stable(group), f.stable(child), f.stable(other));
            assertFalse(ItemMovePreparation.prepareRelative(f.document, sources, f.stable(layer),
                    f.stable(parent), 0, false).accepted());
            assertFalse(hover.move().isCurrent());
            long before = history.historyIds().allocateHistoryId();
            var projected = ItemMove.prepare(f.document, sources, 0, f.stable(parent), 0, false).projection();
            assertEquals(2, projected.roots().size());
            assertEquals(3, projected.branch().size());
            assertTrue(projected.branch().get(f.stable(child)).convert());
            assertTrue(projected.branch().get(f.stable(other)).initializes());
            assertTrue(projected.matches(f.document, false));
            assertEquals(before + 1, history.historyIds().allocateHistoryId());
            var plan = (SpatialLightingTransaction) ItemMove.finish(hover.move());
            assertEquals(2, plan.visuals().size());
            assertEquals(0, f.parent(group));
            assertEquals(z, f.z(other));
            assertFalse(history.canUndo());
            history.execute(plan);
            assertTrue(projected.matches(f.document, true));
            assertEquals(1, history.getCursor());
            assertEquals(f.stable(parent), f.parent(group));
            assertEquals(f.stable(parent), f.parent(other));
            assertEquals(f.stable(group), f.parent(child));
            assertEquals(SurfaceLightingComponent.Surface.SPRITE, surfaces.get(child).surface);
            assertEquals(SurfaceLightingComponent.Surface.SPRITE, surfaces.get(other).surface);
            assertEquals(pose.x(), f.pose(other).x(), .001f);
            history.undo();
            assertEquals(0, f.parent(group));
            assertEquals(0, f.parent(other));
            assertEquals(z, f.z(other));
            assertEquals(pose, f.pose(other));
            assertEquals(SurfaceLightingComponent.Surface.GROUND, surfaces.get(child).surface);
            assertFalse(f.world.getMapper(SpatialRepresentationComponent.class).has(child));
            history.redo();
            assertEquals(f.stable(parent), f.parent(other));
            assertEquals(SurfaceLightingComponent.Surface.SPRITE, surfaces.get(child).surface);
        }
    }

    @Test
    public void movingGroundBelowAnInheritedOwnerRejectsTheWholeBatchEvenAfterPreparation() {
        try (F f = new F()) {
            int owner = f.root(0, 0), parent = f.root(1, 0), group = f.root(0, 1);
            int child = f.sprite(0, 0), other = f.sprite(0, 3);
            f.attach(parent, owner, 0);
            f.attach(child, group, 0);
            f.world.getMapper(SpatialFootprintComponent.class).create(owner);
            f.world.getMapper(LayerComponent.class).get(f.context.layerService().getLayerEntity(0)).spatialEnabled = true;
            f.publish();
            var prepared = f.prepare(0, parent, 0, group, other);
            f.world.getMapper(SurfaceLightingComponent.class).create(child).surface = SurfaceLightingComponent.Surface.GROUND;
            var refusal = f.result(0, parent, 0, group, other);
            assertFalse(refusal.accepted());
            assertTrue(refusal.refusal(), refusal.refusal().contains("Ground"));
            assertFalse(prepared.validateExecution());
            f.execute(prepared);
            assertEquals(0, f.parent(group));
            assertEquals(0, f.parent(other));
            assertFalse(f.world.getMapper(SpatialRepresentationComponent.class).has(child));
            assertEquals(0, f.context.historyManager().getCursor());
        }
    }

    @Test
    public void attachingVisualSubtreeInitializesOnlyMissingRepresentationsInTheMoveHistory() {
        try (F f = new F()) {
            int owner = f.root(0, 0), parent = f.root(1, 0), group = f.root(0, 1), child = f.sprite(0, 0);
            f.attach(parent, owner, 0);
            f.attach(child, group, 0);
            f.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).create(owner);
            f.world.getMapper(LayerComponent.class).get(f.context.layerService().getLayerEntity(0)).spatialEnabled = true;
            f.publish();
            var representations = f.world.getMapper(games.pixscape.runtime.component.spatial.SpatialRepresentationComponent.class);
            assertFalse(representations.has(child));
            f.execute(f.prepare(0, parent, 0, group));
            for (int cycle = 0; cycle < 3; cycle++) {
                assertTrue(representations.has(child));
                assertFalse(representations.has(group));
                assertEquals(1, representations.get(child).rectangles.staticRectangle.height, 0);
                f.context.historyManager().undo();
                f.publish();
                assertFalse(representations.has(child));
                f.context.historyManager().redo();
                f.publish();
            }
        }
    }

    @Test
    public void tiledDragPreparationAllowsSceneMovesAndLayerOrderButRejectsGenericOwnership() {
        try (F f = new F()) {
            int map = f.map(), tiles = f.tileLayer(map), generic = f.root(0, 5);
            f.publish();
            assertFalse(f.result(0, generic, 0, map).accepted());
            assertFalse(f.result(0, map, 0, generic).accepted());
            assertFalse(f.result(0, tiles, 0, generic).accepted());
            assertFalse(f.result(1, 0, 0, tiles).accepted());
            assertTrue(f.result(0, map, 0, tiles).accepted());
            f.execute(f.prepare(1, 0, 0, map));
            assertEquals(1, f.index(map).layerIndex);
            assertEquals(1, f.index(tiles).layerIndex);
            assertEquals(f.stable(map), f.parent(tiles));
            for (int i = 0; i < 3; i++) {
                f.context.historyManager().undo();
                assertEquals(0, f.index(map).layerIndex);
                assertEquals(0, f.index(tiles).layerIndex);
                f.context.historyManager().redo();
                assertEquals(1, f.index(map).layerIndex);
                assertEquals(1, f.index(tiles).layerIndex);
                assertEquals(f.stable(map), f.parent(tiles));
            }
        }
    }

    @Test
    public void tiledTranslationMovesNativeCollisionBodyAndGridWithUndoAndRejectsRigidRotation() {
        try (F f = new F()) {
            int map = f.map(), tiles = f.tileLayer(map);
            f.physics.ensurePhysics(tiles);
            f.world.getMapper(PhysicsBodyComponent.class).get(tiles).type = PhysicsBodyComponent.STATIC;
            f.publish();
            var body = f.world.getMapper(PhysicsRuntimeBodyComponent.class).get(tiles).body;
            var grid = f.world.getMapper(TiledLayerComponent.class).get(tiles).data;
            float x = body.getPosition().x;
            float gridX = grid.originX;
            var history = f.context.historyManager();
            var before = EditTransformCommand.Snapshot.capture(f.t(map));
            history.execute(new EditTransformCommand(f.world, history.historyIds(), map, TransformOp.MOVE,
                    before, before.withX(f.t(map).x + 125.5f)));
            for (int i = 0; i < 3; i++) {
                f.publish();
                assertEquals(x + 1.255f, body.getPosition().x, .0001f);
                assertEquals(gridX + 125.5f, grid.originX, .0001f);
                history.undo();
                f.publish();
                assertEquals(x, body.getPosition().x, .0001f);
                assertEquals(gridX, grid.originX, .0001f);
                history.redo();
            }
            assertThrows(IllegalArgumentException.class, () -> new PlaceCompositionCommand(f.world,
                    IntArray.with(map), 0, 0, 0, 0, .5f, false, history.historyIds()));
            assertEquals(0f, f.t(map).rotationRad, 0f);
            assertEquals(1, history.getCursor());
        }
    }

    @Test
    public void detachmentMeasuresPositionAgainstResolvedRuntimeInsteadOfPreparationHelper() {
        for (float distance : new float[]{1f, 1000f, 10000f, 100000f})
            try (F f = new F()) {
                int outer = f.root(0, 2), inner = f.root(0, 1), child = f.sprite(0, 0);
                f.attach(inner, outer, 1);
                f.attach(child, inner, 0);
                for (int entity : new int[]{outer, inner, child}) {
                    f.t(entity).x = f.t(entity).y = f.t(entity).originX = f.t(entity).originY = 0;
                }
                f.t(outer).rotationRad = f.t(inner).rotationRad = .3f;
                f.t(child).x = distance;
                f.publish();
                Vector2 before = f.resolvedPosition(child);
                var authoredBefore = ItemMovePreparation.Pose.read(f.t(child));
                int stable = f.stable(child), next = f.meta.nextEntityStableId;
                var plan = f.prepare(1, 0, 0, child);
                for (int i = 0; i < 8; i++) {
                    assertTrue(plan.isCurrent());
                    assertEquals(authoredBefore, ItemMovePreparation.Pose.read(f.t(child)));
                    assertEquals(next, f.meta.nextEntityStableId);
                }
                f.execute(plan);
                var authoredAfter = ItemMovePreparation.Pose.read(f.t(child));
                assertEquals(before, f.resolvedPosition(child)); // No publication is forced by preparation/command.
                f.publish();
                Vector2 after = f.resolvedPosition(child);
                assertEquals(1, f.context.historyManager().getCursor());
                // Eight float ULPs cover the short chain of matrix/TRS operations in this fixture.
                float tolerance = 8 * Math.ulp(distance);
                System.out.println("detach distance=" + distance + " error=" + before.dst(after));
                assertTrue("Runtime position drift: " + before.dst(after), before.dst(after) <= tolerance);
                for (int i = 0; i < 4; i++) {
                    f.context.historyManager().undo();
                    assertEquals(authoredBefore, ItemMovePreparation.Pose.read(f.t(child)));
                    assertEquals(f.stable(inner), f.parent(child));
                    if (i % 2 == 0) {
                        f.publish();
                        assertEquals(before, f.resolvedPosition(child));
                    }
                    f.context.historyManager().redo();
                    assertEquals(authoredAfter, ItemMovePreparation.Pose.read(f.t(child)));
                    assertEquals(0, f.parent(child));
                    if (i % 2 == 0) {
                        f.publish();
                        assertEquals(after, f.resolvedPosition(child));
                    }
                }
                f.publish();
                assertEquals(after, f.resolvedPosition(child));
                assertEquals(stable, f.stable(child));
                assertEquals(next, f.meta.nextEntityStableId);
            }
    }

    @Test
    public void repeatedAttachDetachMeasuresDistanceDependentDriftThroughHistory() {
        float worstUlps = 0;
        for (float distance : new float[]{1f, 1000f, 10000f, 100000f}) {
            try (F f = new F()) {
                int outer = f.root(0, 2), inner = f.root(0, 1), child = f.sprite(0, 0);
                f.attach(inner, outer, 1);
                f.attach(child, inner, 0);
                for (int entity : new int[]{outer, inner, child}) {
                    f.t(entity).x = f.t(entity).y = f.t(entity).originX = f.t(entity).originY = 0;
                }
                f.t(outer).rotationRad = f.t(inner).rotationRad = .3f;
                f.t(child).x = distance;
                f.publish();
                Vector2 original = f.resolvedPosition(child);
                float first = 0, maximum = 0;
                var history = f.context.historyManager();
                for (int cycle = 0; cycle < 20; cycle++) {
                    history.execute(new RemoveEntityFromGameObjectCommand(f.world, history.historyIds(),
                            f.context.identityRegistry(), child, 0));
                    f.publish();
                    float error = original.dst(f.resolvedPosition(child));
                    if (cycle == 0) {
                        first = error;
                    }
                    maximum = Math.max(maximum, error);
                    history.execute(new AddEntityToGameObjectCommand(f.world, history.historyIds(),
                            f.context.identityRegistry(), child, inner, 0));
                    f.publish();
                    maximum = Math.max(maximum, original.dst(f.resolvedPosition(child)));
                }
                System.out.println("cycles distance=" + distance + " first=" + first + " max20=" + maximum);
                worstUlps = Math.max(worstUlps, maximum / Math.ulp(distance));
                Vector2 finalPose = f.resolvedPosition(child);
                for (int cycle = 0; cycle < 5; cycle++) {
                    history.undo();
                    f.publish();
                    history.redo();
                    f.publish();
                    assertEquals(finalPose, f.resolvedPosition(child));
                }
            }
        }
        // Twenty fresh conversions may accumulate rounding; history itself replays exact snapshots.
        assertTrue("Accumulated drift in float ULPs: " + worstUlps, worstUlps <= 64);
    }

    @Test
    public void transformedPhysicalHierarchyKeepsBodiesGeometryAndHistoryPoses() {
        for (int bodyOwner : new int[]{0, 1, 2}) {
            try (F f = new F()) {
                int outer = bodyOwner == 2 ? f.body(0) : f.root(0, 2);
                int group = bodyOwner == 1 ? f.body(0) : f.root(0, 1);
                f.world.getMapper(GameObjectComponent.class).create(outer);
                f.world.getMapper(GameObjectComponent.class).create(group);
                int child = bodyOwner == 0 ? f.body(0) : f.sprite(0, 0);
                f.attach(group, outer, 1);
                f.attach(child, group, 0);
                f.t(outer).rotationRad = f.t(group).rotationRad = .3f;
                f.t(outer).originX = 7;
                f.t(group).originY = 9;
                f.t(child).x = 10000;
                int physical = bodyOwner == 0 ? child : bodyOwner == 1 ? group : outer;
                var config = f.world.getMapper(PhysicsBodyComponent.class).get(physical);
                config.bullet = true;
                config.linearDamping = .7f;
                f.sync.setStepEnabled(false);
                f.publish();
                var body = f.world.getMapper(PhysicsRuntimeBodyComponent.class).get(physical).body;
                var fixture = body.getFixtureList().first();
                Vector2 bodyBefore = body.getPosition().cpy();
                float angleBefore = body.getAngle();
                Vector2 childBefore = f.resolvedPosition(child);
                var bounds = f.world.getMapper(OrientedBoundsComponent.class).get(child);
                Vector2 centerBefore = new Vector2(bounds.cx, bounds.cy);
                var authoredChild = ItemMovePreparation.Pose.read(f.t(child));
                f.execute(f.prepare(1, 0, 0, group));
                for (int cycle = 0; cycle < 5; cycle++) {
                    for (int frame = 0; frame < 3; frame++) {
                        f.publish();
                        assertTrue(childBefore.dst(f.resolvedPosition(child)) <= .008f);
                        assertTrue(centerBefore.dst(bounds.cx, bounds.cy) <= .008f);
                        assertTrue(bodyBefore.dst(body.getPosition()) <= .00008f); // .008 px at 100 px/m.
                        assertEquals(angleBefore, body.getAngle(), .000001f);
                        assertSame(body, f.world.getMapper(PhysicsRuntimeBodyComponent.class).get(physical).body);
                        assertSame(fixture, body.getFixtureList().first());
                    }
                    f.context.historyManager().undo();
                    f.publish();
                    assertTrue(childBefore.dst(f.resolvedPosition(child)) <= .008f);
                    f.context.historyManager().redo();
                }
                assertEquals(authoredChild, ItemMovePreparation.Pose.read(f.t(child)));
                assertEquals(f.stable(group), f.parent(child));
                assertTrue(config.bullet);
                assertEquals(.7f, config.linearDamping, 0);
                assertEquals(.7f, body.getLinearDamping(), 0);
            }
        }
    }

    @Test
    public void detachedGroupMeasuresDescendantPositionAgainstResolvedRuntime() {
        try (F f = new F()) {
            int outer = f.root(0, 2), group = f.root(0, 1), left = f.sprite(0, 1), right = f.sprite(0, 0);
            f.attach(group, outer, 1);
            f.attach(left, group, 1);
            f.attach(right, group, 0);
            for (int entity : new int[]{outer, group, left, right}) {
                f.t(entity).x = f.t(entity).y = f.t(entity).originX = f.t(entity).originY = 0;
            }
            f.t(outer).rotationRad = f.t(group).rotationRad = .3f;
            f.t(left).x = -1000;
            f.t(right).x = 1000;
            f.publish();
            Vector2 beforeLeft = f.resolvedPosition(left), beforeRight = f.resolvedPosition(right);
            var localLeft = ItemMovePreparation.Pose.read(f.t(left));
            var localRight = ItemMovePreparation.Pose.read(f.t(right));
            f.execute(f.prepare(1, 0, 0, group));
            f.publish();
            Vector2 afterLeft = f.resolvedPosition(left), afterRight = f.resolvedPosition(right);
            assertEquals(new Vector2(), f.resolvedPosition(group));
            // Check both descendants: an unchanged group pivot alone does not prove world preservation.
            assertTrue(beforeLeft.dst(afterLeft) <= 8 * Math.ulp(1000f));
            assertTrue("Runtime descendant drift: " + beforeRight.dst(afterRight), beforeRight.dst(afterRight) <= 8 * Math.ulp(1000f));
            assertEquals(localLeft, ItemMovePreparation.Pose.read(f.t(left)));
            assertEquals(localRight, ItemMovePreparation.Pose.read(f.t(right)));
            assertEquals(0, f.index(left).layerIndex);
            assertEquals(0, f.index(right).layerIndex);
            assertEquals(1f, f.t(group).scaleX, 0f);
            assertEquals(1f, f.t(group).scaleY, 0f);
            for (int i = 0; i < 3; i++) {
                f.context.historyManager().undo();
                f.context.historyManager().redo(); // No intermediate publication.
            }
            f.publish();
            assertEquals(afterLeft, f.resolvedPosition(left));
            assertEquals(afterRight, f.resolvedPosition(right));
            f.context.historyManager().undo();
            f.publish();
            assertEquals(beforeLeft, f.resolvedPosition(left));
            assertEquals(beforeRight, f.resolvedPosition(right));
        }
    }

    @Test
    public void nontrivialPreparationAndCommandConstructionAreReadOnly() {
        try (F f = new F()) {
            int p = f.root(0, 10), a = f.sprite(0, 25), q = f.root(1, 50);
            f.attach(a, p, 25);
            f.t(q).rotationRad = .3f;
            f.t(q).originX = 4;
            var local = ItemMovePreparation.Pose.read(f.t(a));
            int next = f.meta.nextEntityStableId;
            var plan = f.prepare(1, q, 0, a);
            var command = plan.command();
            assertNotNull(command);
            assertFalse(plan.isNoop());
            assertEquals(local, ItemMovePreparation.Pose.read(f.t(a)));
            assertEquals(f.stable(p), f.parent(a));
            assertEquals(25, f.z(a));
            assertEquals(50, f.z(q));
            assertEquals(next, f.meta.nextEntityStableId);
            assertEquals(0, f.context.historyManager().getCursor());
            assertEquals(-1, f.context.historyManager().historyIds().historyIdOfEntity(a));
            var change = plan.changes().stream().filter(c -> c.before().stableId() == f.stable(a)).findFirst().orElseThrow();
            assertEquals(f.stable(f.context.layerService().getLayerEntity(0)), change.beforeEffectiveLayerStableId());
            assertEquals(f.stable(f.context.layerService().getLayerEntity(1)), change.afterEffectiveLayerStableId());
        }
    }

    @Test
    public void reparentAndDetachNotifySelectedTransformAfterEachHistoryOperation() {
        try (F f = new F()) {
            int parent = f.root(0, 1), destination = f.root(1, 1), child = f.sprite(0, 0);
            f.attach(child, parent, 0);
            f.t(parent).rotationRad = .4f;
            f.t(destination).rotationRad = -.3f;
            f.t(destination).scaleX = f.t(destination).scaleY = 2;
            f.context.selectionService().selectOnly(child);
            f.publish();
            EventFlow.i().flush();
            var changed = java.util.EnumSet.noneOf(TransformOp.class);
            EventFlow.Listener<EventFlow.EntityChanged> listener = event -> {
                if (event.entityId() == child) {
                    changed.add(event.op());
                }
            };
            EventFlow.i().subscribe(EventFlow.EntityChanged.class, listener);
            try {
                f.execute(f.prepare(1, destination, 0, child));
                for (int step = 0; step < 6; step++) {
                    if (step == 1 || step == 4) {
                        f.context.historyManager().undo();
                    } else if (step == 2 || step == 5) {
                        f.context.historyManager().redo();
                    } else if (step == 3) {
                        f.execute(f.prepare(0, 0, 0, child));
                    }
                    var pose = ItemMovePreparation.Pose.read(f.t(child));
                    EventFlow.i().flush();
                    assertTrue(changed.containsAll(java.util.EnumSet.of(TransformOp.MOVE, TransformOp.ROTATE, TransformOp.SCALE)));
                    changed.clear();
                    assertEquals(pose, ItemMovePreparation.Pose.read(f.t(child)));
                    assertEquals(new int[]{1, 0, 1, 2, 1, 2}[step], f.context.historyManager().getCursor());
                    assertEquals(child, f.context.selectionService().getFirstSelectedEntityId());
                }
            } finally {
                EventFlow.i().unsubscribe(EventFlow.EntityChanged.class, listener);
            }
        }
    }

    @Test
    public void preparationAndNoopPreserveSparseZIdentitiesSelectionAndEvents() {
        try (F f = new F()) {
            int a = f.sprite(0, 70), b = f.sprite(0, -20);
            f.context.selectionService().selectOnly(a);
            EventFlow.i().flush();
            int cursor = f.context.historyManager().getCursor(), next = f.meta.nextEntityStableId;
            AtomicInteger events = new AtomicInteger();
            EventFlow.Listener<EventFlow.EntityZOrderChanged> listener = event -> events.incrementAndGet();
            EventFlow.i().subscribe(EventFlow.EntityZOrderChanged.class, listener);
            try {
                var plan = f.prepare(0, 0, 0, a);
                assertTrue(plan.isNoop());
                assertTrue(plan.changes().isEmpty());
                f.context.historyManager().execute(plan.command());
                EventFlow.i().flush();
                assertEquals(cursor, f.context.historyManager().getCursor());
                assertEquals(0, events.get());
                assertEquals(next, f.meta.nextEntityStableId);
                assertEquals(-1, f.context.historyManager().historyIds().historyIdOfEntity(a));
                assertEquals(70, f.z(a));
                assertEquals(-20, f.z(b));
                assertEquals(a, f.context.selectionService().getFirstSelectedEntityId());
            } finally {
                EventFlow.i().unsubscribe(EventFlow.EntityZOrderChanged.class, listener);
            }
        }
    }

    @Test
    public void insertsAtBeginningMiddleAndEndAfterSourceRemovalWithExactUndo() {
        for (int slot = 0; slot < 3; slot++)
            try (F f = new F()) {
                int a = f.sprite(0, 80), b = f.sprite(0, 20), c = f.sprite(0, 20);
                // Root tie-break is the existing reverse ECS order: a,c,b.
                var plan = f.prepare(0, 0, slot, b);
                f.execute(plan);
                List<Integer> expected = new java.util.ArrayList<>(List.of(a, c));
                expected.add(slot, b);
                assertEquals(expected, f.order(0));
                if (slot != 2) {
                    assertEquals(1, f.context.historyManager().getCursor());
                    for (int i = 0; i < 3; i++) {
                        f.context.historyManager().undo();
                        assertEquals(80, f.z(a));
                        assertEquals(20, f.z(b));
                        assertEquals(20, f.z(c));
                        f.context.historyManager().redo();
                        assertEquals(expected, f.order(0));
                    }
                    f.publish();
                    assertEquals(expected, f.order(0));
                } else assertTrue(plan.isNoop());
            }
        try (F f = new F()) {
            int a = f.sprite(0, 9), b = f.sprite(0, 8), c = f.sprite(0, 7), d = f.sprite(0, 6);
            f.execute(f.prepare(0, 0, 2, b, a)); // Two remaining peers: insert at their end.
            assertEquals(List.of(c, d, a, b), f.order(0));
        }
    }

    @Test
    public void reparentsMultipleParentsInTreeOrderAndPreservesSignedWorldPose() {
        try (F f = new F()) {
            int p = f.root(0, 10), nested = f.root(0, 2), q = f.root(1, 10);
            int a = f.sprite(0, 8), b = f.sprite(0, 2), existing = f.sprite(1, 30);
            f.attach(nested, p, 2);
            f.attach(a, p, 8);
            f.attach(b, nested, 2);
            f.attach(existing, q, 30);
            f.t(p).x = 21;
            f.t(p).originX = 3;
            f.t(p).rotationRad = .3f;
            f.t(p).scaleX = f.t(p).scaleY = 2;
            f.t(q).y = -23;
            f.t(q).originY = 5;
            f.t(q).rotationRad = -.4f;
            f.t(q).scaleX = f.t(q).scaleY = 1.5f;
            f.t(a).originX = 7;
            f.t(a).scaleX = -2;
            f.t(a).scaleY = 3;
            f.publish();
            Vector2 runtimeA = f.resolvedPosition(a), runtimeB = f.resolvedPosition(b);
            var aw = f.pose(a);
            var bw = f.pose(b);
            var plan = f.prepare(1, q, 1, b, a);
            assertEquals(List.of(f.stable(a), f.stable(b)), plan.sources());
            f.execute(plan);
            assertEquals(f.stable(q), f.parent(a));
            assertEquals(f.stable(q), f.parent(b));
            assertTrue(aw.closeTo(f.pose(a)));
            assertTrue(bw.closeTo(f.pose(b)));
            assertEquals(0, f.index(a).layerIndex);
            assertEquals(0, f.index(b).layerIndex);
            assertTrue(f.z(existing) > f.z(a));
            assertTrue(f.z(a) > f.z(b));
            f.publish();
            assertTrue(aw.closeTo(f.pose(a)));
            // Independent Runtime oracle after publication, including signed/non-uniform leaf scale.
            assertTrue(runtimeA.dst(f.resolvedPosition(a)) <= .0001f);
            assertTrue(runtimeB.dst(f.resolvedPosition(b)) <= .0001f);
            f.context.historyManager().undo();
            assertEquals(f.stable(p), f.parent(a));
            assertEquals(f.stable(nested), f.parent(b));
            assertEquals(8, f.z(a));
            assertEquals(2, f.z(b));
            f.context.historyManager().redo();
            assertTrue(bw.closeTo(f.pose(b)));
            f.execute(f.prepare(0, 0, 0, b));
            assertEquals(0, f.parent(b));
            assertEquals(0, f.index(b).layerIndex);
            assertTrue(bw.closeTo(f.pose(b)));
        }
    }

    @Test
    public void relativeInsertionRemovesMovingSiblingsBeforeResolvingTheAnchorGap() {
        for (int anchorIndex = 0; anchorIndex < 4; anchorIndex++) {
            for (boolean after : new boolean[]{false, true}) {
                try (F f = new F()) {
                    int a = f.sprite(0, 4), b = f.sprite(0, 3), c = f.sprite(0, 2), d = f.sprite(0, 1);
                    int anchor = new int[]{a, b, c, d}[anchorIndex];
                    var result = ItemMovePreparation.prepareRelative(f.document, List.of(f.stable(c), f.stable(b)),
                            f.stable(f.context.layerService().getLayerEntity(0)), 0, f.stable(anchor), after);
                    assertTrue(result.refusal(), result.accepted());
                    List<Integer> expected = anchorIndex == 0 && !after ? List.of(b, c, a, d)
                            : anchorIndex == 3 && after ? List.of(a, d, b, c) : List.of(a, b, c, d);
                    f.execute(result.move());
                    assertEquals(expected, f.order(0));
                    if (!result.move().isNoop()) {
                        for (int cycle = 0; cycle < 3; cycle++) {
                            f.context.historyManager().undo();
                            assertEquals(List.of(a, b, c, d), f.order(0));
                            f.context.historyManager().redo();
                            assertEquals(expected, f.order(0));
                        }
                    }
                }
            }
        }
    }

    @Test
    public void relativeInsertionIntoAnotherParentNormalizesDescendantsAndPreservesWorldPose() {
        for (boolean after : new boolean[]{false, true}) {
            try (F f = new F()) {
                int p = f.root(0, 2), child = f.sprite(0, 1), q = f.root(1, 3);
                int a = f.sprite(1, 2), b = f.sprite(1, 1);
                f.attach(child, p, 1);
                f.attach(a, q, 2);
                f.attach(b, q, 1);
                f.t(q).x = 200;
                f.t(q).rotationRad = .3f;
                f.publish();
                var pose = f.pose(p);
                var result = ItemMovePreparation.prepareRelative(f.document, List.of(f.stable(child), f.stable(p)),
                        f.stable(f.context.layerService().getLayerEntity(1)), f.stable(q), f.stable(b), after);
                assertTrue(result.refusal(), result.accepted());
                assertEquals(List.of(f.stable(p)), result.move().sources());
                assertEquals(after ? 2 : 1, result.move().destination().insertionIndex());
                f.execute(result.move());
                assertEquals(f.stable(q), f.parent(p));
                assertEquals(f.stable(p), f.parent(child));
                assertTrue(f.z(a) > f.z(p));
                assertEquals(after, f.z(b) > f.z(p));
                assertTrue(pose.closeTo(f.pose(p)));
                f.context.historyManager().undo();
                assertEquals(0, f.parent(p));
                f.context.historyManager().redo();
                assertTrue(pose.closeTo(f.pose(p)));
            }
        }
    }

    @Test
    public void successfulPreflightDoesNotRetainStateAcrossLaterPhysicsOrSpatialChanges() {
        for (boolean physics : new boolean[]{false, true}) {
            try (F f = new F()) {
                int a = f.sprite(0, 9), parent = f.root(1, 0);
                f.t(parent).scaleX = f.t(parent).scaleY = 2;
                var plan = f.prepare(1, parent, 0, a);
                assertTrue(plan.validateExecution());
                if (physics) {
                    f.world.getMapper(PhysicsBodyComponent.class).create(a);
                } else {
                    f.world.getMapper(SpatialFootprintComponent.class).create(a);
                }
                f.execute(plan);
                assertEquals(0, f.parent(a));
                assertEquals(9, f.z(a));
                assertEquals(0, f.context.historyManager().getCursor());
            }
        }
    }

    @Test
    public void ancestorSelectionMovesItsWholeSubtreeOnceAndSiblingReorderUsesFrontmostFirst() {
        try (F f = new F()) {
            int p = f.root(0, 2), child = f.sprite(0, 40), sibling = f.sprite(0, 40);
            f.attach(child, p, 40);
            f.attach(sibling, p, 40);
            var plan = f.prepare(1, 0, 0, child, p, sibling);
            assertEquals(List.of(f.stable(p)), plan.sources());
            f.execute(plan);
            assertEquals(1, f.index(p).layerIndex);
            assertEquals(0, f.index(child).layerIndex);
            f.execute(f.prepare(1, p, 0, child));
            assertTrue(f.z(child) > f.z(sibling));
            f.context.historyManager().undo();
            assertEquals(40, f.z(child));
            assertEquals(40, f.z(sibling));
            f.context.historyManager().undo();
            assertEquals(0, f.index(p).layerIndex);
        }
    }

    @Test
    public void rejectsWholeBatchForCyclesLocksAndUnsupportedMembers() {
        try (F f = new F()) {
            int p = f.root(0, 0), nested = f.root(0, 0), good = f.sprite(0, 3), bad = f.sprite(0, 2);
            f.attach(nested, p, 0);
            assertFalse(f.result(0, nested, 0, p).accepted());
            f.world.getMapper(ParticleEmitterComponent.class).create(bad);
            assertFalse(f.result(0, p, 0, good, bad).accepted());
            assertEquals(0, f.parent(good));
            f.world.getMapper(ParticleEmitterComponent.class).remove(bad);
            f.world.getMapper(TiledLayerComponent.class).create(bad);
            assertFalse(f.result(0, p, 0, good, bad).accepted());
            assertFalse(f.result(1, 0, 0, bad).accepted()); // A tile layer cannot be detached/promoted to scene content.
            f.context.layerService().meta(0).locked = true;
            assertFalse(f.result(1, 0, 0, nested).accepted());
            f.context.layerService().meta(0).locked = false;
            f.context.layerService().meta(1).locked = true;
            assertFalse(f.result(1, 0, 0, good).accepted());
            f.context.layerService().meta(1).locked = false;
            f.world.getMapper(SpatialRepresentationComponent.class).create(good);
            assertTrue(f.result(1, 0, 0, good).accepted());
            assertTrue(f.world.getMapper(SpatialRepresentationComponent.class).has(good));
            assertEquals(0, f.context.historyManager().getCursor());
        }
    }

    @Test
    public void refusesStalePreparationWithoutPartialMutationOrHistory() {
        for (int scenario = 0; scenario < 4; scenario++)
            try (F f = new F()) {
                int a = f.sprite(0, 9), b = f.sprite(0, 3), p = f.root(1, 0);
                var plan = f.prepare(1, p, 0, a, b);
                if (scenario == 0) f.t(b).x++;
                if (scenario == 1) f.context.layerService().meta(1).locked = true;
                if (scenario == 2) {
                    games.pixscape.runtime.service.IdentityRegistry.unindexEntityImmediately(f.world, b);
                    f.world.delete(b);
                }
                if (scenario == 3)
                    f.sprite(1, 7); // Does not change the parent's child list: change the intended parent instead.
                if (scenario == 3) f.t(p).y++;
                assertFalse(plan.isCurrent());
                f.execute(plan);
                assertEquals(0, f.parent(a));
                assertEquals(9, f.z(a));
                assertEquals(0, f.context.historyManager().getCursor());
            }
    }

    @Test
    public void currentAttachDetachRestoreThenMoveNeedsNoPublication() {
        try (F f = new F()) {
            int p = f.root(0, 0), a = f.sprite(0, 4);
            f.publish();
            f.execute(f.prepare(0, p, 0, a));
            f.execute(f.prepare(1, 0, 0, a));
            assertEquals(List.of(a), f.order(1));
            long history = f.context.historyManager().historyIds().ensureForEntity(a);
            f.context.historyManager().execute(DeleteEntitiesCommandFactory.create(f.world,
                    f.context.historyManager().historyIds(), IntArray.with(a), null));
            f.publish();
            f.context.historyManager().undo();
            int restored = f.context.historyManager().historyIds().entityOfHistoryId(history);
            f.execute(f.prepare(0, p, 0, restored));
            assertEquals(f.stable(p), f.parent(restored));
        }
    }

    @Test
    public void nativeJointsAndGearRemainUnchangedAcrossMovesAndRepeatedHistory() {
        try (F f = new F()) {
            int p = f.root(0, 20), q = f.root(1, 20);
            int a = f.body(0), b = f.body(0), c = f.body(1);
            int internal = f.physics.createRevoluteJoint(a, b, 0, 0);
            int external = f.physics.createRevoluteJoint(a, c, 0, 0);
            int gear = f.physics.createGearJoint(internal, external, 2f);
            assertTrue(gear >= 0);
            f.publish();
            f.execute(f.prepare(0, p, 0, a, b));
            f.t(q).scaleX = f.t(q).scaleY = 2;
            assertFalse(f.result(1, q, 0, p).accepted());
            f.t(q).scaleX = f.t(q).scaleY = 1;
            f.execute(f.prepare(1, q, 0, p));
            for (int i = 0; i < 4; i++) {
                f.context.historyManager().undo();
                f.context.historyManager().redo();
                if (i % 2 == 0) f.publish();
                var joint = f.world.getMapper(PhysicsJointComponent.class).get(external);
                assertEquals(a, joint.aEid);
                assertEquals(c, joint.bEid);
                var relation = f.world.getMapper(PhysicsGearJointComponent.class).get(gear);
                assertEquals(internal, relation.joint1Eid);
                assertEquals(external, relation.joint2Eid);
                assertTrue(f.sync.collectJointsForRemoval(IntArray.with(a), new IntArray()).contains(gear));
            }
            f.publish();
            assertEquals(3, f.box2d.world.getJointCount());
        }
    }

    @Test
    public void movedCompositionSurvivesSaveReload() throws Exception {
        var path = Files.createTempFile("moved-items", ".json");
        try (F f = new F(); F loaded = new F(false)) {
            int p = f.root(0, 1), q = f.root(1, 8), a = f.sprite(0, 50);
            f.attach(a, p, 50);
            f.t(a).originY = 4;
            f.t(a).scaleX = -1;
            var pose = f.pose(a);
            f.execute(f.prepare(1, q, 0, p));
            f.publish();
            SceneService.saveScene(f.world, new FileHandle(path.toFile()), false);
            loaded.meta.nextEntityStableId = f.meta.nextEntityStableId; // Scene metadata is persisted separately from ECS.
            SceneLoader.loadScene(loaded.world, new FileHandle(path.toFile()), true, loaded.meta);
            loaded.publish();
            loaded.context.identityRegistry().rebuild();
            int restored = loaded.context.identityRegistry().findByStableId(f.stable(a));
            assertEquals(f.stable(p), loaded.parent(restored));
            assertTrue(pose.closeTo(loaded.pose(restored)));
            assertEquals(0, loaded.index(restored).layerIndex);
            assertEquals(1, games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations.layerIndex(loaded.world, restored));
        } finally {
            Files.deleteIfExists(path);
        }
    }

    @Test
    public void historyResolvesRestoredStableIdsAndRejectsAddedSubtreeMembers() {
        try (F f = new F()) {
            int p = f.root(0, 7), a = f.sprite(0, 7), other = f.sprite(0, 7);
            int stable = f.stable(a);
            f.execute(f.prepare(0, p, 0, a));
            f.publish();
            f.context.historyManager().execute(DeleteEntitiesCommandFactory.create(f.world,
                    f.context.historyManager().historyIds(), IntArray.with(a), null));
            f.publish();
            for (int i = 0; i < 4; i++) f.world.create();
            f.context.historyManager().undo();
            int restored = f.context.identityRegistry().findByStableId(stable);
            assertNotEquals(a, restored);
            f.context.historyManager().undo();
            assertEquals(0, f.parent(restored));
            assertEquals(7, f.z(other));
            f.context.historyManager().redo();
            assertEquals(f.stable(p), f.parent(restored));
            var plan = f.prepare(1, 0, 0, p);
            f.execute(plan);
            int extra = f.sprite(1, 0);
            f.attach(extra, p, 0);
            assertEquals(CommandOutcome.REJECTED, plan.command().executeOutcome());
            int cursor = f.context.historyManager().getCursor();
            f.context.historyManager().undo(); // Refused atomically: the subtree changed outside history.
            assertEquals(cursor, f.context.historyManager().getCursor());
            assertEquals(1, f.index(p).layerIndex);
        }
    }

    @Test
    public void onlySameSceneDocumentAndGenerationAreAccepted() {
        try (F f = new F(); F other = new F()) {
            int a = f.sprite(0, 0);
            var destination = new ItemMovePreparation.Destination(other.document,
                    other.stable(other.context.layerService().getLayerEntity(0)), 0, 0);
            assertFalse(ItemMovePreparation.prepare(f.document, List.of(f.stable(a)), destination).accepted());
            for (var type : List.of(games.pixscape.studio.document.EditorDocumentType.HUD_SCREEN,
                    games.pixscape.studio.document.EditorDocumentType.GAME_OBJECT)) {
                var excluded = new games.pixscape.studio.document.OpenEditorDocument(
                        new games.pixscape.studio.document.EditorDocumentKey(type, "excluded"), "Excluded") {
                    @Override
                    public boolean closeable() {
                        return true;
                    }
                };
                assertFalse(ItemMovePreparation.prepare(excluded, List.of(f.stable(a)),
                        new ItemMovePreparation.Destination(excluded, 1, 0, 0)).accepted());
            }
            var plan = f.prepare(1, 0, 0, a);
            f.context.resetForSceneReplacement(0);
            assertFalse(plan.isCurrent());
            f.execute(plan);
            assertEquals(0, f.index(a).layerIndex);
            assertEquals(0, f.context.historyManager().getCursor());
        }
    }

    @Test
    public void droppingOnAnimatedContentPromotesThatNodeAndUndoRestoresBothNodes() {
        try (F f = new F()) {
            int outer = f.root(0, 5), animation = f.sprite(0, 3), child = f.sprite(0, 1);
            f.world.getMapper(AnimationComponent.class).create(animation);
            f.attach(animation, outer, 3);
            f.t(outer).rotationRad = .3f;
            f.t(animation).rotationRad = .6f;
            f.publish();
            var parentBefore = f.pose(animation);
            var childBefore = f.pose(child);
            var plan = f.prepare(0, animation, 0, child);
            assertFalse(f.world.getMapper(GameObjectComponent.class).has(animation));
            f.execute(plan);
            assertEquals(1, f.context.historyManager().getCursor());
            assertTrue(f.world.getMapper(GameObjectComponent.class).has(animation));
            assertTrue(f.world.getMapper(AnimationComponent.class).has(animation));
            assertTrue(f.world.getMapper(TextureRegionComponent.class).has(animation));
            assertTrue(parentBefore.closeTo(f.pose(animation)));
            assertTrue(childBefore.closeTo(f.pose(child)));
            assertEquals(f.stable(animation), f.parent(child));
            f.context.historyManager().undo();
            assertFalse(f.world.getMapper(GameObjectComponent.class).has(animation));
            assertEquals(0, f.parent(child));
            assertEquals(parentBefore, f.pose(animation));
            assertEquals(childBefore, f.pose(child));
            f.context.historyManager().redo();
            f.publish();
            assertEquals(f.stable(animation), f.parent(child));
        }
    }

    @Test
    public void explicitPlacementIsOneUndoableNativeCommandAndExternalRefusalDoesNotEnterHistory() {
        try (F f = new F()) {
            int parent = f.root(0, 4), body = f.body(0), trailer = f.body(0);
            f.attach(body, parent, 1);
            f.t(trailer).x = 210f;
            f.publish();
            var runtime = f.world.getMapper(PhysicsRuntimeBodyComponent.class);
            Vector2 before = new Vector2(runtime.get(body).body.getPosition());
            f.context.layerService().meta(0).locked = true;
            assertThrows(IllegalArgumentException.class, () -> new PlaceCompositionCommand(f.world,
                    IntArray.with(parent), 0f, 0f, 100f, 50f, .3f, false));
            assertEquals(0, f.context.historyManager().getCursor());
            assertEquals(before, runtime.get(body).body.getPosition());
            f.context.layerService().meta(0).locked = false;
            PlaceCompositionCommand placement = new PlaceCompositionCommand(f.world, IntArray.with(parent),
                    0f, 0f, 100f, 50f, .3f, false);
            f.context.historyManager().execute(placement);
            Vector2 after = new Vector2(runtime.get(body).body.getPosition());
            assertNotEquals(before, after);
            assertEquals(1, f.context.historyManager().getCursor());
            f.context.historyManager().undo();
            assertEquals(before, runtime.get(body).body.getPosition());
            f.context.historyManager().redo();
            assertEquals(after, runtime.get(body).body.getPosition());
            int hitch = f.world.create();
            f.context.identityRegistry().ensureStableId(hitch);
            var joint = f.world.getMapper(PhysicsJointComponent.class).create(hitch);
            joint.aEid = body;
            joint.bEid = trailer;
            f.world.getMapper(PhysicsDistanceJointComponent.class).create(hitch).lengthM = 1f;
            f.publish();
            assertThrows(IllegalArgumentException.class, () -> new PlaceCompositionCommand(f.world,
                    IntArray.with(parent), 0f, 0f, 10f, 0f, 0f, false));
            assertEquals(1, f.context.historyManager().getCursor());
            assertEquals(after, runtime.get(body).body.getPosition());
        }
    }

    @Test
    public void consecutivePlacementCommandsKeepIndependentUndoSnapshots() {
        try (F f = new F()) {
            int parent = f.root(0, 4), body = f.body(0);
            f.attach(body, parent, 1);
            f.publish();
            var nativeBody = f.world.getMapper(PhysicsRuntimeBodyComponent.class).get(body).body;
            float before = nativeBody.getPosition().x;
            var history = f.context.historyManager();
            history.execute(new PlaceCompositionCommand(f.world, IntArray.with(parent),
                    0, 0, 100, 0, 0, false, history.historyIds()));
            history.execute(new PlaceCompositionCommand(f.world, IntArray.with(parent),
                    0, 0, 50, 0, 0, false, history.historyIds()));
            assertEquals(before + 1.5f, nativeBody.getPosition().x, .0001f);
            var hierarchy = f.world.getSystem(GameObjectHierarchySystem.class);
            hierarchy.reservePlacement(2, 0);
            hierarchy.placeComposition(IntArray.with(parent), 0, 0, 25, 0, 0, false);
            assertEquals(before + 1.75f, nativeBody.getPosition().x, .0001f);
            history.undo();
            assertEquals(before + 1f, nativeBody.getPosition().x, .0001f);
            history.undo();
            assertEquals(before, nativeBody.getPosition().x, .0001f);
            history.redo();
            history.redo();
            assertEquals(before + 1.5f, nativeBody.getPosition().x, .0001f);
        }
    }

    private static final class F implements AutoCloseable {
        final SceneMeta meta = new SceneMeta();
        final SceneEditorContext context = new SceneEditorContext("items", new StudioEditingModeService());
        final SceneEditorDocument document = new SceneEditorDocument("items", "Items", context);
        final Box2dWorldService box2d;
        final Box2dSyncSystem sync;
        final World world;
        final PhysicsService physics;

        F() {
            this(true);
        }

        F(boolean createLayers) {
            GdxNativesLoader.load();
            box2d = new Box2dWorldService(100f, new Vector2());
            sync = new Box2dSyncSystem(box2d);
            world = new World(new WorldConfigurationBuilder().with(new DirtyTrackerSystem(32),
                    new GameObjectHierarchySystem(32), sync, new games.pixscape.runtime.system.UpdateWorldGeometrySystem(), new WorldSerializationManager()).build());
            context.initializeWorld(world, new TiledAllocatorService(), meta);
            if (createLayers) {
                context.layerService().addLayerTop("A");
                context.layerService().addLayerTop("B");
            }
            physics = new PhysicsService(world, box2d, meta);
        }

        int sprite(int layer, int z) {
            int e = world.create();
            new GenericEntityInitializer(world).configureStandaloneSprite(101, "main", 16, 16, 20, 30, 4, 5, 0, 0, 0, "Sprite", layer).init(e);
            context.identityRegistry().ensureStableId(e);
            index(e).zIndex = z;
            return e;
        }

        int root(int layer, int z) {
            int e = world.create();
            new GameObjectRootInitializer(world).configure(5, 8, layer).init(e);
            context.identityRegistry().ensureStableId(e);
            index(e).zIndex = z;
            return e;
        }

        int body(int layer) {
            int e = sprite(layer, 0);
            physics.ensurePhysics(e);
            world.getMapper(PhysicsBodyComponent.class).get(e).type = PhysicsBodyComponent.DYNAMIC;
            return e;
        }

        int map() {
            int e = root(0, 0);
            var map = world.getMapper(TiledMapComponent.class).create(e);
            map.projection = games.pixscape.runtime.tiled.TiledProjection.ISO;
            map.width = map.height = 8;
            map.tileWidth = 32;
            map.tileHeight = 16;
            return e;
        }

        int tileLayer(int map) {
            int e = sprite(0, 0);
            t(e).originX = t(e).originY = 0;
            world.getMapper(TiledMapLayerComponent.class).create(e);
            var tiles = world.getMapper(TiledLayerComponent.class).create(e);
            tiles.projection = games.pixscape.runtime.tiled.TiledProjection.ISO;
            tiles.tileWidth = 32;
            tiles.tileHeight = 16;
            tiles.mapWidthCells = tiles.mapHeightCells = 8;
            tiles.chunkSize = 4;
            tiles.data = tiles.createLayerData();
            attach(e, map, 0);
            return e;
        }

        void attach(int child, int parent, int z) {
            world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = stable(parent);
            index(child).zIndex = z;
        }

        int stable(int entity) {
            return context.identityRegistry().getStableId(entity);
        }

        int parent(int entity) {
            var member = world.getMapper(GameObjectMemberComponent.class).getSafe(entity, null);
            return member == null ? 0 : member.parentStableId;
        }

        TransformComponent t(int entity) {
            return world.getMapper(TransformComponent.class).get(entity);
        }

        EntityIndexComponent index(int entity) {
            return world.getMapper(EntityIndexComponent.class).get(entity);
        }

        int z(int entity) {
            return index(entity).zIndex;
        }

        ItemMovePreparation.Pose pose(int entity) {
            return ItemMovePreparation.Pose.read(GameObjectHierarchyCommandSupport.worldTransform(world, context.identityRegistry(), entity));
        }

        ItemMovePreparation.Result result(int layer, int parent, int slot, int... sources) {
            return ItemMovePreparation.prepare(document, Arrays.stream(sources).map(this::stable).boxed().toList(),
                    new ItemMovePreparation.Destination(document, stable(context.layerService().getLayerEntity(layer)), parent == 0 ? 0 : stable(parent), slot));
        }

        ItemMovePreparation.Prepared prepare(int layer, int parent, int slot, int... sources) {
            var result = result(layer, parent, slot, sources);
            assertTrue(result.refusal(), result.accepted());
            return result.move();
        }

        void execute(ItemMovePreparation.Prepared plan) {
            context.historyManager().execute(plan.command());
        }

        List<Integer> order(int layer) {
            return new LayerLogicalOrderService(world).derive(layer).items().stream().map(LayerLogicalOrderService.LogicalItem::entityId).toList();
        }

        void publish() {
            world.process();
            world.process();
        }

        Vector2 resolvedPosition(int entity) {
            var resolved = world.getSystem(GameObjectHierarchySystem.class).worldTransforms();
            assertTrue(resolved.isResolved(entity));
            return new Vector2(resolved.x[entity], resolved.y[entity]);
        }

        @Override
        public void close() {
            document.close();
            box2d.dispose();
        }
    }
}
