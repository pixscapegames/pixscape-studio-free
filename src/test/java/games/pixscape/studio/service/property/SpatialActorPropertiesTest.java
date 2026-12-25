package games.pixscape.studio.service.property;

import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.DimensionsComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.spatial.ActorSpatialRectangleData;
import games.pixscape.runtime.spatial.ActorSpatialRectangles;
import games.pixscape.studio.history.commands.EditSpatialFootprintCommand.Snapshot;
import games.pixscape.studio.service.AlignServiceTest.Fixture;
import games.pixscape.studio.service.property.EntityPropertyService.Target;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static games.pixscape.studio.service.property.EntityPropertyService.*;
import static games.pixscape.studio.service.property.EntityPropertyService.Status.*;
import static org.junit.Assert.*;

public class SpatialActorPropertiesTest {
    private Fixture f;
    private int owner, actor, sibling, layer;
    private SpatialFootprintComponent circle;
    private DimensionsComponent size;

    @Before
    public void open() throws Exception {
        f = new Fixture();
        f.context.sceneMeta().physicsEnabled = false;
        layer = f.context.layerService().getLayerEntity(0);
        f.world.getMapper(LayerComponent.class).get(layer).spatialEnabled = true;
        owner = f.root(35, 129);
        circle = f.world.getMapper(SpatialFootprintComponent.class).create(owner);
        circle.radiusPx = 40;
        actor = visual();
        sibling = visual();
        size = f.world.getMapper(DimensionsComponent.class).get(actor);
        f.process();
        f.context.markSaved();
    }

    private int visual() {
        int id = f.sprite(15, 23, 160, 96);
        f.t.get(id).originX = 47;
        f.t.get(id).scaleX = -1;
        f.attach(id, owner);
        var table = new ActorSpatialRectangles();
        table.staticRectangle = new ActorSpatialRectangleData();
        f.world.getMapper(SpatialRepresentationComponent.class).create(id).rectangles = table;
        return id;
    }

    @After
    public void close() {
        f.close();
    }

    private ActorSpatialRectangles table(int id) {
        return f.world.getMapper(SpatialRepresentationComponent.class).get(id).rectangles;
    }

    private Target target(int id) {
        return f.context.entityProperties().target(id);
    }

    private AnimationComponent clips() {
        var animation = f.world.getMapper(AnimationComponent.class).create(actor);
        f.world.getMapper(AssetRefComponent.class).create(actor).assetId = 7;
        animation.currentClip = "idle";
        var zone = new ActorSpatialRectangleData();
        zone.width = .5f;
        table(actor).put(7, "idle", zone);
        table(actor).bindInitial(7, "idle");
        return animation;
    }

    @Test
    public void childEditsItsOwnVisualInLocalPixelsAndCannotMoveTheSharedCircle() {
        var child = target(actor);
        var initial = Snapshot.capture(circle);
        var other = table(sibling).staticRectangle.copy();
        assertEquals(40f, child.describe(FOOTPRINT.get(1)).value(), 0);
        assertEquals(Reason.READ_ONLY, child.write(FOOTPRINT.get(1), 32f).reason());
        var values = Map.<Key<?>, Float>of(VISUAL.get(0), 80f, VISUAL.get(1), 72f, VISUAL.get(2), 16f,
                VISUAL.get(3), 12f, VISUAL.get(4), 8f, VISUAL.get(5), -6f);
        assertEquals(APPLIED, child.writeGroup(values).status());
        var r = table(actor).staticRectangle;
        assertArrayEquals(new float[]{.5f, .75f, .1f, .125f, 8, -6},
                new float[]{r.width, r.height, r.x, r.y, r.pivotX, r.pivotY}, 0);
        assertEquals(1, f.history.getCursor());
        assertEquals(UNCHANGED, child.writeGroup(values).status());
        assertEquals(APPLIED, child.write(VISUAL.get(4), 16f).status());
        var expected = r.copy();
        expected.pivotX = 16;
        assertTrue(expected.same(table(actor).staticRectangle));
        assertEquals(initial, Snapshot.capture(circle));
        assertTrue(other.same(table(sibling).staticRectangle));
        assertEquals(2, f.history.getCursor());
        f.history.undo();
        f.history.undo();
        assertFalse(f.context.isDirty());
        assertTrue(new ActorSpatialRectangleData().same(table(actor).staticRectangle));
    }

    @Test
    public void ownerChangesOneSnapshotAndRespectsLockAndEligibility() {
        var initial = Snapshot.capture(circle);
        var fields = Map.<Key<?>, Float>of(FOOTPRINT.get(0), -22f, FOOTPRINT.get(1), 32f,
                FOOTPRINT.get(2), 15f, FOOTPRINT.get(3), -19f);
        assertEquals(APPLIED, target(owner).writeGroup(fields).status());
        assertEquals(new Snapshot(-22, 15, -19, 32), Snapshot.capture(circle));
        assertEquals(1, f.history.getCursor());
        f.history.undo();
        assertEquals(initial, Snapshot.capture(circle));
        f.context.layerService().setLayerLocked(layer, true);
        assertEquals(REFUSED, target(owner).writeGroup(fields).status());
        assertEquals(REFUSED, target(actor).write(VISUAL.get(4), 9f).status());
        f.context.layerService().setLayerLocked(layer, false);
        f.world.getMapper(LayerComponent.class).get(layer).spatialEnabled = false;
        assertEquals(REFUSED, target(owner).writeGroup(fields).status());
        assertEquals(REFUSED, target(actor).write(VISUAL.get(1), 19f).status());
        assertTrue(f.history.canRedo());
        assertFalse(f.context.isDirty());
    }

    @Test
    public void invalidTailAndUnrepresentableConversionsPublishNothing() {
        var before = Snapshot.capture(circle);
        var table = table(actor);
        var original = table.staticRectangle.copy();
        long revision = f.history.getMutationRevision();
        long historyId = f.history.historyIds().historyIdOfEntity(actor);
        var values = new LinkedHashMap<Key<?>, Float>();
        values.put(VISUAL.get(4), 12f);
        for (float invalid : new float[]{0, -4, Float.NaN, Float.POSITIVE_INFINITY, Float.MIN_VALUE}) {
            values.put(VISUAL.get(0), invalid);
            assertEquals(REFUSED, target(actor).writeGroup(values).status());
        }
        assertEquals(REFUSED, target(owner).writeGroup(Map.of(FOOTPRINT.get(1), 6f, FOOTPRINT.get(0), Float.NaN)).status());
        for (float invalid : new float[]{0, -1, Float.NaN, Float.POSITIVE_INFINITY, Float.MIN_NORMAL}) {
            size.width = invalid;
            assertEquals(REFUSED, target(actor).write(VISUAL.get(0), Float.MAX_VALUE).status());
        }
        assertSame(table, table(actor));
        assertTrue(original.same(table.staticRectangle));
        assertEquals(before, Snapshot.capture(circle));
        assertEquals(historyId, f.history.historyIds().historyIdOfEntity(actor));
        assertEquals(revision, f.history.getMutationRevision());
        assertFalse(f.context.isDirty());
        assertFalse(f.history.canUndo());
        size.width = 93;
        assertEquals(APPLIED, target(actor).write(VISUAL.get(0), 147.23f).status());
        assertEquals(147.23f / 93, table(actor).staticRectangle.width, 0);
    }

    @Test
    public void effectiveClipIsNotMaterializedUntilAnActualEditAndUndoRestoresAbsence() {
        var animation = clips();
        assertEquals(80f, target(actor).describe(VISUAL.getFirst()).value(), 0);
        animation.currentClip = "walk";
        size.width = 240;
        size.height = 192;
        var child = target(actor);
        assertEquals(120f, child.describe(VISUAL.getFirst()).value(), 0);
        assertEquals(UNCHANGED, child.write(VISUAL.getFirst(), 120f).status());
        assertNull(table(actor).get(7, "walk"));
        assertFalse(f.history.canUndo());
        assertEquals(APPLIED, child.write(VISUAL.get(5), -6f).status());
        for (int i = 0; i < 100; i++) {
            assertEquals(-6, table(actor).get(7, "walk").pivotY, 0);
            assertEquals(.5f, table(actor).get(7, "walk").width, 0);
            f.history.undo();
            assertNull(table(actor).get(7, "walk"));
            assertSame(table(actor).get(7, "idle"), table(actor).resolve(7, "walk"));
            assertEquals(0, table(actor).resolve(7, "walk").pivotY, 0);
            f.history.redo();
        }
        f.history.undo();
        animation.currentClip = "idle";
        assertEquals(APPLIED, target(actor).write(VISUAL.get(4), 9f).status());
        assertEquals(9, table(actor).resolve(7, "walk").pivotX, 0);
        assertNull(table(actor).get(7, "walk"));
        f.history.undo();
        assertEquals(0, table(actor).resolve(7, "walk").pivotX, 0);
    }

    @Test
    public void identicalNumbersDoNotAuthorizeAChangedClipSizeOrSource() {
        var animation = clips();
        var key = VISUAL.get(4);
        var bound = target(actor);
        bound.describe(key);
        animation.currentClip = "other";
        assertEquals(Reason.INVALID_TARGET, bound.write(key, 5f).reason());
        bound = target(actor);
        bound.describe(key);
        table(actor).put(7, "other", table(actor).resolve(7, "other").copy());
        assertEquals(Reason.INVALID_TARGET, bound.write(key, 5f).reason());
        bound = target(actor);
        bound.describe(key);
        size.height = 200;
        assertEquals(Reason.INVALID_TARGET, bound.write(key, 5f).reason());
        assertFalse(f.history.canUndo());
    }

    @Test
    public void notificationFailureAfterPublicationLeavesAnUndoableEdit() {
        f.context.setDirtyStateListener(() -> {
            throw new IllegalStateException("Observer failed");
        });
        try {
            assertThrows(IllegalStateException.class, () -> target(actor).write(VISUAL.get(4), 18f));
            assertEquals(18, table(actor).staticRectangle.pivotX, 0);
            assertTrue(f.context.isDirty());
            assertEquals(1, f.history.getCursor());
        } finally {
            f.context.setDirtyStateListener(null);
        }
        f.history.undo();
        assertEquals(0, table(actor).staticRectangle.pivotX, 0);
        assertFalse(f.context.isDirty());
    }
}
