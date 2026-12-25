package games.pixscape.studio.ui.main;

import games.pixscape.studio.automation.StudioAutomation;
import games.pixscape.studio.service.property.EntityPropertyService;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.math.Vector2;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.PixscapeIdentityComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.spatial.ActorSpatialRectangleData;
import games.pixscape.studio.history.commands.EditSpatialFootprintCommand;
import games.pixscape.studio.history.commands.ToggleSpatialActorCommand;
import games.pixscape.studio.history.commands.SetFootprintInheritanceCommand;
import games.pixscape.studio.history.commands.RemoveSpatialSubtreeCommand;
import games.pixscape.studio.history.commands.EditAnimationCommand;
import games.pixscape.studio.service.SpatialActorShapeSupport;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.ui.widget.ActorSpatialRectangleCanvasEditor;
import games.pixscape.studio.ui.widget.FloatField;
import org.junit.Test;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

/** Exercises the real Stage gesture listeners, rather than only their history commands. */
public class ActorSpatialCanvasEditingGlTest {
    @Test
    public void automationCannotReadOrWriteAnUncommittedSpatialGesture() throws Exception {
        withStudio(850, (studio, root) -> {
            var file = project(studio, root);
            addImage(root, "anchors", 160, 240);
            open(studio, file);
            ((TopMenuBar) field(studio, "topMenuBar")).beginProject();
            var canvas = studio.getCanvas();
            var ctx = canvas.getAttachedSceneContext();
            ctx.world().getMapper(LayerComponent.class).get(ctx.layerService().getLayerEntity(0)).spatialEnabled = true;
            int id = canvas.getEditorOps().createStandaloneSprite("anchors.png", 0, 0);
            ctx.world().process();
            ctx.historyManager().execute(new ToggleSpatialActorCommand(ctx.world(), ctx.historyManager().historyIds(),
                    id, true, true, new SpatialFootprintComponent()));
            ctx.selectionService().selectOnly(id);
            canvas.focusCameraAt(80, 120);
            awaitAtlas(studio);
            var overlay = (ActorSpatialRectangleCanvasEditor) studio.getUiStage().getRoot()
                    .findActor("actor-spatial-rectangle-editor");
            center(studio, overlay);
            var remote = studio.automationSession();
            var scene = remote.scene(new StudioAutomation.Page(0, 10));
            var read = new StudioAutomation.Read(scene.sceneRef(), scene.revision());
            var ref = scene.sprites().getFirst().entityRef();
            var properties = remote.editableProperties(read, ref);
            String token = (String) ((java.util.Map<?, ?>) properties.get("spatial")).get("binding");
            var original = rectangle(ctx, id).copy();
            var foot = ctx.world().getMapper(SpatialFootprintComponent.class).get(id);
            var circle = EditSpatialFootprintCommand.Snapshot.capture(foot);
            for (int index : new int[]{0, 5}) {
                Vector2 start = handle(studio, overlay, index);
                press(studio, overlay, start);
                var end = start.cpy().add(16, -9);
                studio.getUiStage().touchDragged(Math.round(end.x), Math.round(end.y), 0);
                assertTrue(index == 0 ? !original.same(rectangle(ctx, id))
                        : !circle.equals(EditSpatialFootprintCommand.Snapshot.capture(foot)));
                assertEquals("BUSY", assertThrows(StudioAutomation.Failure.class,
                        () -> remote.editableProperties(read, ref)).getMessage());
                assertEquals("BUSY", assertThrows(StudioAutomation.Failure.class, () -> remote.setProperties(
                        scene.sceneRef(), ref, scene.revision(), java.util.Map.of("spatial.visual.pivotX", 7), token)).getMessage());
                if (index == 0) {
                    studio.getUiStage().keyDown(Input.Keys.ESCAPE);
                } else {
                    ctx.selectionService().clearSelection();
                    studio.render();
                }
                assertFalse(overlay.isDragging());
                release(studio, end);
                assertTrue(original.same(rectangle(ctx, id)));
                assertEquals(circle, EditSpatialFootprintCommand.Snapshot.capture(foot));
                assertEquals(properties, remote.editableProperties(read, ref));
            }
        });
    }

    @Test
    public void coincidentHandlesAndInspectorEditsKeepIndependentAnchorsAfterReload() throws Exception {
        withStudio(850, (studio, root) -> {
            var file = project(studio, root);
            addImage(root, "anchors", 160, 240);
            open(studio, file);
            ((TopMenuBar) field(studio, "topMenuBar")).beginProject();
            var canvas = studio.getCanvas();
            var ctx = canvas.getAttachedSceneContext();
            ctx.sceneMeta().physicsEnabled = false;
            ctx.world().getMapper(LayerComponent.class).get(ctx.layerService().getLayerEntity(0)).spatialEnabled = true;
            int entity = canvas.getEditorOps().createStandaloneSprite("anchors.png", 0, 0);
            ctx.world().process();
            ctx.historyManager().execute(new ToggleSpatialActorCommand(ctx.world(), ctx.historyManager().historyIds(),
                    entity, true, true, new SpatialFootprintComponent()));
            ctx.world().getMapper(games.pixscape.runtime.component.SurfaceLightingComponent.class).create(entity).shadowCaster = true;
            ctx.sceneMeta().lightingEnabled = true;
            ctx.world().getSystem(games.pixscape.studio.system.StudioRenderSubmitSystem.class).setLightingEnabled(true);
            ctx.selectionService().selectOnly(entity);
            canvas.focusCameraAt(80, 120);
            studio.render();
            numeric(studio, "actor-spatial-rectangle-4", 0);
            numeric(studio, "actor-spatial-rectangle-5", 0);
            numeric(studio, "spatial-footprint-1", 32);
            var overlay = (ActorSpatialRectangleCanvasEditor) studio.getUiStage().getRoot()
                    .findActor("actor-spatial-rectangle-editor");
            center(studio, overlay);
            var history = ctx.historyManager();
            var foot = ctx.world().getMapper(SpatialFootprintComponent.class).get(entity);
            var originalFoot = EditSpatialFootprintCommand.Snapshot.capture(foot);
            var originalRectangle = rectangle(ctx, entity).copy();
            assertEquals(handle(studio, overlay, 0), handle(studio, overlay, 4));

            // Normal visual editing picks the pivot; footprint inspection picks the center at the same point.
            Vector2 point = handle(studio, overlay, 0);
            press(studio, overlay, point);
            assertEquals(0, field(overlay, "handle"));
            var end = point.cpy().add(18, -14);
            studio.getUiStage().touchDragged(Math.round(end.x), Math.round(end.y), 0);
            assertEquals(originalFoot, EditSpatialFootprintCommand.Snapshot.capture(foot));
            release(studio, end);
            history.undo();
            assertTrue(originalRectangle.same(rectangle(ctx, entity)));

            ctx.selectionService().inspectFootprint(entity);
            studio.render();
            int cursor = history.getCursor();
            for (boolean cancel : new boolean[]{true, false}) {
                point = handle(studio, overlay, 4);
                press(studio, overlay, point);
                assertEquals(4, field(overlay, "handle"));
                end = point.cpy().add(18, -14);
                studio.getUiStage().touchDragged(Math.round(end.x), Math.round(end.y), 0);
                studio.render();
                assertTrue(originalRectangle.same(rectangle(ctx, entity)));
                assertRuntimePivot(studio, ctx, entity);
                assertEquals(cursor, history.getCursor());
                if (cancel) {
                    studio.getUiStage().keyDown(Input.Keys.ESCAPE);
                    assertEquals(originalFoot, EditSpatialFootprintCommand.Snapshot.capture(foot));
                    assertTrue(originalRectangle.same(rectangle(ctx, entity)));
                }
                release(studio, end);
            }
            assertEquals(cursor + 1, history.getCursor());
            var afterFoot = EditSpatialFootprintCommand.Snapshot.capture(foot);
            var afterRectangle = rectangle(ctx, entity).copy();
            history.undo();
            assertEquals(originalFoot, EditSpatialFootprintCommand.Snapshot.capture(foot));
            assertTrue(originalRectangle.same(rectangle(ctx, entity)));
            history.redo();
            assertEquals(afterFoot, EditSpatialFootprintCommand.Snapshot.capture(foot));
            assertTrue(afterRectangle.same(rectangle(ctx, entity)));

            ctx.selectionService().selectOnly(entity);
            studio.render();
            var preservedPivot = ownerOrigin(ctx, entity).add(afterRectangle.pivotX, afterRectangle.pivotY);
            numeric(studio, "spatial-footprint-2", foot.localOffsetXPx + 23);
            numeric(studio, "spatial-footprint-3", foot.localOffsetYPx - 19);
            assertEquals(preservedPivot.x, ownerOrigin(ctx, entity).x + rectangle(ctx, entity).pivotX, .001f);
            assertEquals(preservedPivot.y, ownerOrigin(ctx, entity).y + rectangle(ctx, entity).pivotY, .001f);
            var beforeRadius = rectangle(ctx, entity).copy();
            numeric(studio, "spatial-footprint-1", foot.radiusPx + 8);
            assertTrue(beforeRadius.same(rectangle(ctx, entity)));
            var beforePivot = EditSpatialFootprintCommand.Snapshot.capture(foot);
            numeric(studio, "actor-spatial-rectangle-4", rectangle(ctx, entity).pivotX + 13);
            numeric(studio, "actor-spatial-rectangle-5", rectangle(ctx, entity).pivotY - 7);
            assertEquals(beforePivot, EditSpatialFootprintCommand.Snapshot.capture(foot));
            studio.render();
            assertPivotMatchesRuntime(studio, ctx, overlay, entity);
            var expectedRectangle = rectangle(ctx, entity).copy();
            int stableId = ctx.world().getMapper(PixscapeIdentityComponent.class).get(entity).stableId;
            awaitAtlas(studio);
            center(studio, overlay);
            var expectedHandles = inspectOverlay(studio, ctx, overlay, entity);
            SceneService.saveScene(ctx.world(), root.child("scenes/scene1.json"), false);
            ProjectConfig.ProjectIO.saveProject(ProjectConfig.getInstance(), file);
            open(studio, file);
            ((TopMenuBar) field(studio, "topMenuBar")).beginProject();
            ctx = canvas.getAttachedSceneContext();
            entity = ctx.identityRegistry().findByStableId(stableId);
            assertEquals(beforePivot, EditSpatialFootprintCommand.Snapshot.capture(
                    ctx.world().getMapper(SpatialFootprintComponent.class).get(entity)));
            assertTrue(expectedRectangle.same(rectangle(ctx, entity)));
            ctx.selectionService().selectOnly(entity);
            studio.render();
            center(studio, overlay);
            var restored = inspectOverlay(studio, ctx, overlay, entity);
            for (int i = 0; i < restored.length; i++) {
                assertTrue(expectedHandles[i].epsilonEquals(restored[i], .01f));
            }
        });
    }

    private static Vector2[] inspectOverlay(StudioApplicationAdapter studio, SceneEditorContext ctx,
                                             ActorSpatialRectangleCanvasEditor overlay, int entity) throws Exception {
        FloatField radius = studio.getUiStage().getRoot().findActor("spatial-footprint-1");
        var inspector = radius.firstAscendant(games.pixscape.studio.ui.property.entityproperties.EntityProperties.class);
        inspector.revealSpatial();
        for (int i = 0; i < 5; i++) {
            studio.getUiStage().act(.1f);
            studio.render();
        }
        inspector.revealSpatial();
        studio.render();
        var target = ctx.entityProperties().target(entity);
        for (var group : java.util.List.of(EntityPropertyService.FOOTPRINT, EntityPropertyService.VISUAL)) {
            String prefix = group == EntityPropertyService.FOOTPRINT ? "spatial-footprint-" : "actor-spatial-rectangle-";
            for (int i = 0; i < group.size(); i++) {
                FloatField field = studio.getUiStage().getRoot().findActor(prefix + i);
                assertFalse(field.isDisabled());
                assertEquals(target.describe(group.get(i)).value(), Float.parseFloat(field.getText()), .0051f);
            }
        }
        Vector2[] result = new Vector2[6];
        for (int i = 0; i < result.length; i++) {
            result[i] = handle(studio, overlay, i);
        }
        // Isolate the pixels contributed by the overlay, independent of the scene underneath.
        var graphics = com.badlogic.gdx.Gdx.graphics;
        float sx = (float) graphics.getBackBufferWidth() / graphics.getWidth();
        float sy = (float) graphics.getBackBufferHeight() / graphics.getHeight();
        for (int index : new int[]{0, 4}) {
            int x = Math.round(result[index].x * sx);
            int y = graphics.getBackBufferHeight() - Math.round(result[index].y * sy);
            var drawn = com.badlogic.gdx.graphics.Pixmap.createFromFrameBuffer(x - 5, y - 5, 11, 11);
            try {
                overlay.setVisible(false);
                studio.render();
                var plain = com.badlogic.gdx.graphics.Pixmap.createFromFrameBuffer(x - 5, y - 5, 11, 11);
                try {
                    int changed = 0;
                    for (int i = 0; i < 121; i++) {
                        if (drawn.getPixel(i % 11, i / 11) != plain.getPixel(i % 11, i / 11)) {
                            changed++;
                        }
                    }
                    assertTrue("Missing rendered handle " + index, changed >= 10);
                } finally {
                    plain.dispose();
                }
            } finally {
                drawn.dispose();
                overlay.setVisible(true);
                studio.render();
            }
        }
        return result;
    }

    @Test
    public void initializedRectangleGesturesPreserveOtherSettingsAndHistory() throws Exception {
        withStudio(850, (studio, root) -> {
            var file = project(studio, root);
            addImage(root, "spatial", 160, 240);
            var database = games.pixscape.studio.asset.AssetMetaDatabase.load(root.child("assets.json"));
            var animationMeta = (games.pixscape.studio.asset.AnimationAssetMeta) database.registerIfAbsent(
                    games.pixscape.studio.asset.AssetType.ANIMATION, "spatial-clips", "orig/animations/spatial-clips",
                    games.pixscape.studio.asset.AssetMeta.AssetScope.USER);
            animationMeta.frameCount = 2;
            animationMeta.fps = 8;
            animationMeta.currentClip = "idle";
            animationMeta.clips.put("idle", new games.pixscape.studio.asset.AnimationClipMeta(0, 0));
            animationMeta.clips.put("walk", new games.pixscape.studio.asset.AnimationClipMeta(1, 1));
            for (int frame = 0; frame < 2; frame++) {
                root.child("orig/images/spatial.png").copyTo(root.child("orig/animations/spatial-clips/frame" + frame + ".png"));
            }
            database.save(root.child("assets.json"));
            open(studio, file);
            ((TopMenuBar) field(studio, "topMenuBar")).beginProject();
            var canvas = studio.getCanvas();
            var ctx = canvas.getAttachedSceneContext();
            ctx.sceneMeta().physicsEnabled = false;
            ctx.world().getMapper(LayerComponent.class).get(ctx.layerService().getLayerEntity(0)).spatialEnabled = true;
            int entity = canvas.getEditorOps().createStandaloneSprite("spatial.png", 0, 0);
            ctx.world().process();
            ctx.historyManager().execute(new ToggleSpatialActorCommand(ctx.world(), ctx.historyManager().historyIds(),
                    entity, true, true, new SpatialFootprintComponent()));
            assertNotNull(rectangle(ctx, entity));
            ctx.selectionService().selectOnly(entity);
            canvas.focusCameraAt(80, 120);
            studio.render();
            studio.render();
            numeric(studio, "actor-spatial-rectangle-0", 96);
            numeric(studio, "actor-spatial-rectangle-1", 120);
            numeric(studio, "actor-spatial-rectangle-2", 32);
            numeric(studio, "actor-spatial-rectangle-3", 80);
            numeric(studio, "actor-spatial-rectangle-4", -70);
            numeric(studio, "actor-spatial-rectangle-5", -50);
            numeric(studio, "spatial-footprint-1", 32);
            assertEquals(0.6f, rectangle(ctx, entity).width, 0);
            assertEquals(-70f, rectangle(ctx, entity).pivotX, 0);
            var overlay = (ActorSpatialRectangleCanvasEditor) studio.getUiStage().getRoot()
                    .findActor("actor-spatial-rectangle-editor");
            assertNotNull(overlay);
            center(studio, overlay);

            for (int index : new int[]{2, 3, 1, 0, 4, 5}) {
                checkGesture(studio, ctx, overlay, entity, index);
            }
            ctx.sceneMeta().physicsEnabled = true;
            canvas.getPhysicsService().ensurePhysics(entity);
            ctx.world().process();
            var shapes = ctx.world().getMapper(PhysicsShapesComponent.class).get(entity);
            var expectedShape = shapes.shapes.first().copy();
            checkGesture(studio, ctx, overlay, entity, 2);
            checkGesture(studio, ctx, overlay, entity, 0);
            assertTrue(expectedShape.contentEquals(shapes.shapes.first()));

            canvas.getPhysicsService().removePhysics(entity);
            ctx.sceneMeta().physicsEnabled = false;
            var parentRectangle = rectangle(ctx, entity).copy();
            int child = canvas.getEditorOps().createStandaloneSpriteInGameObject(entity, "spatial.png", "Child");
            int sibling = canvas.getEditorOps().createStandaloneSpriteInGameObject(entity, "spatial.png", "Sibling");
            ctx.world().process();
            assertNotNull("Creation under a spatial parent initializes the representation", rectangle(ctx, child));
            assertEquals(entity, SpatialActorShapeSupport.owner(ctx.world(), child));
            var siblingRectangle = rectangle(ctx, sibling).copy();
            var parentTransform = ctx.world().getMapper(games.pixscape.runtime.component.TransformComponent.class).get(entity);
            parentTransform.rotationRad = .4f;
            parentTransform.scaleX = parentTransform.scaleY = 1.3f;
            ctx.world().getSystem(games.pixscape.runtime.system.DirtyTrackerSystem.class)
                    .geometry(entity, games.pixscape.runtime.render.GeometryDirty.ALL);
            ctx.world().process();
            ctx.selectionService().selectOnly(child);
            studio.render();
            numeric(studio, "actor-spatial-rectangle-0", 90);
            numeric(studio, "actor-spatial-rectangle-3", 40);
            numeric(studio, "actor-spatial-rectangle-4", -60);
            center(studio, overlay);
            checkGesture(studio, ctx, overlay, child, 2);
            for (boolean inherited : new boolean[]{false, true}) {
                ctx.historyManager().execute(new SetFootprintInheritanceCommand(ctx.world(),
                        ctx.historyManager().historyIds(), child, inherited, ctx.documentType()));
                ctx.world().process();
                assertEquals(inherited ? entity : child, SpatialActorShapeSupport.owner(ctx.world(), child));
                checkGesture(studio, ctx, overlay, child, 2);
                checkGesture(studio, ctx, overlay, child, 0);
                checkGesture(studio, ctx, overlay, child, 4);
                checkGesture(studio, ctx, overlay, child, 5);
            }
            assertTrue(parentRectangle.same(rectangle(ctx, entity)));
            assertTrue(siblingRectangle.same(rectangle(ctx, sibling)));
            var childRectangle = rectangle(ctx, child).copy();
            ctx.historyManager().execute(new RemoveSpatialSubtreeCommand(ctx.world(), ctx.historyManager().historyIds(), entity));
            for (int cycle = 0; cycle < 3; cycle++) {
                ctx.world().process();
                assertEquals(-1, SpatialActorShapeSupport.owner(ctx.world(), child));
                assertTrue(childRectangle.same(rectangle(ctx, child)));
                ctx.historyManager().undo();
                ctx.world().process();
                assertEquals(entity, SpatialActorShapeSupport.owner(ctx.world(), child));
                ctx.historyManager().redo();
            }
            ctx.historyManager().undo();
            ctx.world().process();
            checkGesture(studio, ctx, overlay, child, 2);
            int childStableId = ctx.world().getMapper(PixscapeIdentityComponent.class).get(child).stableId;
            awaitAtlas(studio);
            SceneService.saveScene(ctx.world(), root.child("scenes/scene1.json"), false);
            ProjectConfig.ProjectIO.saveProject(ProjectConfig.getInstance(), file);
            open(studio, file);
            ((TopMenuBar) field(studio, "topMenuBar")).beginProject();
            ctx = canvas.getAttachedSceneContext();
            child = ctx.identityRegistry().findByStableId(childStableId);
            assertTrue(child >= 0);
            assertTrue(childRectangle.same(rectangle(ctx, child)));
            ctx.selectionService().selectOnly(child);
            studio.render();
            center(studio, overlay);
            checkGesture(studio, ctx, overlay, child, 2);

            int animation = canvas.getEditorOps().createAnimationSprite("spatial-clips", 0, 0);
            ctx.world().process();
            ctx.historyManager().execute(new ToggleSpatialActorCommand(ctx.world(), ctx.historyManager().historyIds(),
                    animation, true, true, new SpatialFootprintComponent()));
            ctx.selectionService().selectOnly(animation);
            studio.render();
            numeric(studio, "actor-spatial-rectangle-0", 90);
            numeric(studio, "actor-spatial-rectangle-3", 40);
            numeric(studio, "actor-spatial-rectangle-4", -60);
            center(studio, overlay);
            checkGesture(studio, ctx, overlay, animation, 2);
            var idle = rectangle(ctx, animation).copy();
            // Inactive clip data must also stay unchanged when the footprint moves.
            var beforeClips = ctx.world().getMapper(SpatialRepresentationComponent.class).get(animation).rectangles.copy();
            var animationFoot = ctx.world().getMapper(SpatialFootprintComponent.class).get(animation);
            numeric(studio, "spatial-footprint-2", animationFoot.localOffsetXPx + 27);
            for (var entry : beforeClips.clips) {
                for (var clipEntry : entry.value) {
                    assertPivotUnchanged(clipEntry.value, ctx.world().getMapper(SpatialRepresentationComponent.class)
                            .get(animation).rectangles.get(entry.key, clipEntry.key));
                }
            }
            idle = rectangle(ctx, animation).copy();
            var component = ctx.world().getMapper(AnimationComponent.class).get(animation);
            var asset = ctx.world().getMapper(AssetRefComponent.class).get(animation);
            var beforeClip = EditAnimationCommand.Snapshot.capture(component, asset);
            var afterClip = beforeClip.copy();
            afterClip.currentClip = "walk";
            ctx.historyManager().execute(new EditAnimationCommand(ctx.world(), ctx.historyManager().historyIds(),
                    animation, beforeClip, afterClip, null, null));
            studio.render();
            var spatial = ctx.world().getMapper(SpatialRepresentationComponent.class).get(animation);
            assertTrue(idle.same(rectangle(ctx, animation)));
            assertNull(spatial.rectangles.get(asset.assetId, "walk"));
            numeric(studio, "actor-spatial-rectangle-0", 110);
            assertNotNull(spatial.rectangles.get(asset.assetId, "walk"));
            var editedWalk = idle.copy();
            editedWalk.width = 110f / 160f;
            assertTrue(editedWalk.same(rectangle(ctx, animation)));
            ctx.historyManager().undo();
            studio.render();
            assertNull(spatial.rectangles.get(asset.assetId, "walk"));
            assertTrue(idle.same(rectangle(ctx, animation)));
            ctx.historyManager().redo();
            studio.render();
            assertTrue(editedWalk.same(spatial.rectangles.get(asset.assetId, "walk")));
            numeric(studio, "actor-spatial-rectangle-3", 60);
            numeric(studio, "actor-spatial-rectangle-4", -40);
            center(studio, overlay);
            checkGesture(studio, ctx, overlay, animation, 3);
            checkGesture(studio, ctx, overlay, animation, 0);
            var walk = rectangle(ctx, animation).copy();
            assertTrue(idle.same(ctx.world().getMapper(SpatialRepresentationComponent.class).get(animation)
                    .rectangles.get(asset.assetId, "idle")));
            int animationStableId = ctx.world().getMapper(PixscapeIdentityComponent.class).get(animation).stableId;
            awaitAtlas(studio);
            SceneService.saveScene(ctx.world(), root.child("scenes/scene1.json"), false);
            ProjectConfig.ProjectIO.saveProject(ProjectConfig.getInstance(), file);
            open(studio, file);
            ((TopMenuBar) field(studio, "topMenuBar")).beginProject();
            ctx = canvas.getAttachedSceneContext();
            animation = ctx.identityRegistry().findByStableId(animationStableId);
            assertTrue(walk.same(rectangle(ctx, animation)));
            assertTrue(idle.same(ctx.world().getMapper(SpatialRepresentationComponent.class).get(animation)
                    .rectangles.get(animationMeta.id(), "idle")));
            ctx.selectionService().selectOnly(animation);
            studio.render();
            center(studio, overlay);
            checkGesture(studio, ctx, overlay, animation, 2);
        });
    }

    private static void checkGesture(StudioApplicationAdapter studio, SceneEditorContext ctx,
            ActorSpatialRectangleCanvasEditor overlay, int entity, int index) throws Exception {
        var history = ctx.historyManager();
        var before = rectangle(ctx, entity).copy();
        int owner = SpatialActorShapeSupport.owner(ctx.world(), entity);
        var footprint = EditSpatialFootprintCommand.Snapshot.capture(
                ctx.world().getMapper(SpatialFootprintComponent.class).get(owner));
        int cursor = history.getCursor();
        Vector2 start = handle(studio, overlay, index);
        press(studio, overlay, start);
        assertEquals("Picked handle", index, field(overlay, "handle"));
        release(studio, start);
        assertEquals("Click without movement", cursor, history.getCursor());
        assertTrue(before.same(rectangle(ctx, entity)));

        for (boolean escape : new boolean[]{true, false}) {
            start = handle(studio, overlay, index);
            press(studio, overlay, start);
            studio.getUiStage().touchDragged(Math.round(start.x + 18), Math.round(start.y - 14), 0);
            assertEquals("Preview has no history entry", cursor, history.getCursor());
            if (escape) {
                studio.getUiStage().keyDown(Input.Keys.ESCAPE);
                release(studio, start);
            } else {
                studio.getUiStage().cancelTouchFocus();
            }
            assertFalse(overlay.isDragging());
            assertTrue(before.same(rectangle(ctx, entity)));
            assertEquals(footprint, EditSpatialFootprintCommand.Snapshot.capture(
                    ctx.world().getMapper(SpatialFootprintComponent.class).get(owner)));
            assertEquals(cursor, history.getCursor());
        }
        start = handle(studio, overlay, index);
        Vector2 end = new Vector2(start).add(18, -14);
        press(studio, overlay, start);
        studio.getUiStage().touchDragged(Math.round(end.x), Math.round(end.y), 0);
        release(studio, end);
        assertFalse(overlay.isDragging());
        assertEquals("One command per completed gesture", cursor + 1, history.getCursor());
        ActorSpatialRectangleData after = rectangle(ctx, entity).copy();
        var afterFootprint = EditSpatialFootprintCommand.Snapshot.capture(
                ctx.world().getMapper(SpatialFootprintComponent.class).get(owner));
        if (index >= 4) {
            assertPivotUnchanged(before, after);
            assertNotEquals(footprint, afterFootprint);
        } else {
            assertEquals(footprint, afterFootprint);
            assertFalse(before.same(after));
            if (index != 0) {
                assertEquals(before.pivotX, after.pivotX, 0);
                assertEquals(before.pivotY, after.pivotY, 0);
            } else {
                assertEquals(before.x, after.x, 0);
                assertEquals(before.y, after.y, 0);
                assertEquals(before.width, after.width, 0);
                assertEquals(before.height, after.height, 0);
            }
        }
        for (int cycle = 0; cycle < 3; cycle++) {
            history.undo();
            assertTrue(before.same(rectangle(ctx, entity)));
            assertEquals(footprint, EditSpatialFootprintCommand.Snapshot.capture(
                    ctx.world().getMapper(SpatialFootprintComponent.class).get(owner)));
            history.redo();
            assertTrue(after.same(rectangle(ctx, entity)));
            assertEquals(afterFootprint, EditSpatialFootprintCommand.Snapshot.capture(
                    ctx.world().getMapper(SpatialFootprintComponent.class).get(owner)));
            assertEquals(entity, ctx.selectionService().getFirstSelectedEntityId());
        }
        history.undo();
    }

    private static ActorSpatialRectangleData rectangle(SceneEditorContext ctx, int entity) {
        var asset = ctx.world().getMapper(AssetRefComponent.class).get(entity);
        var animation = ctx.world().getMapper(AnimationComponent.class).getSafe(entity, null);
        return ctx.world().getMapper(SpatialRepresentationComponent.class).get(entity).rectangles
                .resolve(asset.assetId, animation == null ? null : animation.currentClip);
    }

    private static void assertRuntimePivot(StudioApplicationAdapter studio, SceneEditorContext ctx, int entity) throws Exception {
        var queue = (games.pixscape.runtime.render.FrameRenderQueue) field(studio.getCanvas(), "frameQueue");
        var surface = queue.lighting.entities.get(entity);
        assertNotNull(surface);
        assertNotNull(surface.actorShadowRectangle);
        var bounds = new games.pixscape.runtime.render.lighting.LightingFrame.Caster();
        surface.actorShadowRectangle.bounds(bounds);
        int owner = SpatialActorShapeSupport.owner(ctx.world(), entity);
        var expected = ownerOrigin(ctx, owner).add(rectangle(ctx, entity).pivotX, rectangle(ctx, entity).pivotY);
        float x = (bounds.minX + bounds.maxX) * .5f, y = (bounds.minY + bounds.maxY) * .5f;
        float altitude = ctx.world().getMapper(SpatialFootprintComponent.class).get(owner).altitude;
        assertEquals(expected.x, games.pixscape.runtime.render.lighting.LightingCoordinates.screenX(x, y), .001f);
        assertEquals(expected.y, games.pixscape.runtime.render.lighting.LightingCoordinates.screenY(x, y, altitude), .001f);
    }

    private static void assertPivotMatchesRuntime(StudioApplicationAdapter studio, SceneEditorContext ctx,
                                                  ActorSpatialRectangleCanvasEditor overlay, int entity) throws Exception {
        assertRuntimePivot(studio, ctx, entity);
        var actual = handle(studio, overlay, 0);
        studio.getCanvas().getGridStage().screenToStageCoordinates(actual);
        var expected = ownerOrigin(ctx, SpatialActorShapeSupport.owner(ctx.world(), entity))
                .add(rectangle(ctx, entity).pivotX, rectangle(ctx, entity).pivotY);
        assertEquals(expected.x, actual.x, .001f);
        assertEquals(expected.y, actual.y, .001f);
    }

    static Vector2 ownerOrigin(SceneEditorContext ctx, int owner) {
        var poses = ctx.world().getSystem(games.pixscape.runtime.system.GameObjectHierarchySystem.class).worldTransforms();
        return new Vector2(poses.x[owner], poses.y[owner]);
    }

    static void assertPivotUnchanged(ActorSpatialRectangleData before, ActorSpatialRectangleData after) {
        assertEquals(before.x, after.x, 0);
        assertEquals(before.y, after.y, 0);
        assertEquals(before.width, after.width, 0);
        assertEquals(before.height, after.height, 0);
        assertEquals(before.pivotX, after.pivotX, 0);
        assertEquals(before.pivotY, after.pivotY, 0);
    }

    private static void center(StudioApplicationAdapter studio, ActorSpatialRectangleCanvasEditor overlay) throws Exception {
        Vector2 actual = handle(studio, overlay, 1);
        Vector2 desired = new Vector2(500, 400);
        var canvas = studio.getCanvas();
        canvas.getGridStage().screenToStageCoordinates(actual);
        canvas.getGridStage().screenToStageCoordinates(desired);
        var camera = canvas.getGridStage().getCamera();
        canvas.focusCameraAt(camera.position.x + actual.x - desired.x, camera.position.y + actual.y - desired.y);
        studio.render();
    }

    private static void awaitAtlas(StudioApplicationAdapter studio) throws Exception {
        var atlas = studio.getCanvas().getAtlasService();
        long deadline = System.nanoTime() + 15_000_000_000L;
        studio.render();
        while (atlas.hasAsyncPackQueuedOrRunningFor("scene1")) {
            assertTrue("Atlas publication deadline", System.nanoTime() < deadline);
            Thread.sleep(10);
            studio.render();
        }
        studio.render();
    }

    private static void numeric(StudioApplicationAdapter studio, String name, float value) {
        FloatField input = studio.getUiStage().getRoot().findActor(name);
        assertNotNull(name, input);
        input.setText(Float.toString(value));
        input.commit();
    }

    private static Vector2 handle(StudioApplicationAdapter studio, ActorSpatialRectangleCanvasEditor overlay, int index)
            throws Exception {
        var positions = ActorSpatialRectangleCanvasEditor.class.getDeclaredMethod("positions");
        positions.setAccessible(true);
        assertTrue((Boolean) positions.invoke(overlay));
        Vector2 point = new Vector2(((Vector2[]) field(overlay, "handles"))[index]);
        return studio.getUiStage().stageToScreenCoordinates(point);
    }

    private static void press(StudioApplicationAdapter studio, ActorSpatialRectangleCanvasEditor overlay, Vector2 point) {
        assertTrue("Stage touch at " + point, studio.getUiStage().touchDown(Math.round(point.x), Math.round(point.y), 0, Input.Buttons.LEFT));
        assertTrue("The Stage must pick the spatial handle", overlay.isDragging());
    }

    private static void release(StudioApplicationAdapter studio, Vector2 point) {
        studio.getUiStage().touchUp(Math.round(point.x), Math.round(point.y), 0, Input.Buttons.LEFT);
    }
}
