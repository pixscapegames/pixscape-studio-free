package games.pixscape.studio.service.physics;

import com.artemis.Aspect;
import com.artemis.EntitySubscription;
import com.artemis.World;
import com.artemis.utils.IntBag;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.render.JointDirtyBits;
import games.pixscape.runtime.system.Box2dSyncSystem;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.physics.*;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.AddPhysicsBodyCommand;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.EditPhysicsBodyCommand.Snapshot;
import games.pixscape.studio.history.commands.RemovePhysicsBodyCommand;
import games.pixscape.studio.service.LayerService;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static games.pixscape.studio.service.physics.BodyDependencies.*;

/** Scene-bound, cold body edits. Only final execution can bind history identities. */
public final class PhysicsBodyLifecycleService {
    public record Pose(float x, float y, float originX, float originY, float rotation, float scaleX, float scaleY) {
        static Pose read(TransformComponent t) {
            return t == null ? null : new Pose(t.x, t.y, t.originX, t.originY, t.rotationRad, t.scaleX, t.scaleY);
        }
    }

    public record Actor(int stable, int layer, Pose pose, boolean composition, boolean animated,
                        boolean drawable, boolean footprint) {
        Actor withoutPose() {
            return new Actor(stable, layer, null, composition, animated, drawable, footprint);
        }
    }

    public record Body(Snapshot properties, boolean awake) {
        static Body read(PhysicsBodyComponent component) {
            return component == null ? null : new Body(Snapshot.capture(component), component.awake);
        }
    }

    public static final class Source {
        private final WeakReference<PhysicsShapeData> original;
        private final PhysicsShapeData data;

        Source(PhysicsShapeData source) {
            original = new WeakReference<>(source);
            data = source.copy();
        }

        public PhysicsShapeData copy() {
            return data.copy();
        }

        boolean matches(Source other, boolean exact) {
            return (!exact || original.get() != null && original.get() == other.original.get())
                    && data.contentEquals(other.data);
        }
    }

    public record Plan(int entity, long revision, Object nativeWorld, float ppm, List<Actor> ancestry,
                       List<Integer> children, Body before, Body after, List<Source> sources,
                       BodyDependencies graph) {
        public boolean createsTransform() {
            return ancestry.getFirst().pose == null;
        }

        public boolean sameRequest(Plan other) {
            return nativeWorld == other.nativeWorld && revision == other.revision && entity == other.entity
                    && ppm == other.ppm && ancestry.equals(other.ancestry) && children.equals(other.children)
                    && java.util.Objects.equals(before, other.before) && java.util.Objects.equals(after, other.after)
                    && graph.equals(other.graph) && sameShapes(sources, other.sources, before != null);
        }
    }

    private final World world;
    private final HistoryManager history;
    private final ScenePhysicsSettingsService scene;
    private final PhysicsService physics;
    private final LayerService layers;

    public PhysicsBodyLifecycleService(World world, HistoryManager history, ScenePhysicsSettingsService scene,
                                       PhysicsService physics, LayerService layers) {
        this.world = world;
        this.history = history;
        this.scene = scene;
        this.physics = physics;
        this.layers = layers;
        world.getAspectSubscriptionManager().get(Aspect.all(PhysicsRuntimeJointComponent.class))
                .addSubscriptionListener(new EntitySubscription.SubscriptionListener() {
                    @Override
                    public void inserted(IntBag entities) {
                        published.addAll(entities);
                    }

                    @Override
                    public void removed(IntBag entities) {
                        // Only the current published relations are consulted after the frame.
                    }
                });
    }

    private final IntBag published = new IntBag();

    /** A Gear consumed before its sources can miss their dirty notification in the same drain.
     * Only visit newly published sources and their indexed dependents, never the scene. */
    public void afterFrame() {
        if (published.isEmpty()) {
            return;
        }
        var sync = world.getSystem(Box2dSyncSystem.class);
        var dirty = world.getSystem(DirtyTrackerSystem.class);
        var runtime = world.getMapper(PhysicsRuntimeJointComponent.class);
        if (sync != null && dirty != null) {
            for (int i = 0; i < published.size(); i++) {
                var gears = sync.jointDependencies().gearsForSource(published.get(i));
                for (int k = 0; gears != null && k < gears.size; k++) {
                    int id = gears.get(k);
                    var current = runtime.getSafe(id, null);
                    if (current == null || current.joint == null) {
                        dirty.joint(id, JointDirtyBits.ALL);
                    }
                }
            }
        }
        published.clear();
    }

    public Plan prepareAdd(int entity, int type) {
        PhysicsBodyPropertyService.typeName(type);
        var body = new PhysicsBodyComponent();
        PhysicsService.initDefaultBody(body);
        body.type = type;
        return prepare(entity, true, Body.read(body));
    }

    int nextShapeId() {
        return scene.nextShapeId();
    }

    // During a joint transition only the authored endpoints can be checked. The joint index
    // and native cache may still reflect the previous publication until the next ECS step.
    boolean matchesJointEndpoint(Plan plan, int entity) {
        // Redo of scene activation replaces the native world. Only a pending preview
        // requires the original instance, as checked by Plan.sameRequest.
        scene.requireBodyWorld();
        return entity >= 0 && plan.ppm == scene.current().ppm()
                && plan.ancestry.equals(ancestry(entity))
                && plan.before.equals(Body.read(world.getMapper(PhysicsBodyComponent.class).getSafe(entity, null)))
                && sameShapes(plan.sources, sources(entity), false);
    }

    Plan prepareShapeOwner(int entity) {
        var plan = prepare(entity, false, null);
        return new Plan(entity, plan.revision, plan.nativeWorld, plan.ppm, plan.ancestry, plan.children,
                plan.before, plan.before, plan.sources, plan.graph);
    }

    public Plan prepareRemove(int entity) {
        return prepare(entity, false, null);
    }

    public Plan prepareUpdate(int entity, Map<String, ?> patch) {
        var plan = prepare(entity, false, null);
        var state = PhysicsBodyPropertyService.inspect(world, entity);
        var values = PhysicsBodyPropertyService.project(state, patch, PhysicsBodyPropertyService.Policy.STRICT);
        if (values.type() != state.values().type()) {
            for (var joint : plan.graph.joints()) {
                if ("GEAR".equals(joint.values().get("type"))) {
                    throw new IllegalStateException("JOINT_CONFLICT");
                }
            }
        }
        return new Plan(entity, plan.revision, plan.nativeWorld, plan.ppm, plan.ancestry, plan.children,
                plan.before, new Body(values, plan.before.awake), plan.sources, plan.graph);
    }

    public boolean applyUpdate(Plan plan, Map<String, ?> patch) {
        var current = prepareUpdate(plan.entity, patch);
        check(current.sameRequest(plan), "STALE_PREVIEW");
        int cursor = history.getCursor();
        boolean changed = PhysicsBodyPropertyService.apply(world, history, plan.entity, patch,
                PhysicsBodyPropertyService.Policy.STRICT, command -> guarded(current, command));
        check(!changed || history.getCursor() == cursor + 1, "OUTCOME_UNKNOWN");
        return changed;
    }

    private Plan prepare(int entity, boolean add, Body after) {
        check(history.isIdle(), "BUSY");
        var nativeWorld = scene.requireBodyWorld();
        check(physics.isAvailable(), "PHYSICS_NOT_READY");
        var ancestry = ancestry(entity);
        var body = Body.read(world.getMapper(PhysicsBodyComponent.class).getSafe(entity, null));
        check(add == (body == null), add ? "BODY_EXISTS" : "BODY_REQUIRED");
        var children = children(ancestry.getFirst().stable);
        var graph = dependencies(entity);
        List<Source> shapes;
        if (add) {
            check(AddPhysicsBodyCommand.actorRejection(world, entity) == null, "INVALID_ACTOR");
            requireAbsent(entity);
            check(graph.joints().isEmpty(), "PHYSICS_NOT_READY");
            int next = scene.nextShapeId();
            check(next < Integer.MAX_VALUE, "SHAPE_ID_EXHAUSTED");
            shapes = List.of(new Source(PhysicsService.createDefaultShape(next)));
        } else {
            shapes = sources(entity);
            if (world.getSystem(Box2dSyncSystem.class) != null) {
                // A valid but empty compiled cache deliberately has no Box2D body.
                var compiled = world.getMapper(PhysicsCompiledFixturesComponent.class).get(entity);
                var runtime = world.getMapper(PhysicsRuntimeBodyComponent.class).getSafe(entity, null);
                boolean materialized = runtime != null && runtime.body != null;
                check(compiled.fixtures != null && materialized == (compiled.fixtures.size > 0)
                        && (!materialized || runtime.body.getType().getValue() == body.properties.type()),
                        "PHYSICS_NOT_READY");
            }
        }
        check(shapes.size() + graph.joints().size() + children.size() <= MAX_ITEMS, "DATA_LIMIT");
        return new Plan(entity, history.getMutationRevision(), nativeWorld, scene.current().ppm(),
                ancestry, children, body, after, shapes, graph);
    }

    private void requireAbsent(int entity) {
        check(!world.getMapper(PhysicsShapesComponent.class).has(entity)
                && !world.getMapper(PhysicsCompiledFixturesComponent.class).has(entity)
                && !world.getMapper(PhysicsRuntimeBodyComponent.class).has(entity), "ORPHAN_SHAPES");
    }

    private List<Source> sources(int entity) {
        var shapes = world.getMapper(PhysicsShapesComponent.class).getSafe(entity, null);
        var compiled = world.getMapper(PhysicsCompiledFixturesComponent.class).getSafe(entity, null);
        check(shapes != null && shapes.shapes != null && compiled != null && compiled.valid, "PHYSICS_NOT_READY");
        check(shapes.shapes.size <= MAX_ITEMS, "DATA_LIMIT");
        var result = new ArrayList<Source>();
        var ids = new HashSet<Integer>();
        for (var shape : shapes.shapes) {
            check(shape != null && shape.spatialBlockId <= 0, "LINKED_SHAPE");
            check(shape.geometry != null && shape.geometry.polygonVertexCount <= MAX_ITEMS
                    && shape.geometry.polygonVertices != null
                    && shape.geometry.polygonVertices.length <= 2 * MAX_ITEMS, "DATA_LIMIT");
            check(ids.add(shape.physicsShapeId) && shape.physicsShapeId < scene.nextShapeId(), "INVALID_SHAPE");
            shape.validateStructure();
            result.add(new Source(shape));
        }
        return List.copyOf(result);
    }

    private static boolean sameShapes(List<Source> expected, List<Source> actual, boolean exact) {
        if (expected.size() != actual.size()) {
            return false;
        }
        for (int i = 0; i < expected.size(); i++) {
            if (!expected.get(i).matches(actual.get(i), exact)) {
                return false;
            }
        }
        return true;
    }

    private List<Actor> ancestry(int entity) {
        check(entity >= 0 && world.getEntityManager().isActive(entity), "INVALID_ACTOR");
        var meta = world.getMapper(EntityMetaComponent.class).getSafe(entity, null);
        check(meta != null && switch (meta.kind) {
            case SPRITE, ANIMATION, GAME_OBJECT, PARTICLE -> true;
            default -> false;
        } && !world.getMapper(LayerComponent.class).has(entity)
                && !world.getMapper(PhysicsJointComponent.class).has(entity)
                && world.getMapper(EntityIndexComponent.class).has(entity), "INVALID_ACTOR");
        String refusal = AddPhysicsBodyCommand.hierarchyRejection(world, entity);
        check(refusal == null, refusal);
        var ids = IdentityRegistry.boundTo(world);
        var actors = new ArrayList<Actor>();
        int layer = unlockedLayer(entity);
        for (int id = entity; ; ) {
            int stable = ids.getStableId(id);
            check(stable > 0 && ids.findByStableId(stable) == id, "INVALID_ACTOR");
            actors.add(new Actor(stable, layer, Pose.read(world.getMapper(TransformComponent.class).getSafe(id, null)),
                    world.getMapper(GameObjectComponent.class).has(id), world.getMapper(AnimationComponent.class).has(id),
                    world.getMapper(TextureRegionComponent.class).has(id), world.getMapper(SpatialFootprintComponent.class).has(id)));
            var member = world.getMapper(GameObjectMemberComponent.class).getSafe(id, null);
            if (member == null) {
                return List.copyOf(actors);
            }
            id = ids.findByStableId(member.parentStableId);
        }
    }

    private int unlockedLayer(int entity) {
        int layer = layers.getEffectiveLayerEntity(entity);
        check(layer >= 0, "INVALID_LAYER");
        var meta = world.getMapper(LayerMetaComponent.class).getSafe(layer, null);
        check(meta == null || !meta.locked, "LAYER_LOCKED");
        return layer;
    }

    private List<Integer> children(int stable) {
        check(scene.slotCount() <= MAX_SLOTS, "DATA_LIMIT");
        var result = new ArrayList<Integer>();
        var members = world.getMapper(GameObjectMemberComponent.class);
        var ids = IdentityRegistry.boundTo(world);
        for (int i = 0; i < scene.slotCount(); i++) {
            var member = members.getSafe(i, null);
            if (member != null && member.parentStableId == stable) {
                check(result.size() < MAX_ITEMS, "DATA_LIMIT");
                int child = ids.getStableId(i);
                check(child > 0 && ids.findByStableId(child) == i, "INVALID_ACTOR");
                result.add(child);
            }
        }
        return List.copyOf(result);
    }

    private BodyDependencies dependencies(int entity) {
        return BodyDependencies.capture(world, physics, entity, scene.slotCount(), this::unlockedLayer);
    }

    public boolean apply(Plan plan) {
        boolean add = plan.before == null;
        var current = add ? prepareAdd(plan.entity, plan.after.properties.type()) : prepareRemove(plan.entity);
        check(current.sameRequest(plan), "STALE_PREVIEW");
        Command nativeEdit = add
                ? new AddPhysicsBodyCommand(world, history.historyIds(), physics, plan.entity,
                        plan.after.properties.type(), true)
                : new RemovePhysicsBodyCommand(world, history.historyIds(), physics, plan.entity);
        execute(current, guarded(current, nativeEdit));
        return true;
    }

    void executeShape(Plan current, Command nativeEdit, List<Source> result, PhysicsSelectionReconciler selection) {
        var step = new Transition(current, nativeEdit);
        step.result = result;
        step.published = current.sources;
        step.publicationRevision = current.revision;
        execute(current, new AtomicCommand(nativeEdit.label(), List.of(step), (committed, undo, first) -> {
            if (step.started) {
                int entity = history.historyIds().entityOfHistoryId(step.owner);
                step.published = sources(entity);
                step.publicationRevision = history.getMutationRevision() + (committed ? 1 : 0);
                step.started = false;
                if (committed) {
                    selection.reconcile();
                }
            }
        }));
    }

    private void execute(Plan current, AtomicCommand command) {
        int cursor = history.getCursor();
        history.execute(command);
        if (command.failure() != null) {
            throw command.failure();
        }
        check(history.undoHead() == command && history.getMutationRevision() == current.revision + 1
                && history.getCursor() == cursor + 1, "OUTCOME_UNKNOWN");
    }

    private AtomicCommand guarded(Plan current, Command nativeEdit) {
        var step = new Transition(current, nativeEdit);
        return new AtomicCommand(nativeEdit.label(), List.of(step), (committed, undo, first) -> step.started = false);
    }

    /** During the step the native caches are intentionally one publication behind. */
    private final class Transition implements AtomicCommand.Step {
        private final Plan plan;
        private final Command edit;
        private final long owner;
        private final Map<Integer, Long> links = new HashMap<>();
        private boolean started;
        private List<Source> result;
        private List<Source> published;
        private long publicationRevision;

        Transition(Plan plan, Command edit) {
            this.plan = plan;
            this.edit = edit;
            var ids = history.historyIds();
            owner = ids.historyIdOfEntity(plan.entity);
            for (var joint : plan.graph.joints()) {
                links.put(joint.entity(), ids.ensureForEntity(joint.entity()));
            }
        }

        @Override
        public int index() {
            return 0;
        }

        @Override
        public Command command() {
            started = true;
            return edit;
        }

        @Override
        public boolean matches(boolean applied) {
            try {
                int id = history.historyIds().entityOfHistoryId(owner);
                scene.requireBodyWorld();
                if (id < 0 || scene.current().ppm() != plan.ppm) {
                    return false;
                }
                var actors = ancestry(id);
                var expected = applied ? plan.after : plan.before;
                if (applied && plan.createsTransform()) {
                    var first = actors.getFirst();
                    if (!new Pose(0, 0, 0, 0, 0, 1, 1).equals(first.pose)) {
                        return false;
                    }
                    actors = new ArrayList<>(actors);
                    actors.set(0, first.withoutPose());
                }
                if (!plan.ancestry.equals(actors) || !plan.children.equals(children(actors.getFirst().stable))
                        || !java.util.Objects.equals(expected, Body.read(
                                world.getMapper(PhysicsBodyComponent.class).getSafe(id, null)))) {
                    return false;
                }
                if (expected == null) {
                    requireAbsent(id);
                } else {
                    var actual = sources(id);
                    var required = applied && result != null ? result : plan.sources;
                    // Undo of an intervening command can legitimately republish deep copies.
                    if (!sameShapes(required, actual, false) || !started && published != null
                            && publicationRevision == history.getMutationRevision()
                            && !sameShapes(published, actual, true)) {
                        return false;
                    }
                }
                return matchesJoints(id, expected != null);
            } catch (RuntimeException invalid) {
                return false;
            }
        }

        private boolean matchesJoints(int id, boolean present) {
            var original = new HashMap<Integer, Integer>();
            for (var joint : plan.graph.joints()) {
                int resolved = history.historyIds().entityOfHistoryId(links.get(joint.entity()));
                if (joint.affected() && !present) {
                    if (resolved >= 0) {
                        return false;
                    }
                } else if (resolved < 0 || original.put(resolved, joint.entity()) != null) {
                    return false;
                }
            }
            if (!started && dependencies(id).affected() != (present ? plan.graph.affected() : 0)) {
                return false;
            }
            for (var entry : plan.graph.endpoints().entrySet()) {
                int endpoint = entry.getKey();
                if (endpoint != plan.entity) {
                    var body = world.getMapper(PhysicsBodyComponent.class).getSafe(endpoint, null);
                    if (body == null || body.type != entry.getValue().type()
                            || unlockedLayer(endpoint) != entry.getValue().layer()) {
                        return false;
                    }
                }
            }
            for (var joint : plan.graph.joints()) {
                if (present || !joint.affected()) {
                    int resolved = history.historyIds().entityOfHistoryId(links.get(joint.entity()));
                    var values = PhysicsJointState.joint(world, resolved, Integer.toString(joint.entity()),
                            1f, Integer::toString, key -> original.get(key).toString());
                    if (!values.equals(joint.values())) {
                        return false;
                    }
                }
            }
            return true;
        }

        @Override
        public boolean repair(boolean applied) {
            int id = history.historyIds().entityOfHistoryId(owner);
            if (!applied && plan.before == null && plan.createsTransform()
                    && !world.getMapper(PhysicsBodyComponent.class).has(id)) {
                world.getMapper(TransformComponent.class).remove(id);
                return true;
            }
            return false;
        }
    }
}
