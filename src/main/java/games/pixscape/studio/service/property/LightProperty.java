package games.pixscape.studio.service.property;

import com.artemis.World;
import com.badlogic.gdx.math.MathUtils;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.EditLightAppearanceCommand;
import games.pixscape.studio.history.commands.EditLightAppearanceCommand.Channel;
import games.pixscape.studio.history.commands.EditLightAppearanceCommand.Rgb;
import games.pixscape.studio.history.commands.EditLightRadiusCommand;
import games.pixscape.studio.history.commands.EditLightingCommand;
import games.pixscape.studio.history.commands.EditLightingCommand.Property;
import games.pixscape.studio.service.property.EntityPropertyService.Constraint;
import games.pixscape.studio.service.property.EntityPropertyService.Description;
import games.pixscape.studio.service.property.EntityPropertyService.Field;
import games.pixscape.studio.service.property.EntityPropertyService.Key;
import games.pixscape.studio.service.property.EntityPropertyService.Reason;
import games.pixscape.studio.service.property.EntityPropertyService.Unit;

import java.util.HexFormat;

import static games.pixscape.studio.service.property.EntityPropertyService.COLOR;
import static games.pixscape.studio.service.property.EntityPropertyService.ENABLED;

/** Source values only. Scene lighting and receiver surfaces have independent authoring paths. */
public enum LightProperty implements Key<Float> {
    INTENSITY("light.intensity", Unit.MULTIPLIER, Constraint.NONNEGATIVE, Property.INTENSITY),
    RADIUS("light.radius", Unit.WORLD_PIXELS, Constraint.RADIUS, null),
    FALLOFF("light.falloff", Unit.EXPONENT, Constraint.POSITIVE, null),
    HEIGHT("light.height", Unit.SOURCE_Z, Constraint.FINITE, Property.HEIGHT),
    QUALITY("light.shadowQuality", Unit.SHADOW_MODE, Constraint.SHADOW_QUALITY, Property.QUALITY),
    RESOLUTION("light.shadowResolution", Unit.PIXELS, Constraint.SHADOW_RESOLUTION, Property.RESOLUTION),
    OPENING("light.coneAngleDeg", Unit.FULL_ANGLE_DEGREES, Constraint.OPENING, null),
    INCLINATION("light.inclinationDeg", Unit.ELEVATION_DEGREES, Constraint.INCLINATION, Property.INCLINATION),
    SOFTNESS("light.softness", Unit.RATIO, Constraint.ZERO_TO_ONE, null);

    private final String id;
    private final Unit unit;
    private final Constraint constraint;
    private final Property lighting;

    LightProperty(String id, Unit unit, Constraint constraint, Property lighting) {
        this.id = id;
        this.unit = unit;
        this.constraint = constraint;
        this.lighting = lighting;
    }

    public String id() {
        return id;
    }

    public Class<Float> type() {
        return Float.class;
    }

    public Constraint constraint() {
        return constraint;
    }

    private Channel channel() {
        return switch (this) {
            case FALLOFF -> Channel.FALLOFF;
            case OPENING -> Channel.OPENING;
            case SOFTNESS -> Channel.SOFTNESS;
            default -> throw new IllegalStateException("Expected a shader parameter");
        };
    }

    static <T> Description<T> describe(World world, int id, Key<T> key) {
        var cone = world.getMapper(ConeLightComponent.class).getSafe(id, null);
        var point = world.getMapper(PointLightComponent.class).getSafe(id, null);
        if (key == ENABLED) {
            return new Description<>(key, key.type().cast(point != null ? point.enabled : cone.enabled),
                    Unit.SWITCH, Constraint.LIGHT_ACTIVATION, null);
        }
        if (key == COLOR) {
            var rgb = Rgb.read(world, id);
            int packed = channel(rgb.r()) << 16 | channel(rgb.g()) << 8 | channel(rgb.b());
            return new Description<>(key, key.type().cast(hex(packed)), Unit.LINEAR_RGB, Constraint.RGB, null);
        }
        if (key == Field.ROTATION && cone != null) {
            var transform = world.getMapper(TransformComponent.class).getSafe(id, null);
            if (transform != null) {
                return new Description<>(key, key.type().cast(rotationDegrees(transform)),
                        Unit.AZIMUTH_DEGREES, Constraint.FINITE, null);
            }
        }
        if (!(key instanceof LightProperty field)
                || cone == null && (field == OPENING || field == INCLINATION || field == SOFTNESS)) {
            return EntityPropertyService.unavailable(key, Reason.NOT_APPLICABLE);
        }
        float value;
        if (field == RADIUS) {
            value = point != null ? point.radius : cone.radius;
        } else if (field.lighting != null) {
            value = EditLightingCommand.read(world, id, field.lighting);
        } else {
            value = EditLightAppearanceCommand.read(world, id, field.channel());
        }
        return new Description<>(key, key.type().cast(value), field.unit, field.constraint, null);
    }

    public static float rotationDegrees(TransformComponent transform) {
        return transform.rotationRad * MathUtils.radiansToDegrees;
    }

    static float rotationRadians(float degrees) {
        return degrees * MathUtils.degreesToRadians;
    }

    private static int channel(float value) {
        return Math.round(MathUtils.clamp(value, 0f, 1f) * 255f);
    }

    public static String hex(int rgb) {
        return "#" + HexFormat.of().withUpperCase().toHexDigits(rgb, 6);
    }

    static Command command(World world, HistoryIdRegistry ids, int entity, Key<?> key, Object value) {
        if (key == COLOR) {
            int rgb = Integer.parseInt(((String) value).substring(1), 16);
            return new EditLightAppearanceCommand(world, ids, entity,
                    new Rgb((rgb >> 16) / 255f, (rgb >> 8 & 255) / 255f, (rgb & 255) / 255f));
        }
        float number = (Float) value;
        if (key == Field.ROTATION) {
            float radius = world.getMapper(ConeLightComponent.class).get(entity).radius;
            float rotation = world.getMapper(TransformComponent.class).get(entity).rotationRad;
            return new EditLightRadiusCommand(world, ids, entity, radius, radius, rotation,
                    rotationRadians(number));
        }
        if (key == RADIUS) {
            return new EditLightRadiusCommand(world, ids, entity, describe(world, entity, RADIUS).value(), number);
        }
        var field = (LightProperty) key;
        return field.lighting != null ? new EditLightingCommand(world, ids, entity, field.lighting, number)
                : new EditLightAppearanceCommand(world, ids, entity, field.channel(), number);
    }
}
