package games.pixscape.studio.service.physics;

import com.artemis.World;
import com.badlogic.gdx.math.Vector2;
import games.pixscape.runtime.service.Box2dWorldService;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.physics.ScenePhysicsSettingsService.Settings;

/** Real Box2D service without a canvas. Faults are one-shot and confined to the test binding. */
public final class ScenePhysicsFixture implements ScenePhysicsSettingsService.Binding, AutoCloseable {
    final SceneMeta meta;
    final HistoryManager history;
    public final ScenePhysicsSettingsService settings;
    Box2dWorldService box;
    boolean active = true;
    String fault;
    int notifications;

    public ScenePhysicsFixture(World world, SceneMeta meta, HistoryManager history) {
        this.meta = meta;
        this.history = history;
        settings = new ScenePhysicsSettingsService(world, meta, history, this);
        synchronize();
    }

    private void failAt(String point) {
        if (point.equals(fault)) {
            fault = null;
            throw new IllegalStateException(point);
        }
    }

    public boolean ready() {
        return active;
    }

    public boolean representable(float ppm) {
        return Float.isFinite(1000f / ppm);
    }

    public boolean empty() {
        return box == null || box.world.getBodyCount() == 0 && box.world.getJointCount() == 0;
    }

    public Object nativeWorld() {
        return box;
    }

    public boolean matches(Settings state) {
        if (!state.enabled()) {
            return box == null;
        }
        return box != null && !box.isDisposed() && box.ppm == state.ppm() && box.isDoSleep() == state.sleep()
                && box.world.getGravity().x == state.x() && box.world.getGravity().y == state.y();
    }

    public void synchronize() {
        if (meta.physicsEnabled) {
            if (box == null) {
                box = new Box2dWorldService(meta.pixelsPerMeter, new Vector2(meta.gravityX, meta.gravityY), meta.doSleep);
                failAt("init");
            }
            box.setGravity(meta.gravityX, meta.gravityY);
            failAt("gravity");
            box.setPpm(meta.pixelsPerMeter);
            failAt("scale");
        } else {
            failAt("detach");
            close();
        }
    }

    public void changed(Settings before, Settings after) {
        notifications++;
        if (before.ppm() != after.ppm()) {
            EventFlow.i().publish(new EventFlow.ScenePhysicsPixelsPerMeterChanged(after.ppm(), 0));
        }
        failAt("notify");
    }

    public void close() {
        if (box != null) {
            box.dispose();
            box = null;
        }
    }
}
