package games.pixscape.studio.service.property;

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
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.helper.GeometryHelper;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.ChangeEntityNameCommand;
import games.pixscape.studio.history.commands.ChangeEntityVisibilityCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.EditTransformCommand;
import games.pixscape.studio.history.commands.EditTransformCommand.Snapshot;
import games.pixscape.studio.history.commands.GameObjectHierarchyCommandSupport;
import games.pixscape.studio.history.commands.TransformOp;
import games.pixscape.studio.scene.SceneEditorContext;

import java.util.List;
import java.util.Objects;

/** Synchronous, single-property edits on the owning Studio thread. No selection is required. */
public final class EntityPropertyService {
    public sealed interface Key<T> permits Scalar, Field {
        String id();
        Class<T> type();
    }

    private record Scalar<T>(String id, Class<T> type) implements Key<T> {
    }

    public static final Key<String> NAME = new Scalar<>("name", String.class);
    public static final Key<Boolean> VISIBLE = new Scalar<>("visible", Boolean.class);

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

        public Constraint constraint() {
            return switch (this) {
                case WIDTH, HEIGHT -> Constraint.NONE;
                case SCALE -> Constraint.POSITIVE_UNIFORM;
                case ROTATION -> Constraint.ROTATION_DISABLING_REPEAT;
                default -> Constraint.FINITE;
            };
        }
    }

    public static final List<Key<?>> KEYS = List.of(NAME, VISIBLE, Field.X, Field.Y, Field.ROTATION,
            Field.SCALE_X, Field.SCALE_Y, Field.SCALE, Field.ORIGIN_X, Field.ORIGIN_Y, Field.WIDTH, Field.HEIGHT);

    public enum Unit {
        TEXT, OWN_VISIBILITY, WORLD_PIVOT, LOCAL_PIVOT, WORLD_MINUS_ORIGIN, LOCAL_MINUS_ORIGIN,
        LOCAL_PIXELS, EDITOR_DEGREES, RATIO
    }

    public enum Constraint {
        NONE, FINITE, POSITIVE_UNIFORM, ROTATION_DISABLING_REPEAT
    }

    public enum Reason {
        INVALID_TARGET, NOT_APPLICABLE, SPECIALIZED_CONTROL, READ_ONLY, PHYSICS_LOCKED,
        INVALID_VALUE, INVALID_TRANSFORM, HISTORY_BUSY, NOT_APPLIED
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

    public record Result(Status status, Reason reason) {
        private static final Result APPLIED = new Result(Status.APPLIED, null);
        private static final Result UNCHANGED = new Result(Status.UNCHANGED, null);

        private static Result refused(Reason reason) {
            return new Result(Status.REFUSED, reason);
        }
    }

    private final SceneEditorContext owner;

    public EntityPropertyService(SceneEditorContext owner) {
        this.owner = Objects.requireNonNull(owner);
    }

    /** Bind once at selection time. Never reacquire a target from a transient ID at commit time. */
    public Target target(int entity) {
        return new Target(entity);
    }

    public final class Target {
        private final int entity;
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
            if (!valid()) {
                return unavailable(key, Reason.INVALID_TARGET);
            }
            World world = owner.world();
            if (world.getMapper(LayerComponent.class).has(entity)
                    || world.getMapper(PhysicsJointComponent.class).has(entity)) {
                return unavailable(key, Reason.NOT_APPLICABLE);
            }
            if (key == NAME) {
                String name = world.getMapper(PixscapeIdentityComponent.class).get(entity).name;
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
                return new Description<>(key, key.type().cast(visibility.visible), Unit.OWN_VISIBILITY,
                        Constraint.NONE, light ? Reason.SPECIALIZED_CONTROL : null);
            }
            if (light) {
                return unavailable(key, Reason.NOT_APPLICABLE);
            }
            return describeField(world, key, (Field) key);
        }

        private <T> Description<T> describeField(World world, Key<T> key, Field field) {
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
            boolean offset = !particle && world.getMapper(AssetRefComponent.class).has(entity);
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
            var description = describe(key);
            if (!description.editable()) {
                return Result.refused(description.reason());
            }
            if (!key.type().isInstance(value)) {
                return Result.refused(Reason.INVALID_VALUE);
            }
            if (value instanceof Float number) {
                if (!Float.isFinite(number)
                        || (description.constraint() == Constraint.POSITIVE_UNIFORM && number <= 0)) {
                    return Result.refused(Reason.INVALID_VALUE);
                }
                if (number.floatValue() == (Float) description.value()) {
                    return Result.UNCHANGED;
                }
            } else if (value.equals(description.value())) {
                return Result.UNCHANGED;
            }
            HistoryManager history = owner.historyManager();
            if (!history.isIdle()) {
                return Result.refused(Reason.HISTORY_BUSY);
            }
            var world = owner.world();
            var ids = history.historyIds();
            Command command;
            if (key == NAME) {
                command = new ChangeEntityNameCommand(world, ids, ids.ensureForEntity(entity),
                        (String) description.value(), (String) value, EventFlow.tag(this));
            } else if (key == VISIBLE) {
                command = new ChangeEntityVisibilityCommand(world, ids, entity, (Boolean) description.value(), (Boolean) value);
            } else {
                Field field = (Field) key;
                var before = Snapshot.capture(world.getMapper(TransformComponent.class).get(entity));
                var after = edit(before, field, (Float) value, description.unit());
                if (after == null) {
                    return Result.refused(Reason.INVALID_VALUE);
                }
                if (before.sameAs(after)) {
                    return Result.UNCHANGED;
                }
                try {
                    var transform = new EditTransformCommand(world, ids, entity, field.op, before, after);
                    if (transform.isNoop()) {
                        return Result.refused(Reason.INVALID_TRANSFORM);
                    }
                    command = transform;
                } catch (IllegalArgumentException invalid) {
                    return Result.refused(Reason.INVALID_TRANSFORM);
                }
            }
            long revision = history.getMutationRevision();
            int cursor = history.getCursor();
            history.execute(command);
            return history.getMutationRevision() == revision + 1 && history.getCursor() == cursor + 1
                    && history.undoHead() == command ? Result.APPLIED : Result.refused(Reason.NOT_APPLIED);
        }
    }

    private static <T> Description<T> unavailable(Key<T> key, Reason reason) {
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
