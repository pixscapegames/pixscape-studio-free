package games.pixscape.studio.automation;

import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.property.AnimationProperties;
import games.pixscape.studio.service.property.MaterialProperties;
import games.pixscape.studio.service.property.EntityPropertyService;
import games.pixscape.studio.service.property.EntityPropertyService.Field;
import games.pixscape.studio.service.property.EntityPropertyService.Key;
import games.pixscape.studio.service.property.EntityPropertyService.Target;
import games.pixscape.studio.service.property.LightProperty;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static games.pixscape.studio.automation.StudioAutomation.require;

/** Explicit remote permissions. A new Inspector key is private until admitted here. */
public final class SceneProperties {
    public static final List<Key<?>> ALLOWED = List.of(EntityPropertyService.NAME, EntityPropertyService.VISIBLE,
            Field.X, Field.Y, Field.ROTATION, Field.SCALE_X, Field.SCALE_Y, Field.SCALE,
            Field.ORIGIN_X, Field.ORIGIN_Y, Field.WIDTH, Field.HEIGHT, EntityPropertyService.ENABLED,
            EntityPropertyService.COLOR, LightProperty.INTENSITY, LightProperty.RADIUS, LightProperty.FALLOFF,
            LightProperty.HEIGHT, LightProperty.QUALITY, LightProperty.RESOLUTION, LightProperty.OPENING,
            LightProperty.INCLINATION, LightProperty.SOFTNESS,
            AnimationProperties.ASSET, AnimationProperties.CLIP, AnimationProperties.FPS, AnimationProperties.LOOP,
            AnimationProperties.PLAYING, AnimationProperties.SUPPORT_X, AnimationProperties.SUPPORT_Y,
            AnimationProperties.WIDTH, AnimationProperties.HEIGHT, MaterialProperties.TINT, MaterialProperties.BLEND,
            MaterialProperties.SHADER, MaterialProperties.IGNORE_AMBIENT);
    private static final Map<String, Key<?>> BY_ID = ALLOWED.stream()
            .collect(Collectors.toUnmodifiableMap(Key::id, Function.identity()));

    private final SceneReferences animations = new SceneReferences();

    void clear() {
        animations.clear();
    }

    private Object external(Key<?> key, Object value) {
        return key == AnimationProperties.ASSET ? animations.issue((Integer) value) : value;
    }

    public static String type(Key<?> key) {
        if (key.type() == Float.class) {
            return "number";
        }
        if (key.type() == Boolean.class) {
            return "boolean";
        }
        if (key == AnimationProperties.ASSET || key.type() == String.class) {
            return "string";
        }
        throw new IllegalArgumentException("Unsupported property type");
    }

    static int writableLayer(SceneEditorContext context, int id) {
        int layer = context.layerService().getEffectiveLayerEntity(id);
        String reason = layerRestriction(context, layer);
        if (reason != null) {
            throw new Failure(reason);
        }
        return layer;
    }

    private static String layerRestriction(SceneEditorContext context, int layer) {
        if (SceneReferences.stable(context, layer) <= 0 || !context.layerService().isLayerEntity(layer)) {
            return "INCOMPATIBLE_LAYER";
        }
        var meta = context.world().getMapper(LayerMetaComponent.class).getSafe(layer, null);
        return meta != null && meta.locked ? "LAYER_LOCKED" : null;
    }

    List<Map<String, Object>> describe(SceneEditorContext context, int id) {
        var target = context.entityProperties().target(id);
        var rows = new ArrayList<Map<String, Object>>();
        String restriction = layerRestriction(context, context.layerService().getEffectiveLayerEntity(id));
        for (var key : ALLOWED) {
            var description = target.describe(key);
            if (!description.applicable()) {
                continue;
            }
            var row = new LinkedHashMap<String, Object>();
            row.put("key", key.id());
            row.put("type", type(key));
            row.put("value", external(key, description.value()));
            if (key == AnimationProperties.ASSET || key == AnimationProperties.CLIP
                    || key == MaterialProperties.SHADER || key == MaterialProperties.BLEND) {
                var choices = new ArrayList<Map<String, Object>>();
                for (var choice : target.choices(key)) {
                    choices.add(Map.of("value", external(key, choice.value()), "label", key == AnimationProperties.ASSET ? SceneInspection.label(choice.label()) : choice.label(),
                            "example", choice.example()));
                }
                row.put("choices", List.copyOf(choices));
            }
            row.put("unit", description.unit().name());
            row.put("constraint", description.constraint().name());
            if (description.constraint().domain != null) {
                row.put("domain", description.constraint().domain);
            }
            String reason = description.editable() ? restriction : description.reason().name();
            row.put("editable", reason == null);
            if (reason == null) {
                row.put("group", key.group());
            } else {
                row.put("reason", reason);
            }
            rows.add(Map.copyOf(row));
        }
        return List.copyOf(rows);
    }

    Map<Key<?>, Object> decode(Map<?, ?> properties) {
        require(properties != null && !properties.isEmpty(), "EMPTY_PROPERTIES");
        var decoded = new LinkedHashMap<Key<?>, Object>();
        for (var entry : properties.entrySet()) {
            String name = String.valueOf(entry.getKey());
            Key<?> key = BY_ID.get(name);
            if (key == null) {
                throw new Failure("UNKNOWN_PROPERTY", name);
            }
            Object value = entry.getValue();
            if (key == AnimationProperties.ASSET) {
                if (!(value instanceof String ref)) {
                    throw new Failure("INVALID_TYPE", name);
                }
                value = animations.resolveKey(ref);
            } else if (key.type() == Float.class && value instanceof Number number) {
                value = number.floatValue();
            }
            if (!key.type().isInstance(value)) {
                throw new Failure("INVALID_TYPE", name);
            }
            decoded.put(key, value);
        }
        return decoded;
    }

    Map<String, Object> values(Target target, Iterable<Key<?>> keys) {
        var result = new LinkedHashMap<String, Object>();
        for (var key : keys) {
            var description = target.describe(key);
            if (!description.editable()) {
                throw new Failure(description.reason().name(), key.id());
            }
            result.put(key.id(), external(key, description.value()));
        }
        return Map.copyOf(result);
    }
}
