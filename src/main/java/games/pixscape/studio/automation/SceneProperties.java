package games.pixscape.studio.automation;

import games.pixscape.studio.service.property.SpatialActorProperties;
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
    public static final List<Key<?>> ALLOWED = java.util.stream.Stream.<Key<?>>concat(
            List.<Key<?>>of(EntityPropertyService.NAME, EntityPropertyService.VISIBLE,
            Field.X, Field.Y, Field.ROTATION, Field.SCALE_X, Field.SCALE_Y, Field.SCALE,
            Field.ORIGIN_X, Field.ORIGIN_Y, Field.WIDTH, Field.HEIGHT, EntityPropertyService.ENABLED,
            EntityPropertyService.COLOR, LightProperty.INTENSITY, LightProperty.RADIUS, LightProperty.FALLOFF,
            LightProperty.HEIGHT, LightProperty.QUALITY, LightProperty.RESOLUTION, LightProperty.OPENING,
            LightProperty.INCLINATION, LightProperty.SOFTNESS,
            AnimationProperties.ASSET, AnimationProperties.CLIP, AnimationProperties.FPS, AnimationProperties.LOOP,
            AnimationProperties.PLAYING, AnimationProperties.SUPPORT_X, AnimationProperties.SUPPORT_Y,
            AnimationProperties.WIDTH, AnimationProperties.HEIGHT, MaterialProperties.TINT, MaterialProperties.BLEND,
            MaterialProperties.SHADER, MaterialProperties.IGNORE_AMBIENT).stream(),
            java.util.stream.Stream.concat(EntityPropertyService.FOOTPRINT.stream(), EntityPropertyService.VISUAL.stream())).toList();
    private static final Map<String, Key<?>> BY_ID = ALLOWED.stream()
            .collect(Collectors.toUnmodifiableMap(Key::id, Function.identity()));

    private final SceneReferences animations = new SceneReferences();

    private final Map<String, SpatialBinding> bindings = new java.util.HashMap<>();

    void forget(String ref) {
        bindings.remove(ref);
    }

    void clear() {
        animations.clear();
        bindings.clear();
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

    static String layerRestriction(SceneEditorContext context, int layer) {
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
                    choices.add(Map.of("value", external(key, choice.value()), "label", key == AnimationProperties.ASSET ? DisplayLabel.label(choice.label()) : choice.label(),
                            "example", choice.example()));
                }
                row.put("choices", List.copyOf(choices));
            }
            row.put("unit", description.unit().name());
            row.put("constraint", description.constraint().name());
            if (description.constraint().domain != null) {
                row.put("domain", description.constraint().domain);
            }
            String reason = description.editable() || restriction != null && EntityPropertyService.spatial(key)
                    ? restriction : description.reason().name();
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

    Map<String, Object> spatial(SceneEditorContext context, SceneInspection inspection, int id, String ref) {
        var source = context.entityProperties().target(id).spatialIdentity();
        if (source == null) {
            forget(ref);
            return null;
        }
        int layer = SceneReferences.stable(context, context.layerService().getEffectiveLayerEntity(id));
        var binding = bindings.get(ref);
        if (binding == null || !binding.matches(source, layer)) {
            binding = new SpatialBinding(StudioAutomation.reference(), source, layer);
            bindings.put(ref, binding);
        }
        var result = new LinkedHashMap<String, Object>();
        int owner = context.identityRegistry().findByStableId(source.ownerStable());
        inspection.reference(result, "ownerRef", owner);
        result.put("inherited", owner != id);
        result.put("binding", binding.token());
        result.put("provenance", SpatialActorProperties.visual(context.world(), id) == null
                ? "unavailable" : source.exact() ? "exact" : "reference");
        if (source.clip() != null) {
            result.put("clip", DisplayLabel.label(source.clip()));
        }
        return Map.copyOf(result);
    }

    SpatialActorProperties checkBinding(String ref, String token, Target target, int layerStable) {
        var bound = bindings.get(ref);
        require(token != null, "SPATIAL_BINDING_REQUIRED");
        require(bound != null && bound.token().equals(token)
                && bound.matches(target.spatialIdentity(), layerStable), "STALE_SPATIAL");
        return bound.source();
    }

    Map<Key<?>, Object> decode(Map<?, ?> properties) {
        return decode(properties, false);
    }

    Map<Key<?>, Object> decode(Map<?, ?> properties, boolean allowSpatial) {
        require(properties != null && !properties.isEmpty(), "EMPTY_PROPERTIES");
        var decoded = new LinkedHashMap<Key<?>, Object>();
        for (var entry : properties.entrySet()) {
            String name = String.valueOf(entry.getKey());
            Key<?> key = BY_ID.get(name);
            if (key == null || !allowSpatial && EntityPropertyService.spatial(key)) {
                throw new Failure("UNKNOWN_PROPERTY", name);
            }
            Object value = entry.getValue();
            if (key == AnimationProperties.ASSET) {
                if (!(value instanceof String ref)) {
                    throw new Failure("INVALID_TYPE", name);
                }
                value = animations.resolveKey(ref);
            } else if (key.type() == Float.class && value instanceof Number number) {
                float converted = number.floatValue();
                if (EntityPropertyService.spatial(key) && (!Float.isFinite(converted)
                        || converted == 0 && number.doubleValue() != 0)) {
                    throw new Failure("INVALID_VALUE", name);
                }
                value = converted;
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
