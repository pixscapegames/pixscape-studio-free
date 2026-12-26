package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.badlogic.gdx.utils.Array;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsCompiledFixturesComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.physics.CompiledFixtureData;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.physics.PreparedPhysicsBodyCandidate;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.spatial.SpatialBlockData;
import games.pixscape.runtime.tiled.TiledLayerData;
import games.pixscape.runtime.tiled.TiledProjection;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.spatial.SpatialBlockSelectionService;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

public class SpatialLinkedPhysicsCommandsTest {
    private ProjectConfig previousConfig;
    private SceneMeta meta;

    @Before
    public void configureScene() {
        previousConfig = ProjectConfig.getInstance();
        ProjectConfig config = new ProjectConfig();
        config.createSceneMeta("Linked");
        meta = config.getCurrentSceneMeta();
        meta.pixelsPerMeter = 32f;
        ProjectConfig.setInstance(config);
    }

    @After
    public void restoreConfig() {
        ProjectConfig.setInstance(previousConfig);
    }

    @Test
    public void moveResizeUndoAndRedoRecompileLinkedFixture() {
        Harness harness = new Harness(true);
        float[] before = vertices(harness.compiled());
        SpatialBlockData edited = harness.block(7).copy();
        edited.x = 2.25f;
        edited.y = 3.25f;
        edited.width = 0.75f;
        edited.depth = 0.75f;

        harness.history.execute(new EditSpatialBlockCommand(
                harness.world,
                harness.history.historyIds(),
                harness.selection,
                harness.owner,
                7,
                harness.block(7).copy(),
                edited));

        float[] after = vertices(harness.compiled());
        Assert.assertEquals(2.25f, harness.block(7).x, 0f);
        Assert.assertEquals(0.75f, harness.block(7).width, 0f);
        Assert.assertFalse(java.util.Arrays.equals(before, after));
        Assert.assertNull(harness.shapes().shapes.first().geometry);

        harness.history.undo();
        Assert.assertEquals(2f, harness.block(7).x, 0f);
        Assert.assertArrayEquals(before, vertices(harness.compiled()), 0.0001f);

        harness.history.redo();
        Assert.assertEquals(2.25f, harness.block(7).x, 0f);
        Assert.assertArrayEquals(after, vertices(harness.compiled()), 0.0001f);
        Assert.assertNull(harness.shapes().shapes.first().geometry);
    }

    @Test
    public void linkedBlockDeletionRemovesCollisionAndUndoRestoresSameIdAndStaticBody() {
        Harness harness = new Harness(true);
        SpatialBlocksComponent blocks = harness.blocks();
        int revision = blocks.revision;
        int physicsShapeId = harness.shapes().shapes.first().physicsShapeId;

        DeleteSpatialBlockCommand command = new DeleteSpatialBlockCommand(
                harness.world,
                harness.history.historyIds(),
                harness.selection,
                harness.owner,
                7);
        harness.history.execute(command);

        Assert.assertEquals(1, harness.history.getCursor());
        Assert.assertNull(harness.block(7));
        Assert.assertEquals(revision + 1, blocks.revision);
        Assert.assertFalse(harness.world.getMapper(PhysicsBodyComponent.class)
                .has(harness.owner));
        Assert.assertFalse(harness.world.getMapper(PhysicsShapesComponent.class)
                .has(harness.owner));

        harness.history.undo();
        Assert.assertNotNull(harness.block(7));
        Assert.assertEquals(physicsShapeId,
                harness.shapes().shapes.first().physicsShapeId);
        Assert.assertNull(harness.shapes().shapes.first().geometry);
        Assert.assertEquals(PhysicsBodyComponent.STATIC,
                harness.world.getMapper(PhysicsBodyComponent.class)
                        .get(harness.owner).type);
        Assert.assertTrue(harness.compiled().valid);
        Assert.assertEquals(7, harness.selection.getSelectedBlockId());

        harness.history.redo();
        Assert.assertNull(harness.block(7));
        Assert.assertFalse(harness.world.getMapper(PhysicsBodyComponent.class)
                .has(harness.owner));
    }

    @Test
    public void deletingLinkedBlockPreservesManualShapeAndStaticBody() {
        Harness harness = new Harness(true);
        PhysicsShapeData manual = PhysicsService.createDefaultShape(2);
        harness.shapes().shapes.add(manual);
        PreparedPhysicsBodyCandidate prepared = PhysicsService.prepareBodyCandidate(
                harness.world,
                harness.owner,
                harness.shapes().shapes,
                meta.pixelsPerMeter);
        PhysicsService.publishPreparedCandidate(
                harness.shapes(), harness.compiled(), prepared);
        harness.world.getMapper(PhysicsBodyComponent.class)
                .get(harness.owner).type = PhysicsBodyComponent.DYNAMIC;

        harness.history.execute(new DeleteSpatialBlockCommand(
                harness.world,
                harness.history.historyIds(),
                harness.selection,
                harness.owner,
                7));

        Assert.assertNull(harness.block(7));
        Assert.assertEquals(1, harness.shapes().shapes.size);
        Assert.assertEquals(2, harness.shapes().shapes.first().physicsShapeId);
        Assert.assertEquals(PhysicsBodyComponent.STATIC,
                harness.world.getMapper(PhysicsBodyComponent.class)
                        .get(harness.owner).type);
        Assert.assertEquals(1, harness.compiled().fixtures.size);
    }

    @Test
    public void deletingOneLinkedBlockPreservesOtherLinkedCollision() {
        Harness harness = new Harness(true);
        PhysicsShapeData other = new PhysicsShapeData();
        other.physicsShapeId = 2;
        other.spatialBlockId = 8;
        harness.shapes().shapes.add(other);
        PreparedPhysicsBodyCandidate prepared = PhysicsService.prepareBodyCandidate(
                harness.world,
                harness.owner,
                harness.shapes().shapes,
                meta.pixelsPerMeter);
        PhysicsService.publishPreparedCandidate(
                harness.shapes(), harness.compiled(), prepared);

        harness.history.execute(new DeleteSpatialBlockCommand(
                harness.world,
                harness.history.historyIds(),
                harness.selection,
                harness.owner,
                7));

        Assert.assertNull(harness.block(7));
        Assert.assertNotNull(harness.block(8));
        Assert.assertEquals(1, harness.shapes().shapes.size);
        Assert.assertEquals(2, harness.shapes().shapes.first().physicsShapeId);
        Assert.assertEquals(8, harness.shapes().shapes.first().spatialBlockId);
        Assert.assertNull(harness.shapes().shapes.first().geometry);
        Assert.assertEquals(PhysicsBodyComponent.STATIC,
                harness.world.getMapper(PhysicsBodyComponent.class)
                        .get(harness.owner).type);
    }

    @Test
    public void deletePreparationFailureLeavesBlockRelationCacheAndRevisionUntouched() {
        Harness harness = new Harness(true);
        SpatialBlocksComponent blocks = harness.blocks();
        int revision = blocks.revision;
        PhysicsShapesComponent shapes = harness.shapes();
        PhysicsCompiledFixturesComponent compiled = harness.compiled();
        CompiledFixtureData fixture = compiled.fixtures.first();
        PhysicsShapeData invalid = new PhysicsShapeData();
        invalid.physicsShapeId = 2;
        invalid.spatialBlockId = 999;
        shapes.shapes.add(invalid);

        DeleteSpatialBlockCommand command = new DeleteSpatialBlockCommand(
                harness.world,
                harness.history.historyIds(),
                harness.selection,
                harness.owner,
                7);
        Assert.assertEquals(CommandOutcome.REJECTED, command.executeOutcome());

        Assert.assertNotNull(harness.block(7));
        Assert.assertEquals(revision, blocks.revision);
        Assert.assertSame(shapes, harness.shapes());
        Assert.assertSame(compiled, harness.compiled());
        Assert.assertSame(fixture, compiled.fixtures.first());
        Assert.assertEquals(2, shapes.shapes.size);
    }

    @Test
    public void unlinkedBlockDeletionIsAllowedAndRecompilesLinkedBody() {
        Harness harness = new Harness(true);
        int revision = harness.blocks().revision;

        DeleteSpatialBlockCommand command = new DeleteSpatialBlockCommand(
                harness.world,
                harness.history.historyIds(),
                harness.selection,
                harness.owner,
                8);
        Assert.assertEquals(CommandOutcome.APPLIED, command.executeOutcome());

        Assert.assertNull(harness.block(8));
        Assert.assertNotNull(harness.block(7));
        Assert.assertEquals(revision + 1, harness.blocks().revision);
        Assert.assertTrue(harness.compiled().valid);
    }

    @Test
    public void failedPhysicsPreparationRestoresTemporaryBlockSubstitution() {
        Harness harness = new Harness(false);
        SpatialBlocksComponent blocks = harness.blocks();
        Array<SpatialBlockData> original = blocks.blocks;
        int revision = blocks.revision;
        Array<SpatialBlockData> candidate =
                new Array<>(SpatialBlockData[]::new);
        SpatialBlockData moved = harness.block(7).copy();
        moved.x = 9f;
        candidate.add(moved);

        Assert.assertEquals(
                CommandOutcome.REJECTED,
                SpatialBlockCommandSupport.replaceAllValidated(
                        harness.world, harness.owner, candidate));

        Assert.assertSame(original, blocks.blocks);
        Assert.assertEquals(2, blocks.blocks.first().x, 0f);
        Assert.assertEquals(revision, blocks.revision);
    }

    @Test
    public void drawnPlaneUndoRedoMovesFixturesWithoutRewritingAbsoluteBlocksOrExplicitZero() {
        Harness h = new Harness(true);
        TiledLayerComponent tiled = h.world.getMapper(TiledLayerComponent.class).get(h.owner);
        tiled.data.setTileSpatialOverride(2, 3, 0f, 12f, 0);
        SpatialBlockData first = h.block(7), second = h.block(8);
        second.altitude = 128f;
        int revision = h.blocks().revision, allocator = h.blocks().nextSpatialBlockId;
        float[] before = vertices(h.compiled());
        int shapeId = h.shapes().shapes.first().physicsShapeId;
        EditTiledLayerSpatialDefaultsCommand.Snapshot state = EditTiledLayerSpatialDefaultsCommand.Snapshot.capture(tiled);
        h.history.execute(new EditTiledLayerSpatialDefaultsCommand(h.world, h.history.historyIds(), h.owner, state,
                state.withDefaultAltitude(128f)));
        float[] after = vertices(h.compiled());
        Assert.assertFalse(java.util.Arrays.equals(before, after));
        for (int i = 0; i < before.length; i += 2) {
            Assert.assertEquals(before[i], after[i], .0001f);
            Assert.assertEquals(before[i + 1] - 128f / meta.pixelsPerMeter, after[i + 1], .0001f);
        }
        for (int loop = 0; loop < 3; loop++) {
            Assert.assertEquals(128f, tiled.defaultTileAltitude, 0f);
            Assert.assertEquals(0f, first.altitude, 0f);
            Assert.assertEquals(128f, second.altitude, 0f);
            Assert.assertSame(first, h.block(7));
            Assert.assertSame(second, h.block(8));
            Assert.assertEquals(revision, h.blocks().revision);
            Assert.assertEquals(allocator, h.blocks().nextSpatialBlockId);
            Assert.assertTrue(tiled.data.hasTileSpatialOverride(2, 3));
            Assert.assertEquals(0f, tiled.data.getTileAltitude(2, 3), 0f);
            Assert.assertEquals(128f, tiled.data.getTileAltitude(1, 1), 0f);
            Assert.assertEquals(shapeId, h.shapes().shapes.first().physicsShapeId);
            h.history.undo();
            Assert.assertArrayEquals(before, vertices(h.compiled()), .0001f);
            h.history.redo();
            Assert.assertArrayEquals(after, vertices(h.compiled()), .0001f);
        }
        h.world.dispose();
    }

    @Test
    public void simultaneousDefaultsUseTheExplicitDocumentAndOneEntry() {
        Harness h = new Harness(true);
        try {
            var tiled = h.world.getMapper(TiledLayerComponent.class).get(h.owner);
            var before = vertices(h.compiled());
            var start = EditTiledLayerSpatialDefaultsCommand.Snapshot.capture(tiled);
            var next = start.withDefaultAltitude(16f).withDefaultHeight(42f);
            var revision = h.history.getMutationRevision();
            h.history.execute(new EditTiledLayerSpatialDefaultsCommand(h.world, h.history.historyIds(), h.owner,
                    start, next, meta));
            Assert.assertEquals(revision + 1, h.history.getMutationRevision());
            Assert.assertEquals(42f, tiled.data.defaultTileHeight, 0);
            var projected = vertices(h.compiled());
            for (int i = 1; i < projected.length; i += 2) {
                Assert.assertEquals(before[i] - 16f / meta.pixelsPerMeter, projected[i], .0001f);
            }
            h.history.undo();
            Assert.assertTrue(start.sameAs(EditTiledLayerSpatialDefaultsCommand.Snapshot.capture(tiled)));
            Assert.assertArrayEquals(before, vertices(h.compiled()), .0001f);
        } finally {
            h.world.dispose();
        }
    }

    @Test
    public void drawnPlanePreparationFailureLeavesAllPublishedStateAndHistoryUntouched() {
        Harness h = new Harness(true);
        TiledLayerComponent tiled = h.world.getMapper(TiledLayerComponent.class).get(h.owner);
        SpatialBlocksComponent blocks = h.blocks();
        PhysicsShapesComponent shapes = h.shapes();
        PhysicsCompiledFixturesComponent compiled = h.compiled();
        CompiledFixtureData fixture = compiled.fixtures.first();
        int revision = blocks.revision, generation = compiled.generation;
        float[] before = vertices(compiled);
        meta.pixelsPerMeter = 0;
        EditTiledLayerSpatialDefaultsCommand.Snapshot state = EditTiledLayerSpatialDefaultsCommand.Snapshot.capture(tiled);
        h.history.execute(new EditTiledLayerSpatialDefaultsCommand(h.world, h.history.historyIds(), h.owner, state,
                state.withDefaultAltitude(128f)));
        Assert.assertEquals(0, h.history.getCursor());
        Assert.assertEquals(0f, tiled.defaultTileAltitude, 0f);
        Assert.assertEquals(0f, tiled.data.defaultTileAltitude, 0f);
        Assert.assertEquals(revision, blocks.revision);
        Assert.assertSame(shapes, h.shapes());
        Assert.assertSame(compiled, h.compiled());
        Assert.assertSame(fixture, compiled.fixtures.first());
        Assert.assertEquals(generation, compiled.generation);
        Assert.assertArrayEquals(before, vertices(compiled), 0f);
        h.world.dispose();
    }

    @Test
    public void planeCommandKeepsEditedDocumentScaleWhenActiveDocumentChanges() {
        Harness h = new Harness(true);
        TiledLayerComponent tiled = h.world.getMapper(TiledLayerComponent.class).get(h.owner);
        float[] before = vertices(h.compiled());
        EditTiledLayerSpatialDefaultsCommand.Snapshot state = EditTiledLayerSpatialDefaultsCommand.Snapshot.capture(tiled);
        EditTiledLayerSpatialDefaultsCommand command = new EditTiledLayerSpatialDefaultsCommand(
                h.world, h.history.historyIds(), h.owner, state, state.withDefaultAltitude(128));
        ProjectConfig other = new ProjectConfig();
        other.createSceneMeta("Other");
        other.getCurrentSceneMeta().pixelsPerMeter = 200;
        ProjectConfig.setInstance(other);
        h.history.execute(command);
        float[] after = vertices(h.compiled());
        for (int i = 0; i < before.length; i += 2) {
            Assert.assertEquals(before[i], after[i], .0001f);
            Assert.assertEquals(before[i + 1] - 128 / meta.pixelsPerMeter, after[i + 1], .0001f);
        }
        h.history.undo();
        Assert.assertArrayEquals(before, vertices(h.compiled()), .0001f);
        Assert.assertEquals(200f, other.getCurrentSceneMeta().pixelsPerMeter, 0f);
        h.world.dispose();
    }

    private final class Harness {
        final World world = new World();
        final int owner = world.create();
        final HistoryManager history = new HistoryManager(8);
        final SpatialBlockSelectionService selection =
                new SpatialBlockSelectionService();

        Harness(boolean validCompiledCache) {
            history.historyIds().ensureForEntity(owner);
            world.getMapper(TransformComponent.class).create(owner);
            world.getMapper(PhysicsBodyComponent.class).create(owner);
            TiledLayerComponent tiled = world.getMapper(
                    TiledLayerComponent.class).create(owner);
            tiled.data = new TiledLayerData(
                    20, 20, 32, 16, 8,
                    TiledProjection.ORTHO);
            for (int gy = 0; gy < 20; gy++) {
                for (int gx = 0; gx < 20; gx++) {
                    tiled.data.setTile(gx, gy, 1);
                }
            }
            SpatialBlocksComponent blocks = world.getMapper(
                    SpatialBlocksComponent.class).create(owner);
            blocks.blocks.add(SpatialLinkedPhysicsCommandsTest.block(
                    7, 2f, 3f));
            blocks.blocks.add(SpatialLinkedPhysicsCommandsTest.block(
                    8, 10f, 10f));

            PhysicsShapesComponent shapes = world.getMapper(
                    PhysicsShapesComponent.class).create(owner);
            PhysicsShapeData linked = new PhysicsShapeData();
            linked.physicsShapeId = 1;
            linked.spatialBlockId = 7;
            shapes.shapes.add(linked);
            PhysicsCompiledFixturesComponent compiled = world.getMapper(
                    PhysicsCompiledFixturesComponent.class).create(owner);
            if (validCompiledCache) {
                PreparedPhysicsBodyCandidate prepared =
                        PhysicsService.prepareBodyCandidate(
                                world, owner, shapes.shapes,
                                meta.pixelsPerMeter);
                PhysicsService.publishPreparedCandidate(
                        shapes, compiled, prepared);
            }
        }

        SpatialBlocksComponent blocks() {
            return world.getMapper(SpatialBlocksComponent.class).get(owner);
        }

        SpatialBlockData block(int id) {
            return SpatialBlockCommandSupport.find(blocks(), id);
        }

        PhysicsShapesComponent shapes() {
            return world.getMapper(PhysicsShapesComponent.class).get(owner);
        }

        PhysicsCompiledFixturesComponent compiled() {
            return world.getMapper(
                    PhysicsCompiledFixturesComponent.class).get(owner);
        }
    }

    private static SpatialBlockData block(int id, float x, float y) {
        SpatialBlockData block = new SpatialBlockData();
        block.id = id;
        block.structureId = id;
        block.x = x;
        block.y = y;
        block.width = 1f;
        block.depth = 1f;
        block.altitude = 0f;
        block.beginAuthoredLinkedTileRefs();
        block.addLinkedTileRef(Math.round(x), Math.round(y), 1);
        return block;
    }

    private static float[] vertices(
            PhysicsCompiledFixturesComponent compiled) {
        float[] source = compiled.fixtures.first().polygonVertices;
        float[] copy = new float[source.length];
        System.arraycopy(source, 0, copy, 0, source.length);
        return copy;
    }
}
