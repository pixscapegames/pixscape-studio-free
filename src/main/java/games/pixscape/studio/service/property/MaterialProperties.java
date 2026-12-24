package games.pixscape.studio.service.property;

import com.artemis.World;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.RenderMaterialComponent;
import games.pixscape.runtime.component.TintComponent;
import games.pixscape.runtime.render.BlendMode;
import games.pixscape.runtime.render.ShaderMode;
import games.pixscape.runtime.render.ShaderOrigin;
import games.pixscape.runtime.render.ShaderRole;
import games.pixscape.runtime.service.ShaderRegistry;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.commands.ChangeBlendModeCommand;
import games.pixscape.studio.history.commands.ChangeParticleFlagsCommand;
import games.pixscape.studio.history.commands.ChangeShaderCommand;
import games.pixscape.studio.history.commands.ChangeTintCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.service.property.EntityPropertyService.*;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

public final class MaterialProperties {
    public static final Key<String> TINT = new Scalar<>("material.tint", String.class);
    public static final Key<String> BLEND = new Scalar<>("material.blendMode", String.class);
    public static final Key<String> SHADER = new Scalar<>("material.shader", String.class);
    public static final Key<Boolean> IGNORE_AMBIENT = new Scalar<>("particle.ignoreAmbientLighting", Boolean.class);

    private MaterialProperties() {
    }

    public static boolean applicable(EntityKind kind, boolean hasMaterial) {
        return kind != EntityKind.PARTICLE && hasMaterial;
    }

    public static String rgba(int packed) {
        return "#" + HexFormat.of().withUpperCase().toHexDigits(packed);
    }

    static <T> Description<T> describe(World world, int id, Key<T> key) {
        var emitter = world.getMapper(ParticleEmitterComponent.class).getSafe(id, null);
        if (key == IGNORE_AMBIENT && emitter != null) {
            return new Description<>(key, key.type().cast(emitter.ignoreAmbientLighting), Unit.SWITCH, Constraint.NONE, null);
        }
        var meta = world.getMapper(EntityMetaComponent.class).getSafe(id, null);
        var material = world.getMapper(RenderMaterialComponent.class).getSafe(id, null);
        if (emitter != null || !applicable(meta == null ? EntityKind.UNKNOWN : meta.kind, material != null)) {
            return EntityPropertyService.unavailable(key, Reason.NOT_APPLICABLE);
        }
        if (key == TINT) {
            var tint = world.getMapper(TintComponent.class).getSafe(id, null);
            if (tint != null) {
                return new Description<>(key, key.type().cast(rgba(tint.rgba)), Unit.RGBA8888, Constraint.RGBA, null);
            }
        } else if (key == BLEND) {
            var mode = BlendMode.fromId(material.blendModeId);
            if (mode.id == material.blendModeId) {
                return new Description<>(key, key.type().cast(mode.name()), Unit.BLEND_MODE, Constraint.BLEND, null);
            }
        } else if (key == SHADER) {
            String name = ShaderRegistry.getName(material.shaderIdx);
            if (materialShader(name)) {
                return new Description<>(key, key.type().cast(name), Unit.SHADER_NAME, Constraint.MATERIAL_SHADER, null);
            }
        }
        return EntityPropertyService.unavailable(key, Reason.NOT_APPLICABLE);
    }

    private static boolean materialShader(String name) {
        if (name == null || name.isBlank() || name.contains("/") || name.contains("\\") || name.contains(":")) {
            return false;
        }
        int index = ShaderRegistry.indexOf(name);
        return index >= 0 && ShaderRegistry.getMode(index) == ShaderMode.TEXTURE_ARRAY
                && ShaderRegistry.getRole(index) == ShaderRole.MATERIAL;
    }

    static List<Choice> choices(World world, SceneMeta scene, int entity, Key<?> key) {
        var choices = new ArrayList<Choice>();
        if (key == BLEND) {
            for (var mode : ChangeBlendModeCommand.choices(world, scene, entity)) {
                choices.add(new Choice(mode.name(), mode.name(), false));
            }
        } else if (key == SHADER) {
            for (var name : ShaderRegistry.getMaterialNamesForMode(ShaderMode.TEXTURE_ARRAY, true)) {
                if (materialShader(name)) {
                    choices.add(new Choice(name, name, ShaderRegistry.getOrigin(name) == ShaderOrigin.EXAMPLE));
                }
            }
        }
        return List.copyOf(choices);
    }

    static Command command(World world, SceneMeta scene, HistoryIdRegistry ids, int entity, Key<?> key, Object value) {
        if (key == TINT) {
            return new ChangeTintCommand(world, ids, entity, Integer.parseUnsignedInt(((String) value).substring(1), 16));
        }
        if (key == SHADER) {
            String name = (String) value;
            return materialShader(name) ? new ChangeShaderCommand(world, ids, entity, ShaderRegistry.indexOf(name)) : null;
        }
        if (key == BLEND) {
            BlendMode mode;
            try {
                mode = BlendMode.valueOf((String) value);
            } catch (IllegalArgumentException unknown) {
                return null;
            }
            return new ChangeBlendModeCommand(world, scene, ids, entity, mode);
        }
        if (key == IGNORE_AMBIENT) {
            var emitter = world.getMapper(ParticleEmitterComponent.class).get(entity);
            var before = ChangeParticleFlagsCommand.Snapshot.of(emitter);
            var after = ChangeParticleFlagsCommand.Snapshot.of(emitter);
            after.ignoreAmbientLighting = (Boolean) value;
            var command = new ChangeParticleFlagsCommand(world, ids);
            command.addEntry(ids.ensureForEntity(entity), before, after);
            return command;
        }
        throw new IllegalArgumentException("Expected a material or particle property");
    }
}
