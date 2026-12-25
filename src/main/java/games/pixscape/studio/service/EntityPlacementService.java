package games.pixscape.studio.service;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.math.Affine2;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntMap;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.history.commands.EditTransformCommand;
import games.pixscape.studio.history.commands.GameObjectHierarchyCommandSupport;
import games.pixscape.runtime.helper.QuadGeometryHelper;
import games.pixscape.runtime.helper.OrientedBoundsHelper;
import games.pixscape.runtime.render.DynamicEntityRenderState;
import games.pixscape.runtime.hierarchy.GameObjectTransformMath;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.system.GameObjectCompositionSystem;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations;
import games.pixscape.studio.history.commands.EditTransformCommand.Snapshot;
import games.pixscape.studio.service.AlignService.Operation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** One read-only placement evaluation. Plans address the input list, never durable ECS slots. */
public final class EntityPlacementService {
    public record Move(int index, float dx, float dy, Snapshot before, Snapshot after) {}
    public record Plan(int referenceIndex, int independentCount, List<Move> moves, Double interval,
                       GroupTransform.Result transformation) {}

    /** A root borrows immutable geometry from its source. Negative creation order denotes a real entity. */
    public record Projected(int source, Snapshot pose, int creationOrder) {}

    public static final class Invalid extends IllegalArgumentException {
        public final Double missingSpace;

        Invalid(String code) {
            this(code, null);
        }

        private Invalid(String code, Double missingSpace) {
            super(code);
            this.missingSpace = missingSpace;
        }
    }

    record Target(int index, int entity, int creationOrder, Snapshot pose, Bounds bounds, Affine2 inverseParent) {}
    record Placement(ArrayList<Target> targets, Target reference, Geometry geometry, boolean projected) {}

    private final World world;
    private final SelectionService selectionService;
    private final Supplier<DynamicEntityRenderState> renderState;
    private final ComponentMapper<TransformComponent> transforms;
    private final ComponentMapper<GameObjectComponent> roots;
    private final ComponentMapper<GameObjectMemberComponent> members;
    private final GameObjectHierarchySystem hierarchy;
    private final GameObjectCompositionSystem composition;

    public EntityPlacementService(World world, SelectionService selection, Supplier<DynamicEntityRenderState> renderState) {
        this.world = world;
        this.selectionService = selection;
        this.renderState = renderState;
        transforms = world.getMapper(TransformComponent.class);
        roots = world.getMapper(GameObjectComponent.class);
        members = world.getMapper(GameObjectMemberComponent.class);
        hierarchy = world.getSystem(GameObjectHierarchySystem.class);
        composition = world.getSystem(GameObjectCompositionSystem.class);
    }

    public boolean isBoundTo(World candidate) {
        return world == candidate;
    }

    private static void checkInputs(int size, int referenceIndex) {
        if (size < 2) {
            throw new Invalid("INSUFFICIENT_TARGETS");
        }
        if (referenceIndex < 0 || referenceIndex >= size) {
            throw new Invalid("INVALID_PLACEMENT_REFERENCE");
        }
    }

    /** Cold command path. Snapshot current membership at most once if a root needs its contents. */
    public Plan current(IntArray entities, int referenceIndex, Operation operation, int limit) {
        return current(entities, referenceIndex, operation, limit, null);
    }

    public Plan current(IntArray entities, int referenceIndex, Operation operation, int limit, Double gap) {
        checkInputs(entities.size, referenceIndex);
        return plan(prepare(entities, entities.get(referenceIndex), false, limit), operation, gap);
    }

    Placement prepare(IntArray selection, int reference, boolean afterEcsStep, int limit) {
        Geometry geometry = new Geometry(afterEcsStep, limit);
        IntSet selected = new IntSet();
        for (int i = 0; i < selection.size; i++) {
            selected.add(selection.get(i));
        }
        Map<Integer, Integer> representatives = new HashMap<>();
        int referenceId = representative(reference, selected, representatives, 0);
        ArrayList<Target> targets = new ArrayList<>();
        Target effective = null;
        IntSet seen = new IntSet();
        for (int i = 0; i < selection.size; i++) {
            int entity = selection.get(i);
            if (representative(entity, selected, representatives, 0) != entity || !seen.add(entity)) {
                continue;
            }
            admit(entity);
            Bounds bounds = geometry.bounds(entity, 0);
            checkBounds(bounds);
            int parent = parent(entity);
            Affine2 inverse = new Affine2();
            if (parent >= 0) {
                inverse.set(geometry.frame(parent, 0).matrix);
                float determinant = inverse.det();
                if (!Float.isFinite(determinant)
                        || Math.abs(determinant) <= GameObjectTransformMath.DECOMPOSITION_EPSILON) {
                    throw new Invalid("INVALID_TRANSFORM");
                }
                inverse.inv();
            }
            Target target = new Target(i, entity, -1, Snapshot.capture(transforms.get(entity)), bounds, inverse);
            targets.add(target);
            if (entity == referenceId) {
                effective = target;
            }
        }
        if (targets.size() < 2) {
            throw new Invalid("INSUFFICIENT_TARGETS");
        }
        if (effective == null) {
            throw new Invalid("INVALID_REFERENCE");
        }
        return new Placement(targets, effective, geometry, false);
    }

    /** Independent projected roots, including copies not yet present in Artemis. */
    public Plan projected(List<Projected> inputs, int referenceIndex, Operation operation, Double gap) {
        return plan(prepareProjected(inputs, referenceIndex), operation, gap);
    }

    public Plan transform(IntArray entities, GroupTransform operation, int limit) {
        checkInputs(entities.size, 0);
        return operation.plan(prepare(entities, entities.first(), false, limit));
    }

    public Plan transformProjected(List<Projected> inputs, GroupTransform operation) {
        return operation.plan(prepareProjected(inputs, 0));
    }

    private Placement prepareProjected(List<Projected> inputs, int referenceIndex) {
        checkInputs(inputs.size(), referenceIndex);
        Geometry geometry = new Geometry(false, inputs.size());
        var targets = new ArrayList<Target>();
        for (int i = 0; i < inputs.size(); i++) {
            Projected input = inputs.get(i);
            int id = input.source;
            requireActive(id, 0);
            // Projected callers check the current logical layer on each use.
            admitKind(id);
            if (roots.has(id) || members.has(id)) {
                throw new Invalid("UNSUPPORTED_TARGET");
            }
            TransformComponent pose = new TransformComponent();
            input.pose.apply(pose);
            if (!finite(pose)) {
                throw new Invalid("INVALID_TRANSFORM");
            }
            Bounds bounds = geometry.leaf(id, pose);
            checkBounds(bounds);
            targets.add(new Target(i, id, input.creationOrder, input.pose, bounds, new Affine2()));
        }
        return new Placement(targets, targets.get(referenceIndex), geometry, true);
    }

    private void admitKind(int entity) {
        if (!roots.has(entity) && !isImageOrAnimation(entity)) {
            throw new Invalid("UNSUPPORTED_TARGET");
        }
    }

    private void admit(int entity) {
        admitKind(entity);
        if (selectionService.isLayerLocked(entity)) {
            throw new Invalid("LAYER_LOCKED");
        }
    }

    private static void checkBounds(Bounds bounds) {
        if (bounds == null || !bounds.valid()) {
            throw new Invalid("NO_PLACEMENT_BOUNDS");
        }
    }

    private static final double EPSILON = 0.0001f;

    private static double anchor(Operation op, Bounds b) {
        return switch (op) {
            case LEFT, PACK_HORIZONTAL, SPACE_HORIZONTAL -> b.left;
            case RIGHT -> b.right;
            case TOP -> b.top;
            case BOTTOM, PACK_VERTICAL, SPACE_VERTICAL -> b.bottom;
            case CENTER_HORIZONTAL, DISTRIBUTE_HORIZONTAL -> ((double) b.left + b.right) / 2;
            case CENTER_VERTICAL, DISTRIBUTE_VERTICAL -> ((double) b.bottom + b.top) / 2;
        };
    }

    /** Sorted once per command. Both packing and explicit zero use the same cursor. */
    private static double interval(List<Target> targets, Operation op, Double gap) {
        if (gap != null) {
            if (!op.spacing() || !Double.isFinite(gap) || gap < 0 || gap > Float.MAX_VALUE) {
                throw new Invalid("INVALID_GAP");
            }
            return gap;
        }
        if (op.packing() || op.usesReference()) {
            return 0;
        }
        int count = targets.size();
        if (count < 3) {
            throw new Invalid("INSUFFICIENT_TARGETS");
        }
        double span = anchor(op, targets.getLast().bounds) - anchor(op, targets.getFirst().bounds);
        if (op.centers()) {
            return span / (count - 1);
        }
        // The last size cancels from last.hi - first.lo - sum(size).
        for (int i = 0; i < count - 1; i++) {
            span -= targets.get(i).bounds.size(op.horizontal());
        }
        return automaticGap(span, count);
    }

    private static double automaticGap(double span, int count) {
        double spacing = span / (count - 1);
        if (spacing < -EPSILON) {
            throw new Invalid("INSUFFICIENT_SPACE", -span);
        }
        return Math.abs(spacing) < EPSILON ? 0 : spacing;
    }

    static Plan plan(Placement placement, Operation op, Double gap) {
        var targets = placement.targets;
        if (!op.usesReference()) {
            targets.sort(Comparator.comparingDouble((Target t) -> anchor(op, t.bounds))
                    .thenComparingInt(Target::creationOrder).thenComparingInt(Target::entity));
        }
        double step = interval(targets, op, gap);
        boolean horizontal = op.horizontal();
        boolean fixedEnds = op.centers() || op.spacing() && gap == null;
        double start = anchor(op, op.usesReference() ? placement.reference.bounds : targets.getFirst().bounds);
        double cursor = start;
        var moves = new ArrayList<Move>();
        var verification = op.usesReference() ? null : placement.geometry.verification();
        double[] residuals = op.spacing() && gap == null ? new double[targets.size()] : null;
        double previousEnd = 0;
        for (int i = 0; i < targets.size(); i++) {
            var target = targets.get(i);
            if (op.usesReference() && target == placement.reference) {
                continue;
            }
            double desired = op.centers() ? start + i * step : cursor;
            double delta = fixedEnds && i == targets.size() - 1 ? 0 : desired - anchor(op, target.bounds);
            if (!Float.isFinite((float) delta)) {
                throw new Invalid("INVALID_COORDINATES");
            }
            Bounds actual = target.bounds;
            if (Math.abs(delta) >= EPSILON) {
                double dx = horizontal ? delta : 0;
                double dy = horizontal ? 0 : delta;
                var inverse = target.inverseParent;
                var before = target.pose;
                float x = (float) (before.x() + inverse.m00 * dx + inverse.m01 * dy);
                float y = (float) (before.y() + inverse.m10 * dx + inverse.m11 * dy);
                if (!Float.isFinite(x) || !Float.isFinite(y)) {
                    throw new Invalid("INVALID_COORDINATES");
                }
                var after = before.withX(x).withY(y);
                if (!before.sameAs(after)) {
                    moves.add(new Move(target.index, (float) dx, (float) dy, before, after));
                    if (verification != null) {
                        actual = verification.movedBounds(target, after, placement.projected);
                    }
                }
            }
            if (verification != null) {
                // Check Studio's rounded poses, including the inverse parent conversion. Reject a
                // collapsed positive gap or a residual that would move again on the next call.
                double measured = anchor(op, actual);
                boolean lastFixed = fixedEnds && i == targets.size() - 1;
                if (!lastFixed && Math.abs(measured - desired) >= EPSILON
                        || Math.abs(actual.low(!horizontal) - target.bounds.low(!horizontal)) >= EPSILON
                        || Math.abs(actual.high(!horizontal) - target.bounds.high(!horizontal)) >= EPSILON
                        || gap != null && gap > 0 && i > 0 && measured <= previousEnd) {
                    throw new Invalid("UNREPRESENTABLE_PLACEMENT");
                }
                if (residuals != null) {
                    residuals[i] = measured - desired;
                }
                previousEnd = actual.high(horizontal);
                if (!op.centers()) {
                    cursor += actual.size(horizontal) + step;
                }
            }
        }
        if (residuals != null && !moves.isEmpty()) {
            // Rounding can change the width of a translated AABB. The fixed last edge measures
            // the total excess, so the next automatic gap differs by that excess per interval.
            int last = residuals.length - 1;
            double corrected = automaticGap(step * last + residuals[last], residuals.length);
            for (int i = 1; i < last; i++) {
                if (Math.abs(residuals[i] - i * (corrected - step)) >= EPSILON) {
                    throw new Invalid("UNREPRESENTABLE_PLACEMENT");
                }
            }
        }
        return new Plan(op.usesReference() ? placement.reference.index : -1, targets.size(), List.copyOf(moves),
                op.centers() || op.spacing() ? step : null, null);
    }

    private int representative(int entity, IntSet selected, Map<Integer, Integer> resolved, int depth) {
        requireActive(entity, depth);
        Integer cached = resolved.get(entity);
        if (cached != null) {
            return cached;
        }
        int parent = parent(entity);
        int ancestor = parent < 0 ? -1 : representative(parent, selected, resolved, depth + 1);
        int result = ancestor >= 0 ? ancestor : selected.contains(entity) ? entity : -1;
        resolved.put(entity, result);
        return result;
    }

    private int parent(int entity) {
        GameObjectMemberComponent member = members.getSafe(entity, null);
        if (member == null) {
            return -1;
        }
        IdentityRegistry identities = IdentityRegistry.boundTo(world);
        int parent = identities != null ? identities.findByStableId(member.parentStableId) : -1;
        requireActive(parent, 0);
        if (!roots.has(parent)) {
            throw new Invalid("INVALID_HIERARCHY");
        }
        return parent;
    }

    private void requireActive(int entity, int depth) {
        if (depth >= 1024 || entity < 0 || !world.getEntityManager().isActive(entity)) {
            throw new Invalid("INVALID_HIERARCHY");
        }
    }

    private boolean isImageOrAnimation(int entity) {
        return !world.getMapper(ParticleEmitterComponent.class).has(entity)
                && !world.getMapper(TiledLayerComponent.class).has(entity)
                && (world.getMapper(TextureRegionComponent.class).has(entity)
                || world.getMapper(AnimationComponent.class).has(entity));
    }

    private TransformComponent requireTransform(int entity) {
        TransformComponent local = transforms.getSafe(entity, null);
        if (local == null || !finite(local)) {
            throw new Invalid("INVALID_TRANSFORM");
        }
        if (roots.has(entity) && !GameObjectTransformMath.isPositiveUniformParentScale(local)) {
            throw new Invalid("INVALID_TRANSFORM");
        }
        return local;
    }

    private DimensionsComponent dimensions(int entity) {
        DimensionsComponent d = world.getMapper(DimensionsComponent.class).getSafe(entity, null);
        if (d != null && (!Float.isFinite(d.width) || !Float.isFinite(d.height) || d.width <= 0 || d.height <= 0)) {
            throw new Invalid("NO_PLACEMENT_BOUNDS");
        }
        return d;
    }

    private void requireParentRestrictions(int entity, int parent, boolean unitScaleAncestry) {
        if (parent < 0) {
            return;
        }
        if (selectionService.isLayerLocked(parent)) {
            throw new Invalid("LAYER_LOCKED");
        }
        if (world.getMapper(PhysicsBodyComponent.class).has(entity) && !unitScaleAncestry) {
            throw new Invalid("PHYSICS_LOCKED");
        }
    }

    /**
     * One evaluation only: memoized authored frames, never a second persistent geometry cache.
     */
    final class Geometry {
        private final Map<Integer, Frame> worldFrames = new HashMap<>();
        private final boolean afterEcsStep;
        private IntMap<IntArray> childrenByParent;
        private final OrientedBoundsComponent scratchBounds = new OrientedBoundsComponent();
        private final float[] corners = new float[8];

        private final int limit;
        private int visited;
        private IntMap<TransformComponent> overrides;

        GroupTransform.Point pivot(int entity, Snapshot pose) {
            // GameObjectTransformMath.toFrame rotates about x + origin. Ordinary drawable
            // origins shift their corners only. Neither pivot is the matrix translation.
            double x = pose.x();
            double y = pose.y();
            if (roots.has(entity)) {
                x += pose.originX();
                y += pose.originY();
            }
            int parent = parent(entity);
            if (parent < 0) {
                return new GroupTransform.Point(x, y);
            }
            Affine2 m = frame(parent, 0).matrix;
            return new GroupTransform.Point(m.m00 * x + m.m01 * y + m.m02, m.m10 * x + m.m11 * y + m.m12);
        }

        boolean disablesRepeat(int entity, Snapshot after) {
            return EditTransformCommand.disablesRepeat(world, entity, after.rotationRad());
        }

        void checkGroupTarget(int entity, GroupTransform.Mode mode, boolean neutral) {
            boolean scaling = mode == GroupTransform.Mode.SCALE && !neutral;
            if (scaling && GameObjectHierarchyCommandSupport.isPhysicsAncestorScaleLocked(world, entity)) {
                throw new Invalid("PHYSICS_LOCKED");
            }
            checkContent(entity, scaling, mode == GroupTransform.Mode.ROTATE && !neutral, 0);
        }

        private void checkContent(int entity, boolean scaling, boolean rotating, int depth) {
            requireActive(entity, depth);
            if (world.getMapper(SpatialRepresentationComponent.class).has(entity)
                    || TiledEntityRole.of(world, entity) != TiledEntityRole.NONE
                    || world.getMapper(TiledLayerComponent.class).has(entity)) {
                throw new Invalid("UNSUPPORTED_TARGET");
            }
            if (world.getMapper(PhysicsBodyComponent.class).has(entity) && (depth == 0 || scaling)) {
                throw new Invalid("PHYSICS_LOCKED");
            }
            if (rotating && world.getMapper(RenderRepeatComponent.class).has(entity)
                    && (depth > 0 || members.has(entity))) {
                throw new Invalid("UNSUPPORTED_REPEAT");
            }
            if (roots.has(entity)) {
                var children = childrenByParent.get(IdentityRegistry.boundTo(world).getStableId(entity));
                if (children != null) {
                    for (int i = 0; i < children.size; i++) {
                        checkContent(children.get(i), scaling, rotating, depth + 1);
                    }
                }
            }
        }

        Geometry verification() {
            Geometry check = new Geometry(false, limit);
            check.childrenByParent = childrenByParent;
            check.overrides = new IntMap<>();
            return check;
        }

        Bounds movedBounds(Target target, Snapshot after, boolean projected) {
            TransformComponent local = new TransformComponent();
            after.apply(local);
            Bounds result;
            if (projected) {
                // Several copies can share a source ID, each with a different pose.
                result = leaf(target.entity, local);
            } else {
                overrides.put(target.entity, local);
                result = bounds(target.entity, 0);
            }
            checkBounds(result);
            return result;
        }

        Geometry(boolean afterEcsStep, int limit) {
            this.limit = limit;
            this.afterEcsStep = afterEcsStep;
        }

        /**
         * One O(scene identities) snapshot at a command boundary, never on the UI frame path.
         */
        private void collectCurrentChildren() {
            IdentityRegistry identities = IdentityRegistry.boundTo(world);
            childrenByParent = CurrentGameObjectRelations.collectCurrentChildrenByParentStableId(world, identities);
            // Preserve placement's validation of every collected relation, even outside the selection.
            for (IntMap.Entry<IntArray> entry : childrenByParent.entries()) {
                int parent = identities.findByStableId(entry.key);
                requireActive(parent, 0);
                if (!roots.has(parent)) {
                    throw new Invalid("INVALID_HIERARCHY");
                }
            }
        }

        Frame frame(int entity, int depth) {
            requireActive(entity, depth);
            Frame cached = worldFrames.get(entity);
            if (cached != null) {
                return cached;
            }
            if (worldFrames.size() >= limit) {
                throw new Invalid("PLACEMENT_LIMIT");
            }
            TransformComponent local = overrides == null ? null : overrides.get(entity);
            if (local == null) {
                local = requireTransform(entity);
            }
            int parent = parent(entity);
            TransformComponent resolved = new TransformComponent();
            Snapshot.capture(local).apply(resolved);
            Affine2 matrix = GameObjectTransformMath.toMemberFrame(local, roots.has(entity), new Affine2());
            boolean unitScaleAncestry = !roots.has(entity) || GameObjectTransformMath.isUnitParentScale(local);
            if (parent >= 0) {
                Frame parentFrame = frame(parent, depth + 1);
                TransformComponent parentWorld = parentFrame.transform;
                requireParentRestrictions(entity, parent, parentFrame.unitScaleAncestry);
                // Compose the actual matrices as Runtime does. Rebuilding a matrix from the
                // summed angle would introduce lookup-table rounding drift in nested parents.
                unitScaleAncestry &= parentFrame.unitScaleAncestry;
                GameObjectTransformMath.multiply(parentFrame.matrix, matrix, matrix);
                resolved.rotationRad += parentWorld.rotationRad;
                resolved.scaleX *= parentWorld.scaleX;
                resolved.scaleY *= parentWorld.scaleY;
            }
            resolved.x = matrix.m02;
            resolved.y = matrix.m12;
            if (roots.has(entity)) {
                resolved.x += -local.originX + matrix.m00 * local.originX + matrix.m01 * local.originY;
                resolved.y += -local.originY + matrix.m10 * local.originX + matrix.m11 * local.originY;
            }
            VisibilityComponent visibility = world.getMapper(VisibilityComponent.class).getSafe(entity, null);
            boolean visible = (visibility == null || visibility.visible)
                    && (parent < 0 || worldFrames.get(parent).visible);
            Frame result = new Frame(resolved, matrix, unitScaleAncestry, visible);
            worldFrames.put(entity, result);
            return result;
        }

        Bounds bounds(int entity, int depth) {
            TransformComponent t = frame(entity, depth).transform;
            if (afterEcsStep) {
                return publishedBounds(entity, depth);
            }
            if (roots.has(entity)) {
                // Commands use current authored membership, never the last published child index.
                if (hierarchy == null || composition == null) {
                    return null;
                }
                if (childrenByParent == null) {
                    collectCurrentChildren();
                }
                Bounds union = null;
                IntArray children = childrenByParent.get(IdentityRegistry.boundTo(world).getStableId(entity));
                if (children == null) {
                    return null;
                }
                for (int i = 0; i < children.size; i++) {
                    if (++visited > limit) {
                        throw new Invalid("PLACEMENT_LIMIT");
                    }
                    int child = children.get(i);
                    if (!world.getEntityManager().isActive(child)) {
                        continue;
                    }
                    // Physics restrictions apply even to hidden/non-drawable bodies.
                    if (world.getMapper(PhysicsBodyComponent.class).has(child)) {
                        frame(child, depth + 1);
                    }
                    if (!roots.has(child) && !drawable(child, depth + 1)) {
                        continue;
                    }
                    Bounds childBounds = bounds(child, depth + 1);
                    if (childBounds == null && !roots.has(child)) {
                        throw new Invalid("NO_PLACEMENT_BOUNDS");
                    }
                    if (childBounds != null) {
                        if (!childBounds.valid()) {
                            throw new Invalid("NO_PLACEMENT_BOUNDS");
                        }
                        union = union == null ? childBounds : union.union(childBounds);
                    }
                }
                return frame(entity, depth).visible ? union : null;
            }
            return leaf(entity, t);
        }

        Bounds leaf(int entity, TransformComponent t) {
            DimensionsComponent d = dimensions(entity);
            if (d == null) {
                return null;
            }
            OrientedBoundsComponent b = scratchBounds;
            OrientedBoundsHelper.setAxesAndExtents(b, d.width, d.height, t.rotationRad, t.scaleX, t.scaleY);
            OrientedBoundsHelper.setCenter(b, d.width, d.height, t.originX, t.originY,
                    t.x, t.y, t.scaleX, t.scaleY);
            QuadGeometryHelper.toWorldCorners(b, t,
                    world.getMapper(QuadDeformComponent.class).getSafe(entity, null), corners);
            float left = Float.POSITIVE_INFINITY, bottom = Float.POSITIVE_INFINITY;
            float right = Float.NEGATIVE_INFINITY, top = Float.NEGATIVE_INFINITY;
            for (int i = 0; i < 8; i += 2) {
                left = Math.min(left, corners[i]);
                right = Math.max(right, corners[i]);
                bottom = Math.min(bottom, corners[i + 1]);
                top = Math.max(top, corners[i + 1]);
            }
            return new Bounds(left, right, bottom, top);
        }

        private Bounds publishedBounds(int entity, int depth) {
            if (!roots.has(entity)) {
                if (dimensions(entity) == null) {
                    return null;
                }
                return EntityPlacementService.publishedBounds(world, entity);
            }
            if (hierarchy == null || composition == null) {
                return null;
            }
            var state = composition.state();
            if (entity >= state.boundsResolved.length) {
                return null;
            }
            int parent = parent(entity);
            validatePublishedContent(entity, depth, parent < 0 || frame(parent, depth + 1).unitScaleAncestry);
            return EntityPlacementService.publishedBounds(world, entity);
        }

        /**
         * O(selected subtrees), without per-descendant allocations or geometry reconstruction.
         */
        private void validatePublishedContent(int entity, int depth, boolean parentUnitScale) {
            requireActive(entity, depth);
            TransformComponent local = requireTransform(entity);
            var topology = hierarchy.topology();
            requireParentRestrictions(entity, topology.parentEntityId[entity], parentUnitScale);
            if (roots.has(entity)) {
                boolean unit = parentUnitScale && GameObjectTransformMath.isUnitParentScale(local);
                for (int child = topology.firstChildEntityId[entity]; child >= 0;
                     child = topology.nextSiblingEntityId[child]) {
                    if (roots.has(child) || world.getMapper(PhysicsBodyComponent.class).has(child)
                            || composition.contributesDrawableBounds(child)) {
                        validatePublishedContent(child, depth + 1, unit);
                    }
                }
            } else if (composition.contributesDrawableBounds(entity)) {
                AABBComponent a = world.getMapper(AABBComponent.class).getSafe(entity, null);
                if (dimensions(entity) == null || a == null || !validBounds(a.minX, a.maxX, a.minY, a.maxY)) {
                    throw new Invalid("NO_PLACEMENT_BOUNDS");
                }
            }
        }

        private boolean drawable(int entity, int depth) {
            // Borrow only resource readiness, independent of hierarchy/pose/visibility publication.
            // Geometry and inherited visibility come from this evaluation's authored snapshot.
            DynamicEntityRenderState render = renderState.get();
            int slot = render != null ? render.renderSlotForEntity(entity) : DynamicEntityRenderState.NO_SLOT;
            return slot != DynamicEntityRenderState.NO_SLOT && render.enabled[slot]
                    && world.getMapper(AABBComponent.class).has(entity) && frame(entity, depth).visible;
        }
    }

    private static boolean finite(TransformComponent t) {
        return Float.isFinite(t.x) && Float.isFinite(t.y) && Float.isFinite(t.originX)
                && Float.isFinite(t.originY) && Float.isFinite(t.rotationRad)
                && Float.isFinite(t.scaleX) && Float.isFinite(t.scaleY);
    }

    private record Frame(TransformComponent transform, Affine2 matrix, boolean unitScaleAncestry, boolean visible) {
    }

    /** O(1) publication only. Callers check freshness and their own visibility or editing rules. */
    public static Bounds publishedBounds(World world, int entity) {
        if (!world.getMapper(GameObjectComponent.class).has(entity)) {
            var a = world.getMapper(AABBComponent.class).getSafe(entity, null);
            return a == null ? null : new Bounds(a.minX, a.maxX, a.minY, a.maxY);
        }
        var composition = world.getSystem(GameObjectCompositionSystem.class);
        if (composition == null) {
            return null;
        }
        var state = composition.state();
        return entity < state.boundsResolved.length && state.hierarchyVisible[entity] && state.boundsResolved[entity]
                ? new Bounds(state.minX[entity], state.maxX[entity], state.minY[entity], state.maxY[entity]) : null;
    }

    public record Bounds(float left, float right, float bottom, float top) {
        double low(boolean horizontal) {
            return horizontal ? left : bottom;
        }

        double high(boolean horizontal) {
            return horizontal ? right : top;
        }

        double size(boolean horizontal) {
            return high(horizontal) - low(horizontal);
        }

        boolean valid() {
            return validBounds(left, right, bottom, top);
        }

        Bounds union(Bounds other) {
            return new Bounds(Math.min(left, other.left), Math.max(right, other.right),
                    Math.min(bottom, other.bottom), Math.max(top, other.top));
        }
    }

    private static boolean validBounds(float left, float right, float bottom, float top) {
        return Float.isFinite(left) && Float.isFinite(right) && Float.isFinite(bottom)
                && Float.isFinite(top) && right > left && top > bottom;
    }
}
