package games.pixscape.studio.ui.main;

import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.component.physics.PhysicsRuntimeBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsRuntimeJointComponent;
import games.pixscape.runtime.system.Box2dSyncSystem;
import games.pixscape.studio.service.physics.PhysicsJointPropertyService.Point;
import games.pixscape.studio.service.physics.ScenePhysicsSettingsService.Request;
import org.junit.Test;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

/** Exercise the canvas binding that disposes and recreates the native world on activation replay. */
public class PhysicsJointHistoryGlTest {
    @Test
    public void redoRebuildsTheJointInTheReactivatedScene() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("jointHistory"));
            addImage(file.parent(), "part", 16, 16);
            open(app, file);
            app.render();
            var ctx = app.getSceneEditorContext();
            var ops = app.getCanvas().getEditorOps();
            int chassis = ops.createStandaloneSprite("part.png", 100, 160, "Chassis");
            int wheel = ops.createStandaloneSprite("part.png", 100, 64, "Wheel");
            app.render();
            var history = ctx.historyManager();
            int start = history.getCursor();
            var scene = ctx.scenePhysics();
            scene.apply(scene.prepare(new Request(true, 0f, -9.81f, 64f)));
            app.render();
            var sync = ctx.world().getSystem(Box2dSyncSystem.class);
            var original = sync.getBox2d();
            for (int id : new int[]{chassis, wheel}) {
                ctx.bodies().apply(ctx.bodies().prepareAdd(id, PhysicsBodyComponent.DYNAMIC));
                app.render();
            }
            var plan = ctx.joints().add(PhysicsJointComponent.TYPE_WHEEL, chassis, wheel, new Point(100, 64));
            int created = ctx.joints().apply(plan);
            app.render();
            long key = history.historyIds().historyIdOfEntity(created);
            assertTrue(key > 0);

            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < 4; i++) {
                    history.undo();
                    app.render();
                }
                assertEquals(start, history.getCursor());
                assertNull(sync.getBox2d());
                assertTrue(original.isDisposed());

                for (int i = 0; i < 3; i++) {
                    history.redo();
                    app.render();
                }
                assertNotSame(original, sync.getBox2d());
                assertThrows(IllegalStateException.class, () -> ctx.joints().apply(plan));
                assertEquals(start + 3, history.getCursor());
                assertTrue(history.canRedo());
                history.redo();
                app.render();

                assertEquals(start + 4, history.getCursor());
                assertEquals(1, sync.getBox2d().world.getJointCount());
                int restored = history.historyIds().entityOfHistoryId(key);
                var joint = ctx.world().getMapper(PhysicsRuntimeJointComponent.class).get(restored);
                var bodies = ctx.world().getMapper(PhysicsRuntimeBodyComponent.class);
                assertSame(bodies.get(chassis).body, joint.joint.getBodyA());
                assertSame(bodies.get(wheel).body, joint.joint.getBodyB());
                original = sync.getBox2d();
            }
        });
    }
}
