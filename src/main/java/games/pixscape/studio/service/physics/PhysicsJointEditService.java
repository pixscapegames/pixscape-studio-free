package games.pixscape.studio.service.physics;

import com.artemis.World;
import games.pixscape.runtime.component.physics.*;
import games.pixscape.runtime.render.JointDirtyBits;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.CreateJointCommand;
import games.pixscape.studio.history.commands.DeleteJointCommand;
import games.pixscape.studio.service.physics.PhysicsJointPropertyService.Point;
import games.pixscape.studio.service.physics.PhysicsJointPropertyService.State;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static games.pixscape.runtime.component.physics.PhysicsJointComponent.TYPE_DISTANCE;
import static games.pixscape.runtime.component.physics.PhysicsJointComponent.TYPE_REVOLUTE;
import static games.pixscape.studio.service.physics.BodyDependencies.check;

/** Cold admission for one joint. Only confirmed commands can allocate or bind an identity. */
public final class PhysicsJointEditService {
    public enum Action {
        ADD, UPDATE, REMOVE
    }

    public record Plan(Action action, int target, int type, PhysicsBodyLifecycleService.Plan a,
                       PhysicsBodyLifecycleService.Plan b, int generationA, int generationB,
                       Point pivot, Map<String, ?> patch, State before, State after) {
        public boolean changed() {
            return before == null || !before.same(after);
        }

        public boolean sameRequest(Plan other) {
            return action == other.action && target == other.target && type == other.type
                    && a.sameRequest(other.a) && b.sameRequest(other.b)
                    && generationA == other.generationA && generationB == other.generationB
                    && Objects.equals(pivot, other.pivot) && patch.equals(other.patch)
                    && (before == null || before.same(other.before))
                    && (after == null || after.same(other.after));
        }
    }

    private final World world;
    private final HistoryManager history;
    private final PhysicsBodyLifecycleService bodies;
    private final PhysicsService physics;
    private final PhysicsSelectionReconciler selection;

    public PhysicsJointEditService(World world, HistoryManager history, PhysicsBodyLifecycleService bodies,
                                   PhysicsService physics, PhysicsSelectionReconciler selection) {
        this.world = world;
        this.history = history;
        this.bodies = bodies;
        this.physics = physics;
        this.selection = selection;
    }

    public Plan add(int type, int a, int b, Point pivot) {
        return prepare(Action.ADD, -1, type, a, b, pivot, Map.of());
    }

    public Plan edit(Action action, int target, Map<String, ?> patch) {
        var j = target < 0 ? null : world.getMapper(PhysicsJointComponent.class).getSafe(target, null);
        check(j != null && (action == Action.UPDATE || action == Action.REMOVE), "INVALID_REFERENCE");
        check((action == Action.UPDATE) == !patch.isEmpty() && patch.size() <= PhysicsJointPropertyService.MAX_PATCH_FIELDS, "INVALID_PATCH");
        var copy = new LinkedHashMap<String, Object>();
        patch.forEach((key, value) -> {
            if (value instanceof Map<?, ?> pair) {
                Point.read(pair);
                copy.put(key, Map.copyOf(pair));
            } else if (value instanceof Boolean || value instanceof Number) {
                copy.put(key, value);
            } else {
                throw new IllegalArgumentException("Invalid joint value");
            }
        });
        return prepare(action, target, j.type, j.aEid, j.bEid, null, Map.copyOf(copy));
    }

    private Plan prepare(Action action, int target, int type, int a, int b, Point pivot, Map<String, ?> patch) {
        check(type == TYPE_DISTANCE || type == TYPE_REVOLUTE
                || type == PhysicsJointComponent.TYPE_PRISMATIC || type == PhysicsJointComponent.TYPE_WHEEL
                || type == PhysicsJointComponent.TYPE_WELD, "UNSUPPORTED_JOINT");
        check(a != b, "INVALID_ACTOR");
        var left = bodies.prepareShapeOwner(a);
        var right = bodies.prepareShapeOwner(b);
        int genA = generation(a);
        int genB = generation(b);
        if (action == Action.ADD) {
            for (var body : List.of(left, right)) {
                check(body.sources().size() + body.children().size() + body.graph().joints().size()
                        < BodyDependencies.MAX_ITEMS, "DATA_LIMIT");
            }
        } else {
            check(!CreateJointCommand.hasDependents(world, target), "JOINT_CONFLICT");
            check(left.graph().joints().stream().anyMatch(j -> j.entity() == target && j.direct())
                    && right.graph().joints().stream().anyMatch(j -> j.entity() == target && j.direct()),
                    "PHYSICS_NOT_READY");
        }
        var poses = new ResolvedPhysicsPose(world);
        var first = new ResolvedPhysicsPose.Pose();
        var second = new ResolvedPhysicsPose.Pose();
        check(poses.resolve(a, first) && poses.resolve(b, second), "PHYSICS_NOT_READY");
        float ppm = left.ppm();
        State before = target < 0 ? null : PhysicsJointPropertyService.capture(world, target);
        State after = switch (action) {
            case ADD -> PhysicsJointPropertyService.initial(type, pivot, first, second, ppm);
            case UPDATE -> PhysicsJointPropertyService.project(before, patch, first, second, ppm);
            case REMOVE -> null;
        };
        if (before != null) {
            before.values(ppm);
        }
        if (after != null) {
            after.values(ppm);
        }
        return new Plan(action, target, type, left, right, genA, genB, pivot, patch, before, after);
    }

    private int generation(int entity) {
        var rt = world.getMapper(PhysicsRuntimeBodyComponent.class).getSafe(entity, null);
        check(rt != null && rt.body != null && rt.gen > 0 && rt.body.isActive()
                && rt.body.getFixtureList().size == world.getMapper(PhysicsCompiledFixturesComponent.class)
                .get(entity).fixtures.size, "PHYSICS_NOT_READY");
        return rt.gen;
    }

    /** Returns the current joint handle or -1 after removal. */
    public int apply(Plan plan) {
        var current = plan.action == Action.ADD
                ? add(plan.type, plan.a.entity(), plan.b.entity(), plan.pivot)
                : edit(plan.action, plan.target, plan.patch);
        check(current.sameRequest(plan), "STALE_PREVIEW");
        if (!current.changed()) {
            return plan.target;
        }
        var step = new Transition(current);
        var transaction = new AtomicCommand(step.edit.label(), List.of(step), (committed, undo, first) -> {
            if (committed) {
                selection.reconcile();
            }
        });
        int cursor = history.getCursor();
        history.execute(transaction);
        if (transaction.failure() != null) {
            throw transaction.failure();
        }
        check(history.undoHead() == transaction && history.getMutationRevision() == current.a.revision() + 1
                && history.getCursor() == cursor + 1, "OUTCOME_UNKNOWN");
        return step.resolve();
    }

    private final class Transition implements AtomicCommand.Step {
        private final Plan plan;
        private final HistoryIdRegistry ids = history.historyIds();
        private final long a;
        private final long b;
        private final long joint;
        private final Command edit;

        Transition(Plan plan) {
            this.plan = plan;
            a = ids.ensureForEntity(plan.a.entity());
            b = ids.ensureForEntity(plan.b.entity());
            joint = plan.target < 0 ? -1 : ids.ensureForEntity(plan.target);
            edit = switch (plan.action) {
                case ADD -> new CreateJointCommand(world, physics, ids, plan.type, plan.a.entity(), plan.b.entity(),
                        plan.pivot == null ? 0 : plan.pivot.x(), plan.pivot == null ? 0 : plan.pivot.y());
                case REMOVE -> new DeleteJointCommand(world, ids, plan.target);
                case UPDATE -> new Command() {
                    public String label() {
                        return "Edit Physics Joint";
                    }

                    public void redo() {
                        publish(plan.after);
                    }

                    public void undo() {
                        publish(plan.before);
                    }
                };
            };
        }

        @Override
        public int index() {
            return 0;
        }

        @Override
        public Command command() {
            return edit;
        }

        private long key() {
            return edit instanceof CreateJointCommand create ? create.historyId() : joint;
        }

        private int resolve() {
            return ids.entityOfHistoryId(key());
        }

        @Override
        public boolean matches(boolean applied) {
            try {
                int first = ids.entityOfHistoryId(a);
                int second = ids.entityOfHistoryId(b);
                if (!bodies.matchesJointEndpoint(plan.a, first) || !bodies.matchesJointEndpoint(plan.b, second)) {
                    return false;
                }
                int id = resolve();
                State expected = applied ? plan.after : plan.before;
                if (expected == null) {
                    return id < 0;
                }
                var base = id < 0 ? null : world.getMapper(PhysicsJointComponent.class).getSafe(id, null);
                return base != null && ids.historyIdOfEntity(id) == key() && base.type == plan.type
                        && base.aEid == first && base.bEid == second && !CreateJointCommand.hasDependents(world, id)
                        && expected.same(PhysicsJointPropertyService.capture(world, id));
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        private void publish(State state) {
            int id = resolve();
            state.base().apply(world.getMapper(PhysicsJointComponent.class).get(id));
            if (state.distance() != null) {
                state.distance().apply(world.getMapper(PhysicsDistanceJointComponent.class).get(id));
            } else if (state.revolute() != null) {
                state.revolute().apply(world.getMapper(PhysicsRevoluteJointComponent.class).get(id));
            } else if (state.prismatic() != null) {
                state.prismatic().apply(world.getMapper(PhysicsPrismaticJointComponent.class).get(id));
            } else if (state.wheel() != null) {
                state.wheel().apply(world.getMapper(PhysicsWheelJointComponent.class).get(id));
            } else {
                state.weld().apply(world.getMapper(PhysicsWeldJointComponent.class).get(id));
            }
            world.getSystem(DirtyTrackerSystem.class).joint(id, JointDirtyBits.ALL);
            EventFlow.i().publish(new EventFlow.JointParametersChanged(id, EventFlow.tag(this)));
        }
    }
}
