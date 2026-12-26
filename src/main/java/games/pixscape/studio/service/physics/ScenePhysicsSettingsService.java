package games.pixscape.studio.service.physics;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.artemis.utils.BitVector;
import games.pixscape.runtime.component.physics.*;
import games.pixscape.runtime.loading.SceneMetaRuntime;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.Command;

import java.util.List;

/** One scene document. Only the canvas adapter owns native resources. */
public final class ScenePhysicsSettingsService {
    public record Settings(boolean enabled, float x, float y, float ppm, boolean sleep) {
        public Settings {
            if (!Float.isFinite(x) || !Float.isFinite(y)) {
                throw new IllegalArgumentException("INVALID_GRAVITY");
            }
            if (!Float.isFinite(ppm) || ppm <= 0 || !Float.isFinite(1f / ppm)) {
                throw new IllegalArgumentException("INVALID_PPM");
            }
        }

        private void write(SceneMetaRuntime meta) {
            meta.physicsEnabled = enabled;
            meta.gravityX = x;
            meta.gravityY = y;
            meta.pixelsPerMeter = ppm;
        }
    }

    public record Request(boolean enable, Float x, Float y, Float ppm) {
        public Request {
            if ((x == null) != (y == null) || !enable && x == null && ppm == null) {
                throw new IllegalArgumentException("INVALID_SETTINGS");
            }
        }
    }

    public interface Binding {
        boolean ready();
        boolean matches(Settings settings);
        boolean representable(float ppm);
        Object nativeWorld();
        boolean empty();
        void synchronize();
        void changed(Settings before, Settings after);
    }

    public record Plan(Request request, Settings before, Settings after, long revision, Object nativeWorld,
                       boolean empty) {
        public boolean changed() {
            return !before.equals(after);
        }
    }

    // Artemis subscriptions omit new entities until the next process. Observe the mapper capacity
    // at allocation time so a cold emptiness check also catches unflushed additions.
    private static final class Slots extends BitVector {
        int capacity;

        @Override
        public void ensureCapacity(int size) {
            super.ensureCapacity(size);
            capacity = size;
        }
    }

    private final Slots slots = new Slots();
    private final List<ComponentMapper<?>> physical;
    private final SceneMetaRuntime meta;
    private final HistoryManager history;
    private final Binding binding;
    private boolean purging;

    public ScenePhysicsSettingsService(World world, SceneMetaRuntime meta, HistoryManager history, Binding binding) {
        this.meta = meta;
        this.history = history;
        this.binding = binding;
        world.getEntityManager().registerEntityStore(slots);
        physical = List.of(world.getMapper(PhysicsBodyComponent.class), world.getMapper(PhysicsShapesComponent.class),
                world.getMapper(PhysicsCompiledFixturesComponent.class), world.getMapper(PhysicsJointComponent.class),
                world.getMapper(PhysicsRuntimeBodyComponent.class), world.getMapper(PhysicsRuntimeJointComponent.class),
                world.getMapper(PhysicsDistanceJointComponent.class), world.getMapper(PhysicsRevoluteJointComponent.class),
                world.getMapper(PhysicsPrismaticJointComponent.class), world.getMapper(PhysicsWheelJointComponent.class),
                world.getMapper(PhysicsWeldJointComponent.class), world.getMapper(PhysicsFrictionJointComponent.class),
                world.getMapper(PhysicsMotorJointComponent.class), world.getMapper(PhysicsPulleyJointComponent.class),
                world.getMapper(PhysicsGearJointComponent.class), world.getMapper(PhysicsMouseJointComponent.class));
    }

    int slotCount() {
        return slots.capacity;
    }

    int nextShapeId() {
        return meta.getNextPhysicsShapeId();
    }

    Object requireBodyWorld() {
        if (purging || !binding.ready()) {
            throw new IllegalStateException("BUSY");
        }
        var state = current();
        if (!state.enabled()) {
            throw new IllegalStateException("PHYSICS_DISABLED");
        }
        if (!binding.matches(state) || binding.nativeWorld() == null) {
            throw new IllegalStateException("PHYSICS_NOT_READY");
        }
        return binding.nativeWorld();
    }

    public void setPurgePending(boolean pending) {
        purging = pending;
    }

    private boolean empty() {
        if (!binding.empty()) {
            return false;
        }
        for (var mapper : physical) {
            for (int id = 0; id < slots.capacity; id++) {
                if (mapper.getSafe(id, null) != null) {
                    return false;
                }
            }
        }
        return true;
    }

    public Settings current() {
        return new Settings(meta.physicsEnabled, meta.gravityX, meta.gravityY, meta.pixelsPerMeter, meta.doSleep);
    }

    public Plan prepare(Request request) {
        return prepare(request, false);
    }

    private Plan prepare(Request request, boolean manualScale) {
        if (!history.isIdle() || purging || !binding.ready()) {
            throw new IllegalStateException("BUSY");
        }
        var before = current();
        if (!binding.matches(before)) {
            throw new IllegalStateException("PHYSICS_NOT_READY");
        }
        if (request.enable && before.enabled && (request.x != null || request.ppm != null)) {
            throw new IllegalArgumentException("USE_UPDATE");
        }
        if (!request.enable && !before.enabled) {
            throw new IllegalArgumentException("PHYSICS_DISABLED");
        }
        var after = new Settings(true, request.x == null ? before.x : request.x,
                request.y == null ? before.y : request.y, request.ppm == null ? before.ppm : request.ppm, before.sleep);
        if (!binding.representable(after.ppm)) {
            throw new IllegalArgumentException("INVALID_PPM");
        }
        boolean empty = empty();
        if (!empty && (!before.enabled || !manualScale && before.ppm != after.ppm)) {
            throw new IllegalStateException("PHYSICS_DATA_PRESENT");
        }
        return new Plan(request, before, after, history.getMutationRevision(), binding.nativeWorld(), empty);
    }

    public boolean apply(Plan plan) {
        return execute(plan, false);
    }

    /** Only the Inspector may recompile an already populated scene on an explicit scale edit. */
    public boolean editInspector(Request request) {
        boolean manualScale = !request.enable && request.ppm != null && request.x == null;
        return execute(prepare(request, manualScale), manualScale);
    }

    private boolean execute(Plan plan, boolean manualScale) {
        if (!prepare(plan.request, manualScale).equals(plan)) {
            throw new IllegalStateException("STALE_SETTINGS");
        }
        if (!plan.changed()) {
            return false;
        }
        int cursor = history.getCursor();
        var edit = new Edit(plan, manualScale);
        var command = new AtomicCommand(edit.label(), List.of(edit), (committed, undo, first) -> {
            if (committed) {
                binding.changed(undo ? plan.after : plan.before, undo ? plan.before : plan.after);
            }
        });
        history.execute(command);
        if (command.failure() != null) {
            throw command.failure();
        }
        if (history.undoHead() != command || history.getCursor() != cursor + 1
                || history.getMutationRevision() != plan.revision + 1 || !edit.matches(true)) {
            throw new IllegalStateException("OUTCOME_UNKNOWN");
        }
        return true;
    }

    private final class Edit implements AtomicCommand.Step, Command {
        private final Settings before;
        private final Settings after;
        private final boolean needsEmpty;
        private Object activation;

        Edit(Plan plan, boolean manualScale) {
            before = plan.before;
            after = plan.after;
            needsEmpty = !before.enabled || !manualScale && before.ppm != after.ppm;
        }

        @Override
        public int index() {
            return 0;
        }

        @Override
        public String label() {
            return before.enabled ? "Configure scene physics" : "Enable scene physics";
        }

        @Override
        public Command command() {
            return this;
        }

        @Override
        public boolean matches(boolean applied) {
            var expected = applied ? after : before;
            return !purging && binding.ready() && current().equals(expected) && binding.matches(expected)
                    && (before.enabled || !applied || binding.nativeWorld() == activation)
                    && (!needsEmpty || empty());
        }

        @Override
        public void redo() {
            after.write(meta);
            binding.synchronize();
            if (!before.enabled) {
                activation = binding.nativeWorld();
            }
        }

        @Override
        public void undo() {
            before.write(meta);
            binding.synchronize();
            activation = null;
        }
    }
}
