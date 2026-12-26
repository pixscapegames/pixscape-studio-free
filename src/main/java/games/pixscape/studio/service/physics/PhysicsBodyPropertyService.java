package games.pixscape.studio.service.physics;

import com.artemis.World;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.EditPhysicsBodyCommand;
import games.pixscape.studio.history.commands.EditPhysicsBodyCommand.Snapshot;
import games.pixscape.studio.history.commands.Command;

import java.util.Map;
import java.util.function.UnaryOperator;

/** Authored body properties only. Inspection and projection never bind a history identity. */
public final class PhysicsBodyPropertyService {
    public enum Policy { INSPECTOR, STRICT }

    public record State(Snapshot values, boolean staticOnly) {
    }

    private PhysicsBodyPropertyService() {
    }

    public static State inspect(World world, int entity) {
        if (entity < 0 || !world.getEntityManager().isActive(entity)) {
            throw new IllegalStateException("Inactive body owner.");
        }
        var body = world.getMapper(PhysicsBodyComponent.class).getSafe(entity, null);
        if (body == null) {
            throw new IllegalStateException("Missing physics body.");
        }
        boolean tiled = world.getMapper(TiledLayerComponent.class).has(entity);
        var values = Snapshot.capture(body);
        return new State(tiled ? values.withType(PhysicsBodyComponent.STATIC) : values, tiled);
    }

    public static String typeName(int type) {
        return switch (type) {
            case PhysicsBodyComponent.STATIC -> "STATIC";
            case PhysicsBodyComponent.KINEMATIC -> "KINEMATIC";
            case PhysicsBodyComponent.DYNAMIC -> "DYNAMIC";
            default -> throw new IllegalArgumentException("Invalid body type.");
        };
    }

    public static Snapshot project(State state, Map<String, ?> patch, Policy policy) {
        if (policy == null || patch == null || patch.isEmpty()) {
            throw new IllegalArgumentException("Missing body edit.");
        }
        var result = state.values();
        for (var field : patch.entrySet()) {
            Object value = field.getValue();
            result = switch (field.getKey()) {
                case "type" -> result.withType(type(value));
                case "gravityScale" -> result.withGravityScale(number(value, false));
                case "linearDamping" -> result.withLinearDamping(number(value, policy == Policy.STRICT));
                case "angularDamping" -> result.withAngularDamping(number(value, policy == Policy.STRICT));
                case "fixedRotation" -> result.withFixedRotation(flag(value));
                case "bullet" -> result.withBullet(flag(value));
                case "allowSleep" -> result.withAllowSleep(flag(value));
                default -> throw new IllegalArgumentException("Unknown body property.");
            };
        }
        if (state.staticOnly() && result.type() != PhysicsBodyComponent.STATIC) {
            if (policy == Policy.STRICT) {
                throw new IllegalArgumentException("Tiled bodies must be static.");
            }
            return result.withType(PhysicsBodyComponent.STATIC);
        }
        return result;
    }

    public static boolean apply(World world, HistoryManager history, int entity, Map<String, ?> patch, Policy policy) {
        return apply(world, history, entity, patch, policy, UnaryOperator.identity());
    }

    static boolean apply(World world, HistoryManager history, int entity, Map<String, ?> patch, Policy policy,
                         UnaryOperator<Command> guard) {
        var state = inspect(world, entity);
        var after = project(state, patch, policy);
        if (after.sameAs(state.values())) {
            return false;
        }
        long revision = history.getMutationRevision();
        history.execute(guard.apply(new EditPhysicsBodyCommand(world, history.historyIds(), entity, state.values(), after)));
        if (history.getMutationRevision() != revision + 1 || !after.sameAs(inspect(world, entity).values())) {
            throw new IllegalStateException("Body edit could not be verified.");
        }
        return true;
    }

    public static int type(Object value) {
        if (value instanceof String text) {
            return switch (text) {
                case "STATIC" -> PhysicsBodyComponent.STATIC;
                case "KINEMATIC" -> PhysicsBodyComponent.KINEMATIC;
                case "DYNAMIC" -> PhysicsBodyComponent.DYNAMIC;
                default -> throw new IllegalArgumentException("Invalid body type.");
            };
        }
        throw new IllegalArgumentException("Expected a body type.");
    }

    private static boolean flag(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        throw new IllegalArgumentException("Expected a boolean.");
    }

    private static float number(Object value, boolean nonnegative) {
        if (!(value instanceof Number n) || !Float.isFinite(n.floatValue())
                || nonnegative && n.doubleValue() < 0
                || n.floatValue() == 0 && (n.doubleValue() != 0
                || n instanceof java.math.BigDecimal decimal && decimal.signum() != 0)) {
            throw new IllegalArgumentException("Invalid body property value.");
        }
        return n.floatValue();
    }
}
