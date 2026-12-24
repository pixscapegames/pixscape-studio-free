package games.pixscape.studio.service;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.math.Affine2;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntMap;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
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
    public record Plan(int referenceIndex, int independentCount, List<Move> moves) {}

    /** A root borrows immutable geometry from its source. Negative creation order denotes a real entity. */
    public record Projected(int source, Snapshot pose, int creationOrder) {}

    public static final class Invalid extends IllegalArgumentException {
        private Invalid(String code) {
            super(code);
        }
    }

    private record Target(int index, int entity, int creationOrder, Snapshot pose, Bounds bounds, Affine2 inverseParent) {}
    record Placement(ArrayList<Target> targets, Target reference) {}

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
        checkInputs(entities.size, referenceIndex);
        return plan(prepare(entities, entities.get(referenceIndex), false, limit), operation);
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
        return new Placement(targets, effective);
    }

    /** Independent projected roots, including copies not yet present in Artemis. */
    public Plan projected(List<Projected> inputs, int referenceIndex, Operation operation) {
        checkInputs(inputs.size(), referenceIndex);
        Geometry geometry = new Geometry(false, inputs.size());
        var targets = new ArrayList<Target>();
        for (int i = 0; i < inputs.size(); i++) {
            Projected input = inputs.get(i);
            int id = input.source;
            requireActive(id, 0);
            admit(id);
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
        return plan(new Placement(targets, targets.get(referenceIndex)), operation);
    }

    private void admit(int entity) {
        if (!roots.has(entity) && !isImageOrAnimation(entity)) {
            throw new Invalid("UNSUPPORTED_TARGET");
        }
        if (selectionService.isLayerLocked(entity)) {
            throw new Invalid("LAYER_LOCKED");
        }
    }

    private static void checkBounds(Bounds bounds) {
        if (bounds == null || !bounds.valid()) {
            throw new Invalid("NO_PLACEMENT_BOUNDS");
        }
    }

    private static float anchor(Operation operation, Bounds b) {
        return switch (operation) {
            case LEFT, PACK_HORIZONTAL -> b.left;
            case RIGHT -> b.right;
            case TOP -> b.top;
            case BOTTOM, PACK_VERTICAL -> b.bottom;
            case CENTER_HORIZONTAL -> (b.left + b.right) * 0.5f;
            case CENTER_VERTICAL -> (b.bottom + b.top) * 0.5f;
        };
    }

    static Plan plan(Placement placement, Operation operation) {
        var targets = placement.targets;
        if (operation.packing()) {
            // Real entities first by native entity id, then copies by the producing operation.
            targets.sort(Comparator.comparingDouble((Target t) -> anchor(operation, t.bounds))
                    .thenComparingInt(Target::creationOrder).thenComparingInt(Target::entity));
        }
        float cursor = anchor(operation, operation.packing() ? targets.getFirst().bounds : placement.reference.bounds);
        var moves = new ArrayList<Move>();
        for (var target : targets) {
            float delta = cursor - anchor(operation, target.bounds);
            if (!Float.isFinite(delta)) {
                throw new Invalid("INVALID_COORDINATES");
            }
            if (!operation.packing() && target == placement.reference) {
                continue;
            }
            if (Math.abs(delta) >= 0.0001f) {
                float dx = operation.horizontal() ? delta : 0f;
                float dy = operation.horizontal() ? 0f : delta;
                var inverse = target.inverseParent;
                var before = target.pose;
                float x = before.x() + inverse.m00 * dx + inverse.m01 * dy;
                float y = before.y() + inverse.m10 * dx + inverse.m11 * dy;
                if (!Float.isFinite(x) || !Float.isFinite(y)) {
                    throw new Invalid("INVALID_COORDINATES");
                }
                var after = before.withX(x).withY(y);
                if (!before.sameAs(after)) {
                    moves.add(new Move(target.index, dx, dy, before, after));
                }
            }
            if (operation.packing()) {
                cursor += operation.horizontal() ? target.bounds.right - target.bounds.left
                        : target.bounds.top - target.bounds.bottom;
            }
        }
        return new Plan(operation.packing() ? -1 : placement.reference.index, targets.size(), List.copyOf(moves));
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
    private final class Geometry {
        private final Map<Integer, Frame> worldFrames = new HashMap<>();
        private final boolean afterEcsStep;
        private IntMap<IntArray> childrenByParent;
        private final OrientedBoundsComponent scratchBounds = new OrientedBoundsComponent();
        private final float[] corners = new float[8];

        private final int limit;
        private int visited;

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
            TransformComponent local = requireTransform(entity);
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
                AABBComponent a = world.getMapper(AABBComponent.class).getSafe(entity, null);
                return a == null ? null : new Bounds(a.minX, a.maxX, a.minY, a.maxY);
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
            return state.hierarchyVisible[entity] && state.boundsResolved[entity]
                    ? new Bounds(state.minX[entity], state.maxX[entity], state.minY[entity], state.maxY[entity]) : null;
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

    private record Bounds(float left, float right, float bottom, float top) {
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
