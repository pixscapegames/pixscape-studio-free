package games.pixscape.studio.service.physics;

import com.artemis.World;
import com.badlogic.gdx.utils.Array;
import games.pixscape.runtime.component.DimensionsComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.AddFixtureCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.DeleteFixtureCommand;
import games.pixscape.studio.history.commands.DuplicateFixtureCommand;
import games.pixscape.studio.history.commands.EditFixtureCommand;
import games.pixscape.studio.history.commands.FixtureCommandSupport;
import games.pixscape.studio.service.physics.PhysicsBodyLifecycleService.Source;
import games.pixscape.studio.service.physics.PhysicsShapePropertyService.SpriteSize;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static games.pixscape.studio.service.physics.BodyDependencies.check;

/** Cold, scene-bound preparation. An unpublished ID is only a prediction of the next native allocation. */
public final class PhysicsShapeEditService {
    public enum Action {
        ADD, UPDATE, DUPLICATE, REMOVE, AUTO_SIZE
    }

    public static final class Plan {
        private final PhysicsBodyLifecycleService.Plan owner;
        private final Action action;
        private final int target;
        private final Map<String, ?> patch;
        private final int index;
        private final List<Source> result;
        private final int dirtyMask;
        private final boolean typeChanged;
        private final SpriteSize sprite;

        private Plan(PhysicsBodyLifecycleService.Plan owner, Action action, int target, Map<String, ?> patch,
                     int index, List<Source> result, int dirtyMask, boolean typeChanged, SpriteSize sprite) {
            this.owner = owner;
            this.action = action;
            this.target = target;
            this.patch = Map.copyOf(patch);
            this.index = index;
            this.result = List.copyOf(result);
            this.dirtyMask = dirtyMask;
            this.typeChanged = typeChanged;
            this.sprite = sprite;
        }

        public SpriteSize sprite() {
            return sprite;
        }

        public float ppm() {
            return owner.ppm();
        }

        public int index() {
            return index;
        }

        public PhysicsShapeData before() {
            return action == Action.ADD ? null : owner.sources().get(action == Action.DUPLICATE ? index - 1 : index).copy();
        }

        public PhysicsShapeData after() {
            return action == Action.REMOVE ? null : result.get(index).copy();
        }

        public boolean changed() {
            return action != Action.UPDATE && action != Action.AUTO_SIZE || !before().contentEquals(after());
        }

        public boolean sameRequest(Plan other) {
            return action == other.action && target == other.target && index == other.index
                    && java.util.Objects.equals(sprite, other.sprite)
                    && patch.equals(other.patch) && owner.sameRequest(other.owner)
                    && (action == Action.REMOVE || after().contentEquals(other.after()));
        }
    }

    private final World world;
    private final HistoryManager history;
    private final PhysicsBodyLifecycleService bodies;
    private final PhysicsService physics;
    private final PhysicsSelectionService selection;
    private final PhysicsSelectionReconciler reconciler;

    public PhysicsShapeEditService(World world, HistoryManager history, PhysicsBodyLifecycleService bodies,
                                   PhysicsService physics, PhysicsSelectionService selection,
                                   PhysicsSelectionReconciler reconciler) {
        this.world = world;
        this.history = history;
        this.bodies = bodies;
        this.physics = physics;
        this.selection = selection;
        this.reconciler = reconciler;
    }

    public Plan prepare(int entity, Action action, int target, Map<String, ?> patch) {
        patch = PhysicsShapePropertyService.freeze(patch);
        var owner = bodies.prepareShapeOwner(entity);
        var candidate = new Array<PhysicsShapeData>(true, owner.sources().size() + 1, PhysicsShapeData.class);
        int index = -1;
        int coordinates = 0;
        for (var source : owner.sources()) {
            var data = source.copy();
            if (data.physicsShapeId == target) {
                index = candidate.size;
            }
            candidate.add(data);
            coordinates += data.geometry.polygonVertices.length;
        }
        boolean add = action == Action.ADD;
        boolean duplicate = action == Action.DUPLICATE;
        check(add ? target == 0 : index >= 0, "INVALID_SHAPE");
        check(patch.isEmpty() == (duplicate || action == Action.REMOVE || action == Action.AUTO_SIZE), "INVALID_PATCH");
        if (add || duplicate) {
            check(candidate.size + owner.graph().joints().size() + owner.children().size()
                    < BodyDependencies.MAX_ITEMS, "DATA_LIMIT");
            check(bodies.nextShapeId() < Integer.MAX_VALUE, "SHAPE_ID_EXHAUSTED");
        }
        if (add) {
            PhysicsShapePropertyService.requireDimensions(patch);
            index = candidate.size;
            candidate.add(PhysicsService.createDefaultShape(bodies.nextShapeId()));
        }
        var source = candidate.get(index);
        int dirty = 0;
        boolean typeChanged = false;
        SpriteSize sprite = null;
        if (duplicate || action == Action.REMOVE) {
            check(source.geometry.shapeType == PhysicsGeometryData.SHAPE_BOX
                    || source.geometry.shapeType == PhysicsGeometryData.SHAPE_CIRCLE
                    || source.geometry.shapeType == PhysicsGeometryData.SHAPE_POLYGON,
                    "UNSUPPORTED_SHAPE");
            if (duplicate) {
                var copy = source.copy();
                copy.physicsShapeId = bodies.nextShapeId();
                candidate.insert(++index, copy);
            } else {
                candidate.removeIndex(index);
            }
        } else {
            var changes = patch;
            if (action == Action.AUTO_SIZE) {
                check(source.geometry.shapeType == PhysicsGeometryData.SHAPE_BOX
                        || source.geometry.shapeType == PhysicsGeometryData.SHAPE_CIRCLE, "UNSUPPORTED_SHAPE");
                sprite = SpriteSize.read(world.getMapper(DimensionsComponent.class).getSafe(entity, null),
                        world.getMapper(TransformComponent.class).getSafe(entity, null));
                changes = sprite.patch(source, PhysicsShapePropertyService.Policy.STRICT);
            }
            var projection = PhysicsShapePropertyService.project(source, owner.ppm(), changes,
                    PhysicsShapePropertyService.Policy.STRICT);
            candidate.set(index, projection.data());
            dirty = projection.dirtyMask();
            typeChanged = projection.typeChanged();
        }
        // Bound both authored arrays retained for rollback, including dormant contours after a type change.
        for (var shape : candidate) {
            coordinates += shape.geometry.polygonVertices.length;
        }
        check(coordinates <= 65536 / Float.BYTES, "DATA_LIMIT");
        var prepared = PhysicsService.prepareBodyCandidate(candidate);
        if (!owner.graph().joints().isEmpty()) {
            check(prepared.takeCompiledFixtures().takeFixtures().size > 0, "JOINT_CONFLICT");
        }
        var result = new ArrayList<Source>();
        for (var shape : prepared.takeShapes()) {
            result.add(new Source(shape));
        }
        return new Plan(owner, action, target, patch, index, result, dirty, typeChanged, sprite);
    }

    public boolean apply(Plan plan) {
        int entity = plan.owner.entity();
        var current = prepare(entity, plan.action, plan.target, plan.patch);
        check(current.sameRequest(plan), "STALE_PREVIEW");
        if (!current.changed()) {
            return false;
        }
        var ids = history.historyIds();
        var policy = FixtureCommandSupport.Selection.PRESERVE;
        Command command = switch (current.action) {
            case ADD -> new AddFixtureCommand(world, ids, selection, physics, entity, current.after(), -1, policy);
            case DUPLICATE -> new DuplicateFixtureCommand(world, ids, selection, physics, entity, current.target, policy);
            case REMOVE -> new DeleteFixtureCommand(world, ids, selection, entity, current.target, policy);
            case UPDATE, AUTO_SIZE -> new EditFixtureCommand(world, ids, selection, entity, current.target,
                    EditFixtureCommand.Snapshot.capture(current.before()), EditFixtureCommand.Snapshot.capture(current.after()),
                    current.dirtyMask, current.typeChanged, policy);
        };
        bodies.executeShape(current.owner, command, current.result, reconciler);
        return true;
    }
}
