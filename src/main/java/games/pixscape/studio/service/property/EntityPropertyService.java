package games.pixscape.studio.service.property;

import games.pixscape.studio.history.commands.EditSpatialFootprintCommand;
import games.pixscape.runtime.spatial.ActorSpatialRectangleData;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import com.artemis.World;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.DimensionsComponent;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.PixscapeIdentityComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.VisibilityComponent;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.helper.GeometryHelper;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.ChangeEntityNameCommand;
import games.pixscape.studio.history.commands.ChangeEntityVisibilityCommand;
import games.pixscape.studio.history.commands.ChangeLightActivationCommand;
import games.pixscape.studio.history.commands.EditLightRadiusCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.EditTransformCommand;
import games.pixscape.studio.history.commands.EditTransformCommand.Snapshot;
import games.pixscape.studio.history.commands.GameObjectHierarchyCommandSupport;
import games.pixscape.studio.history.commands.TransformOp;
import games.pixscape.studio.scene.SceneEditorContext;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/** Synchronous, single-group edits on the owning Studio thread. No selection is required. */
public final class EntityPropertyService {
    public sealed interface Key<T> permits Scalar, Field, LightProperty {
        String id();
        Class<T> type();

        default String group() {
            return id();
        }
    }

    record Scalar<T>(String id, Class<T> type, String group) implements Key<T> {
        Scalar(String id, Class<T> type) {
            this(id, type, id);
        }
    }

    public record Choice(Object value, String label, boolean example) {
    }

    public static final Key<String> NAME = new Scalar<>("name", String.class);
    public static final Key<Boolean> VISIBLE = new Scalar<>("visible", Boolean.class);

    public static final Key<Boolean> ENABLED = new Scalar<>("light.enabled", Boolean.class);
    public static final Key<String> COLOR = new Scalar<>("light.color", String.class);

    public enum Field implements Key<Float> {
        X("transform.x", TransformOp.MOVE),
        Y("transform.y", TransformOp.MOVE),
        ROTATION("transform.rotation", TransformOp.ROTATE),
        SCALE_X("transform.scaleX", TransformOp.SCALE),
        SCALE_Y("transform.scaleY", TransformOp.SCALE),
        SCALE("transform.scale", TransformOp.SCALE),
        ORIGIN_X("transform.originX", TransformOp.ORIGIN),
        ORIGIN_Y("transform.originY", TransformOp.ORIGIN),
        WIDTH("dimensions.width", null),
        HEIGHT("dimensions.height", null);

        private final String id;
        private final TransformOp op;

        Field(String id, TransformOp op) {
            this.id = id;
            this.op = op;
        }

        public String id() {
            return id;
        }

        public Class<Float> type() {
            return Float.class;
        }

        @Override
        public String group() {
            return switch (this) {
                case X, Y -> "position";
                case SCALE_X, SCALE_Y -> "scaleAxes";
                case ORIGIN_X, ORIGIN_Y -> "origin";
                default -> id;
            };
        }

        public Constraint constraint() {
            return switch (this) {
                case WIDTH, HEIGHT -> Constraint.NONE;
                case SCALE -> Constraint.POSITIVE_UNIFORM;
                case ROTATION -> Constraint.ROTATION_DISABLING_REPEAT;
                default -> Constraint.FINITE;
            };
        }
    }

    private static List<Key<Float>> spatialKeys(String group, String... ids) {
        return java.util.Arrays.stream(ids).<Key<Float>>map(id -> new Scalar<>(id, Float.class, group)).toList();
    }

    public static final List<Key<Float>> FOOTPRINT = spatialKeys(SpatialActorProperties.FOOTPRINT,
            SpatialActorProperties.ALTITUDE, SpatialActorProperties.RADIUS,
            SpatialActorProperties.OFFSET_X, SpatialActorProperties.OFFSET_Y);
    public static final List<Key<Float>> VISUAL = spatialKeys(SpatialActorProperties.VISUAL,
            SpatialActorProperties.WIDTH, SpatialActorProperties.HEIGHT, SpatialActorProperties.X,
            SpatialActorProperties.Y, SpatialActorProperties.PIVOT_X, SpatialActorProperties.PIVOT_Y);

    public static boolean spatial(Key<?> key) {
        return FOOTPRINT.contains(key) || VISUAL.contains(key);
    }

    public static final List<Key<?>> KEYS = java.util.stream.Stream.<Key<?>>concat(List.<Key<?>>of(NAME, VISIBLE, Field.X, Field.Y, Field.ROTATION,
            Field.SCALE_X, Field.SCALE_Y, Field.SCALE, Field.ORIGIN_X, Field.ORIGIN_Y, Field.WIDTH, Field.HEIGHT,
            ENABLED, COLOR, LightProperty.INTENSITY, LightProperty.RADIUS, LightProperty.FALLOFF,
            LightProperty.HEIGHT, LightProperty.QUALITY, LightProperty.RESOLUTION, LightProperty.OPENING,
            LightProperty.INCLINATION, LightProperty.SOFTNESS, AnimationProperties.ASSET, AnimationProperties.CLIP,
            AnimationProperties.FPS, AnimationProperties.PLAYING, AnimationProperties.LOOP,
            AnimationProperties.SUPPORT_X, AnimationProperties.SUPPORT_Y, AnimationProperties.WIDTH, AnimationProperties.HEIGHT,
            MaterialProperties.TINT, MaterialProperties.BLEND, MaterialProperties.SHADER, MaterialProperties.IGNORE_AMBIENT).stream(),
            java.util.stream.Stream.concat(FOOTPRINT.stream(), VISUAL.stream())).toList();

    public enum Unit {
        TEXT, OWN_VISIBILITY, WORLD_PIVOT, LOCAL_PIVOT, WORLD_MINUS_ORIGIN, LOCAL_MINUS_ORIGIN,
        LOCAL_PIXELS, OWNER_PROJECTED_PIXELS, OWNER_LOCAL_PIXELS, ABSOLUTE_ALTITUDE, EDITOR_DEGREES, RATIO, SWITCH, LINEAR_RGB, MULTIPLIER, WORLD_PIXELS, EXPONENT,
        ANIMATION_ASSET, CLIP_NAME, FRAMES_PER_SECOND, RGBA8888, BLEND_MODE, SHADER_NAME,
        SOURCE_Z, SHADOW_MODE, PIXELS, FULL_ANGLE_DEGREES, AZIMUTH_DEGREES, ELEVATION_DEGREES
    }

    public enum Constraint {
        NONE, FINITE, POSITIVE_UNIFORM, ROTATION_DISABLING_REPEAT,
        LIGHT_ACTIVATION("Forward allows at most one enabled, visible light when scene lighting is on"),
        ASSOCIATED("Associated animations only. Changing asset selects its initial clip"),
        CLIP("Clip of the active animation"), FPS(">= 0.1"), RGBA("#RRGGBBAA"),
        BLEND("Use a listed blend mode compatible with scene lighting and the effective renderer"),
        MATERIAL_SHADER("Registered Texture Array material shader"),
        RGB("#RRGGBB"), NONNEGATIVE(">= 0"), POSITIVE("> 0"),
        RADIUS(">= " + EditLightRadiusCommand.MIN_RADIUS + " with finite diameter"),
        OPENING("1..179"), INCLINATION("-90..90"), ZERO_TO_ONE("0..1"),
        SHADOW_QUALITY("0=None, 1=Hard, 2=PCF"), SHADOW_RESOLUTION("256, 512, 1024");

        public final String domain;

        Constraint() {
            this(null);
        }

        Constraint(String domain) {
            this.domain = domain;
        }

        /** Interactive fields may snap to a closed boundary. Requests are always validated as submitted. */
        public float bounded(float value) {
            if (!Float.isFinite(value)) {
                return value;
            }
            return switch (this) {
                case FPS -> Math.max(0.1f, value);
                case NONNEGATIVE -> Math.max(0, value);
                case RADIUS -> EditLightRadiusCommand.clamp(value);
                case OPENING -> Math.clamp(value, 1f, 179f);
                case INCLINATION -> Math.clamp(value, ConeLightComponent.MIN_INCLINATION_DEG,
                        ConeLightComponent.MAX_INCLINATION_DEG);
                case ZERO_TO_ONE -> Math.clamp(value, 0f, 1f);
                default -> value;
            };
        }

        boolean accepts(float value) {
            return Float.isFinite(value) && bounded(value) == value && switch (this) {
                case POSITIVE, POSITIVE_UNIFORM -> value > 0;
                case RADIUS -> Float.isFinite(value * 2f);
                case SHADOW_QUALITY -> value == 0 || value == 1 || value == 2;
                case SHADOW_RESOLUTION -> value == 256 || value == 512 || value == 1024;
                default -> true;
            };
        }
    }

    public enum Reason {
        INVALID_CHOICE, BLEND_NOT_ALLOWED, INVALID_TARGET, NOT_APPLICABLE, FORWARD_LIGHT_LIMIT, READ_ONLY, PHYSICS_LOCKED,
        INCOMPATIBLE_GROUP, INVALID_VALUE, INVALID_TRANSFORM, HISTORY_BUSY, NOT_APPLIED
    }

    public record Description<T>(Key<T> key, T value, Unit unit, Constraint constraint, Reason reason) {
        public boolean applicable() {
            return reason != Reason.INVALID_TARGET && reason != Reason.NOT_APPLICABLE;
        }

        public boolean editable() {
            return reason == null;
        }
    }

    public enum Status {
        APPLIED, UNCHANGED, REFUSED
    }

    public record Result(Status status, Reason reason, Key<?> invalidKey) {
        private static final Result APPLIED = new Result(Status.APPLIED, null, null);
        private static final Result UNCHANGED = new Result(Status.UNCHANGED, null, null);

        private static Result refused(Reason reason, Key<?> key) {
            return new Result(Status.REFUSED, reason, key);
        }
    }

    private final SceneEditorContext owner;
    private final AnimationProperties animations = new AnimationProperties();

    public void bindAnimationAssets(IntFunction<AssetMeta> lookup, IntConsumer refresh) {
        animations.bind(lookup, refresh);
    }

    public EntityPropertyService(SceneEditorContext owner) {
        this.owner = Objects.requireNonNull(owner);
    }

    /** Bind once at selection time. Never reacquire a target from a transient ID at commit time. */
    public Target target(int entity) {
        return new Target(entity);
    }

    /** Immutable native values. Projection never constructs a command or binds an identity. */
    record Projection(Snapshot pose, String name, Boolean visible) {
        public boolean sameAs(Projection other) {
            return other != null && pose.sameAs(other.pose) && Objects.equals(name, other.name)
                    && Objects.equals(visible, other.visible);
        }
    }

    record ProjectedEdit(Result result, Projection after) {}

    private static final class Group {
        Snapshot before;
        Snapshot after;
        Object oldValue;
        boolean transform;
        boolean activation;
        EditSpatialFootprintCommand.Snapshot footprint;
        ActorSpatialRectangleData visual;
    }

    public static final List<Key<?>> PROJECTABLE = List.of(NAME, VISIBLE, Field.X, Field.Y,
            Field.SCALE_X, Field.SCALE_Y, Field.ROTATION, Field.ORIGIN_X, Field.ORIGIN_Y);

    public final class Target {
        private final int entity;
        private SpatialActorProperties spatialSource;
        private final int stable;
        private final long generation = owner.generation();
        private final int attachment = owner.attachCount();

        private Target(int entity) {
            this.entity = entity;
            stable = owner.isInitialized() && entity >= 0 && owner.world().getEntityManager().isActive(entity)
                    ? owner.identityRegistry().getStableId(entity) : -1;
        }

        public boolean matches(World world, int id) {
            return entity == id && valid() && owner.world() == world;
        }

        private boolean valid() {
            return stable > 0 && owner.isActive() && owner.isInitialized()
                    && generation == owner.generation() && attachment == owner.attachCount()
                    && owner.world().getEntityManager().isActive(entity)
                    && owner.world().getMapper(PixscapeIdentityComponent.class).has(entity)
                    && owner.identityRegistry().getStableId(entity) == stable
                    && owner.identityRegistry().findByStableId(stable) == entity;
        }

        public <T> Description<T> describe(Key<T> key) {
            return describe(key, null);
        }

        private <T> Description<T> describe(Key<T> key, Projection projected) {
            if (!valid()) {
                return unavailable(key, Reason.INVALID_TARGET);
            }
            World world = owner.world();
            if (world.getMapper(LayerComponent.class).has(entity)
                    || world.getMapper(PhysicsJointComponent.class).has(entity)) {
                return unavailable(key, Reason.NOT_APPLICABLE);
            }
            if (key == NAME) {
                String name = projected != null ? projected.name : world.getMapper(PixscapeIdentityComponent.class).get(entity).name;
                return new Description<>(key, key.type().cast(Objects.requireNonNullElse(name, "")),
                        Unit.TEXT, Constraint.NONE, null);
            }
            boolean light = world.getMapper(PointLightComponent.class).has(entity)
                    || world.getMapper(ConeLightComponent.class).has(entity);
            if (key == VISIBLE) {
                var visibility = world.getMapper(VisibilityComponent.class).getSafe(entity, null);
                if (visibility == null) {
                    return unavailable(key, Reason.NOT_APPLICABLE);
                }
                return new Description<>(key, key.type().cast(projected != null ? projected.visible : visibility.visible), Unit.OWN_VISIBILITY,
                        light ? Constraint.LIGHT_ACTIVATION : Constraint.NONE, null);
            }
            if (spatial(key)) {
                return describeSpatial(key);
            }
            if (light && key != Field.X && key != Field.Y) {
                return LightProperty.describe(world, entity, key);
            }
            if (AnimationProperties.KEYS.contains(key)) {
                return AnimationProperties.describe(world, entity, key);
            }
            if (!(key instanceof Field field)) {
                return MaterialProperties.describe(world, entity, key);
            }
            return describeField(world, key, field, light, projected);
        }

        public boolean spatialRepresentationChanged() {
            return spatialSource != null && valid() && !spatialSource.sameRepresentation(owner.world(), entity);
        }

        public SpatialActorProperties spatialIdentity() {
            return valid() ? SpatialActorProperties.capture(owner.world(), owner.identityRegistry(), entity) : null;
        }

        private <T> Description<T> describeSpatial(Key<T> key) {
            var world = owner.world();
            int parent = SpatialActorProperties.owner(world, entity);
            if (parent < 0) {
                return unavailable(key, Reason.NOT_APPLICABLE);
            }
            if (spatialSource == null) {
                spatialSource = spatialIdentity();
            }
            boolean circle = FOOTPRINT.contains(key);
            float value;
            Unit unit;
            if (circle) {
                value = SpatialActorProperties.footprint(world.getMapper(SpatialFootprintComponent.class).get(parent), key.id());
                unit = switch (key.id()) {
                    case SpatialActorProperties.ALTITUDE -> Unit.ABSOLUTE_ALTITUDE;
                    case SpatialActorProperties.RADIUS -> Unit.WORLD_PIXELS;
                    default -> Unit.OWNER_LOCAL_PIXELS;
                };
            } else {
                var current = SpatialActorProperties.visual(world, entity);
                if (current == null) {
                    return unavailable(key, Reason.NOT_APPLICABLE);
                }
                value = SpatialActorProperties.pixels(current, world.getMapper(DimensionsComponent.class).get(entity), key.id());
                unit = switch (key.id()) {
                    case SpatialActorProperties.PIVOT_X, SpatialActorProperties.PIVOT_Y -> Unit.OWNER_PROJECTED_PIXELS;
                    default -> Unit.LOCAL_PIXELS;
                };
            }
            var constraint = SpatialActorProperties.positive(key.id()) ? Constraint.POSITIVE : Constraint.FINITE;
            if (!constraint.accepts(value)) {
                return unavailable(key, Reason.NOT_APPLICABLE);
            }
            boolean writable = spatialSource != null && (!circle || parent == entity)
                    && SpatialActorProperties.writable(world, owner.layerService(), entity);
            return new Description<>(key, key.type().cast(value), unit, constraint, writable ? null : Reason.READ_ONLY);
        }

        /** Enumerate current choices only for explicit discovery or an Inspector list refresh. */
        public List<Choice> choices(Key<?> key) {
            if (!describe(key).applicable()) {
                return List.of();
            }
            return AnimationProperties.KEYS.contains(key) ? animations.choices(owner.world(), entity, key)
                    : MaterialProperties.choices(owner.world(), owner.sceneMeta(), entity, key);
        }

        private <T> Description<T> describeField(World world, Key<T> key, Field field, boolean light, Projection projected) {
            var t = world.getMapper(TransformComponent.class).getSafe(entity, null);
            boolean particle = world.getMapper(ParticleEmitterComponent.class).has(entity);
            boolean group = world.getMapper(GameObjectComponent.class).has(entity);
            boolean translationOnly = TiledEntityRole.of(world, entity).translationOnly();
            boolean eligible = switch (field) {
                case X, Y -> true;
                case ROTATION -> !particle && !translationOnly;
                case SCALE -> group && !translationOnly;
                default -> !particle && !group && !translationOnly;
            };
            if (!eligible || (field.op != null && t == null)) {
                return unavailable(key, Reason.NOT_APPLICABLE);
            }
            if (field.op == null) {
                var size = world.getMapper(DimensionsComponent.class).getSafe(entity, null);
                if (size == null) {
                    return unavailable(key, Reason.NOT_APPLICABLE);
                }
                return new Description<>(key, key.type().cast(field == Field.WIDTH ? size.width : size.height),
                        Unit.LOCAL_PIXELS, Constraint.NONE, Reason.READ_ONLY);
            }
            if (projected != null) {
                t = new TransformComponent();
                projected.pose.apply(t);
            }
            boolean offset = !light && !particle && world.getMapper(AssetRefComponent.class).has(entity);
            float value = switch (field) {
                case X -> offset ? t.x - t.originX : t.x;
                case Y -> offset ? t.y - t.originY : t.y;
                case ROTATION -> GeometryHelper.rotationRadToEditorDeg(t.rotationRad);
                case SCALE_X, SCALE -> t.scaleX;
                case SCALE_Y -> t.scaleY;
                case ORIGIN_X -> t.originX;
                case ORIGIN_Y -> t.originY;
                default -> throw new IllegalStateException("Expected a transform field");
            };
            Unit unit = switch (field.op) {
                case MOVE -> world.getMapper(GameObjectMemberComponent.class).has(entity)
                        ? (offset ? Unit.LOCAL_MINUS_ORIGIN : Unit.LOCAL_PIVOT)
                        : (offset ? Unit.WORLD_MINUS_ORIGIN : Unit.WORLD_PIVOT);
                case ORIGIN -> Unit.LOCAL_PIXELS;
                case ROTATE -> Unit.EDITOR_DEGREES;
                case SCALE -> Unit.RATIO;
            };
            boolean locked = field == Field.SCALE
                    && GameObjectHierarchyCommandSupport.isPhysicsAncestorScaleLocked(world, entity);
            return new Description<>(key, key.type().cast(value), unit, field.constraint(),
                    locked ? Reason.PHYSICS_LOCKED : null);
        }

        public <T> Result write(Key<T> key, T value) {
            return writeGroup(Collections.singletonMap(key, value));
        }

        /** Validate one group completely before constructing a command or allocating a history ID. */
        public Result writeGroup(Map<Key<?>, ?> values) {
            return writeGroup(values, false);
        }

        /** Only the Inspector may request the document's interactive Legacy confirmation. */
        public Result requestActivation(Key<Boolean> key, boolean value) {
            return writeGroup(Map.of(key, value), true);
        }

        Projection snapshot() {
            var pose = owner.world().getMapper(TransformComponent.class).getSafe(entity, null);
            if (!valid() || pose == null) {
                return null;
            }
            return new Projection(Snapshot.capture(pose), describe(NAME).value(), describe(VISIBLE).value());
        }

        /** For ordinary, independently transformable entities only. */
        ProjectedEdit project(Projection projected, Map<Key<?>, ?> values) {
            var plan = new Group();
            for (var key : values.keySet()) {
                if (!PROJECTABLE.contains(key)) {
                    return new ProjectedEdit(Result.refused(Reason.NOT_APPLICABLE, key), projected);
                }
            }
            Result result = validate(values, projected, plan);
            if (result != null) {
                return new ProjectedEdit(result, projected);
            }
            var next = new Projection(plan.transform ? plan.after : projected.pose,
                    values.containsKey(NAME) ? (String) values.get(NAME) : projected.name,
                    values.containsKey(VISIBLE) ? (Boolean) values.get(VISIBLE) : projected.visible);
            return new ProjectedEdit(Result.APPLIED, next);
        }

        Command projectedCommand(Key<?> key, Projection before, Projection after) {
            var world = owner.world();
            var ids = owner.historyManager().historyIds();
            if (key == NAME) {
                return new ChangeEntityNameCommand(world, ids, ids.ensureForEntity(entity),
                        before.name, after.name, EventFlow.tag(this));
            }
            if (key == VISIBLE) {
                return new ChangeEntityVisibilityCommand(world, ids, entity, before.visible, after.visible);
            }
            return new EditTransformCommand(world, ids, entity, ((Field) key).op, before.pose, after.pose);
        }

        /** Null means an effective, validated group ready for command construction. */
        private Result validate(Map<Key<?>, ?> values, Projection projected, Group plan) {
            if (values.isEmpty()) {
                return Result.refused(Reason.INVALID_VALUE, null);
            }
            Key<?> first = values.keySet().iterator().next();
            boolean changed = false;
            for (var entry : values.entrySet()) {
                var key = entry.getKey();
                var description = describe(key, projected);
                if (!description.editable()) {
                    return Result.refused(description.reason(), key);
                }
                if (!first.group().equals(key.group())) {
                    return Result.refused(Reason.INCOMPATIBLE_GROUP, key);
                }
                Object value = entry.getValue();
                if (!key.type().isInstance(value)) {
                    return Result.refused(Reason.INVALID_VALUE, key);
                }
                if (value instanceof Float number && !description.constraint().accepts(number)) {
                    return Result.refused(Reason.INVALID_VALUE, key);
                }
                if ((key == COLOR && !((String) value).matches("#[0-9a-fA-F]{6}"))
                        || (key == MaterialProperties.TINT && !((String) value).matches("#[0-9a-fA-F]{8}"))) {
                    return Result.refused(Reason.INVALID_VALUE, key);
                }
                if ((key == AnimationProperties.ASSET || key == AnimationProperties.CLIP)
                        && !animations.accepts(owner.world(), entity, key, value)) {
                    return Result.refused(Reason.INVALID_CHOICE, key);
                }
                if (spatial(key)) {
                    if (sameValue(key, value, description.value())) {
                        continue;
                    }
                    var world = owner.world();
                    if (FOOTPRINT.contains(key)) {
                        if (plan.footprint == null) {
                            plan.footprint = EditSpatialFootprintCommand.Snapshot.capture(
                                    world.getMapper(SpatialFootprintComponent.class).get(entity));
                        }
                        plan.footprint = SpatialActorProperties.change(plan.footprint, key.id(), (Float) value);
                    } else {
                        if (plan.visual == null) {
                            plan.visual = SpatialActorProperties.visual(world, entity).copy();
                        }
                        if (!SpatialActorProperties.change(plan.visual, world.getMapper(DimensionsComponent.class).get(entity),
                                key.id(), (Float) value)) {
                            return Result.refused(Reason.INVALID_VALUE, key);
                        }
                    }
                    changed = true;
                } else if (key instanceof Field field && description.unit() != Unit.AZIMUTH_DEGREES) {
                    plan.transform = true;
                    float number = (Float) value;
                    // Avoid round-tripping an unchanged axis through a lossy unit conversion.
                    if (number == (Float) description.value()) {
                        continue;
                    }
                    if (plan.before == null) {
                        plan.before = projected != null ? projected.pose
                                : Snapshot.capture(owner.world().getMapper(TransformComponent.class).get(entity));
                        plan.after = plan.before;
                    }
                    plan.after = edit(plan.after, field, number, description.unit());
                    if (plan.after == null) {
                        return Result.refused(Reason.INVALID_VALUE, key);
                    }
                } else {
                    plan.oldValue = description.value();
                    changed |= !sameValue(key, value, plan.oldValue);
                    plan.activation = description.constraint() == Constraint.LIGHT_ACTIVATION;
                }
            }
            if (spatial(first) && !Objects.equals(spatialSource, spatialIdentity())) {
                return Result.refused(Reason.INVALID_TARGET, first);
            }
            if (plan.transform ? plan.before == null || plan.before.sameAs(plan.after) : !changed) {
                return Result.UNCHANGED;
            }
            return null;
        }

        private Result writeGroup(Map<Key<?>, ?> values, boolean interactive) {
            var plan = new Group();
            var result = validate(values, null, plan);
            if (result != null) {
                return result;
            }
            Key<?> first = values.keySet().iterator().next();
            if (spatial(first)) {
                return commitSpatial(spatialSource, plan.footprint, plan.visual);
            }
            Object value = values.get(first);
            Snapshot before = plan.before;
            Snapshot after = plan.after;
            Object oldValue = plan.oldValue;
            boolean transform = plan.transform;
            boolean activation = plan.activation;
            HistoryManager history = owner.historyManager();
            if (!history.isIdle()) {
                return Result.refused(Reason.HISTORY_BUSY, first);
            }
            var world = owner.world();
            var ids = history.historyIds();
            Command command;
            if (first == NAME) {
                command = new ChangeEntityNameCommand(world, ids, ids.ensureForEntity(entity),
                        (String) oldValue, (String) value, EventFlow.tag(this));
            } else if (activation) {
                boolean visibility = first == VISIBLE;
                boolean enabled = (Boolean) value;
                if (!interactive && history.exceedsForwardLimit(world, owner.sceneMeta(),
                        ChangeLightActivationCommand.additionalActiveLights(world, entity, visibility, enabled))) {
                    return Result.refused(Reason.FORWARD_LIGHT_LIMIT, first);
                }
                command = new ChangeLightActivationCommand(world, ids, entity, visibility, enabled);
            } else if (first == VISIBLE) {
                command = new ChangeEntityVisibilityCommand(world, ids, entity, (Boolean) oldValue, (Boolean) value);
            } else if (AnimationProperties.KEYS.contains(first)) {
                try {
                    command = animations.command(world, ids, entity, values);
                } catch (IllegalArgumentException invalid) {
                    return Result.refused(Reason.INVALID_VALUE, first);
                }
            } else if (first == MaterialProperties.TINT || first == MaterialProperties.SHADER
                    || first == MaterialProperties.BLEND || first == MaterialProperties.IGNORE_AMBIENT) {
                command = MaterialProperties.command(world, owner.sceneMeta(), ids, entity, first, value);
            } else if (!transform) {
                command = LightProperty.command(world, ids, entity, first, value);
                if (command instanceof HistoryManager.SupportsNoop check && check.isNoop()) {
                    return Result.UNCHANGED;
                }
            } else {
                try {
                    var editCommand = new EditTransformCommand(world, ids, entity, ((Field) first).op, before, after);
                    if (editCommand.isNoop()) {
                        return Result.refused(Reason.INVALID_TRANSFORM, first);
                    }
                    command = editCommand;
                } catch (IllegalArgumentException invalid) {
                    return Result.refused(Reason.INVALID_TRANSFORM, first);
                }
            }
            if (command == null) {
                return Result.refused(Reason.INVALID_CHOICE, first);
            }
            if (!execute(history, command)) {
                return Result.refused(first == MaterialProperties.BLEND ? Reason.BLEND_NOT_ALLOWED : Reason.NOT_APPLIED, first);
            }
            // Compare in native units for lossy conversions (origin offsets and angles).
            boolean applied;
            if (transform) {
                applied = after.sameAs(Snapshot.capture(world.getMapper(TransformComponent.class).get(entity)));
            } else if (first == Field.ROTATION) {
                applied = world.getMapper(TransformComponent.class).get(entity).rotationRad
                        == LightProperty.rotationRadians((Float) value);
            } else {
                applied = true;
                for (var entry : values.entrySet()) {
                    if (!sameValue(entry.getKey(), entry.getValue(), describe(entry.getKey()).value())) {
                        return Result.refused(Reason.NOT_APPLIED, entry.getKey());
                    }
                }
            }
            return applied ? Result.APPLIED : Result.refused(Reason.NOT_APPLIED, first);
        }

        /** Native gesture candidates must not round-trip through display pixels. */
        public Result commitSpatial(SpatialActorProperties expected, EditSpatialFootprintCommand.Snapshot footprint,
                                    ActorSpatialRectangleData visual) {
            if (expected == null || !expected.equals(spatialIdentity()) || (footprint == null) == (visual == null)) {
                return Result.refused(Reason.INVALID_TARGET, null);
            }
            World world = owner.world();
            if (!SpatialActorProperties.writable(world, owner.layerService(), entity)
                    || footprint != null && SpatialActorProperties.owner(world, entity) != entity) {
                return Result.refused(Reason.READ_ONLY, null);
            }
            var history = owner.historyManager();
            if (!history.isIdle()) {
                return Result.refused(Reason.HISTORY_BUSY, null);
            }
            Command command;
            try {
                command = footprint != null
                        ? SpatialActorProperties.footprintCommand(world, history.historyIds(), entity, footprint)
                        : SpatialActorProperties.visualCommand(world, history.historyIds(), entity, visual);
            } catch (IllegalArgumentException invalid) {
                return Result.refused(Reason.INVALID_VALUE, null);
            }
            if (command == null) {
                return Result.UNCHANGED;
            }
            if (!execute(history, command)) {
                return Result.refused(Reason.NOT_APPLIED, null);
            }
            spatialSource = spatialIdentity();
            boolean applied = footprint != null
                    ? footprint.equals(EditSpatialFootprintCommand.Snapshot.capture(
                            world.getMapper(SpatialFootprintComponent.class).getSafe(entity, null)))
                    : spatialSource != null && spatialSource.exact() && visual.same(SpatialActorProperties.visual(world, entity));
            if (!applied) {
                throw new IllegalStateException("Spatial edit could not be verified after publication");
            }
            return Result.APPLIED;
        }

        private static boolean execute(HistoryManager history, Command command) {
            long revision = history.getMutationRevision();
            int cursor = history.getCursor();
            history.execute(command);
            return history.getMutationRevision() == revision + 1 && history.getCursor() == cursor + 1
                    && history.undoHead() == command;
        }

        private static boolean sameValue(Key<?> key, Object value, Object current) {
            if (key == COLOR || key == MaterialProperties.TINT) {
                return ((String) value).equalsIgnoreCase((String) current);
            }
            if (value instanceof Float number && current instanceof Float old) {
                return number.floatValue() == old.floatValue();
            }
            return value.equals(current);
        }
    }

    static <T> Description<T> unavailable(Key<T> key, Reason reason) {
        return new Description<>(key, null, null, Constraint.NONE, reason);
    }

    private static Snapshot edit(Snapshot before, Field field, float value, Unit unit) {
        if (unit == Unit.LOCAL_MINUS_ORIGIN || unit == Unit.WORLD_MINUS_ORIGIN) {
            value += field == Field.X ? before.originX() : before.originY();
            if (!Float.isFinite(value)) {
                return null;
            }
        }
        return switch (field) {
            case X -> before.withX(value);
            case Y -> before.withY(value);
            case ROTATION -> before.withRotationRad(GeometryHelper.editorDegToRotationRad(value));
            case SCALE -> before.withUniformScale(value);
            case SCALE_X -> before.withScaleX(value);
            case SCALE_Y -> before.withScaleY(value);
            case ORIGIN_X -> before.withOriginX(value);
            case ORIGIN_Y -> before.withOriginY(value);
            default -> throw new IllegalStateException("Expected an editable field");
        };
    }
}
