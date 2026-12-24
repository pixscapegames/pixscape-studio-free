package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.badlogic.gdx.math.MathUtils;
import games.pixscape.runtime.component.ShaderFloatParam;
import games.pixscape.runtime.component.ShaderParamsComponent;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;

/** Keep the authored light and its optional procedural shader override in one history entry. */
public final class EditLightAppearanceCommand implements Command, PreExecutionNoopCommand {
    public enum Channel {
        COLOR(null), FALLOFF("u_falloff"), OPENING("u_coneCos"), SOFTNESS("u_softness");

        private final String uniform;

        Channel(String uniform) {
            this.uniform = uniform;
        }
    }

    public record Rgb(float r, float g, float b) {
        public static Rgb read(World world, int id) {
            var point = world.getMapper(PointLightComponent.class).getSafe(id, null);
            if (point != null) {
                return new Rgb(point.r, point.g, point.b);
            }
            var cone = world.getMapper(ConeLightComponent.class).get(id);
            return new Rgb(cone.r, cone.g, cone.b);
        }
    }

    private final World world;
    private final HistoryIdRegistry ids;
    private final long historyId;
    private final Channel channel;
    private final Rgb beforeColor, afterColor;
    private final float before, after;
    private final Float previousUniform;
    private final boolean hadArray;
    private final int tag = EventFlow.tag(this);

    public EditLightAppearanceCommand(World world, HistoryIdRegistry ids, int entity, Rgb color) {
        this(world, ids, entity, Channel.COLOR, 0, color);
    }

    public EditLightAppearanceCommand(World world, HistoryIdRegistry ids, int entity, Channel channel, float value) {
        this(world, ids, entity, channel, value, null);
    }

    private EditLightAppearanceCommand(World world, HistoryIdRegistry ids, int entity, Channel channel,
                                       float value, Rgb color) {
        this.world = world;
        this.ids = ids;
        this.channel = channel;
        beforeColor = channel == Channel.COLOR ? Rgb.read(world, entity) : null;
        afterColor = color;
        before = channel == Channel.COLOR ? 0 : read(world, entity, channel);
        after = value;
        var params = world.getMapper(ShaderParamsComponent.class).getSafe(entity, null);
        hadArray = params != null && params.floats != null;
        int index = indexOf(params);
        previousUniform = index < 0 ? null : params.floats.get(index).value;
        historyId = isNoop() ? -1 : ids.ensureForEntity(entity);
    }

    public static float read(World world, int id, Channel channel) {
        var cone = world.getMapper(ConeLightComponent.class).getSafe(id, null);
        return switch (channel) {
            case FALLOFF -> cone != null ? cone.falloff : world.getMapper(PointLightComponent.class).get(id).falloff;
            case OPENING -> cone.coneAngleDeg;
            case SOFTNESS -> cone.softness;
            case COLOR -> throw new IllegalArgumentException("Expected a numeric light parameter");
        };
    }

    @Override
    public String label() {
        return "Edit light " + channel.name().toLowerCase(java.util.Locale.ROOT);
    }

    @Override
    public boolean isNoop() {
        return channel == Channel.COLOR ? beforeColor.equals(afterColor) : before == after;
    }

    @Override
    public void redo() {
        apply(after, afterColor, false);
    }

    @Override
    public void undo() {
        apply(before, beforeColor, true);
    }

    private void apply(float value, Rgb color, boolean undo) {
        int id = ids.entityOfHistoryId(historyId);
        if (id < 0 || !world.getEntityManager().isActive(id) || ids.historyIdOfEntity(id) != historyId) {
            return;
        }
        var point = world.getMapper(PointLightComponent.class).getSafe(id, null);
        var cone = world.getMapper(ConeLightComponent.class).getSafe(id, null);
        if (point == null && cone == null) {
            return;
        }
        switch (channel) {
            case COLOR -> {
                if (point != null) {
                    point.r = color.r;
                    point.g = color.g;
                    point.b = color.b;
                } else {
                    cone.r = color.r;
                    cone.g = color.g;
                    cone.b = color.b;
                }
            }
            case FALLOFF -> {
                if (point != null) {
                    point.falloff = value;
                } else {
                    cone.falloff = value;
                }
            }
            case OPENING -> cone.coneAngleDeg = value;
            case SOFTNESS -> cone.softness = value;
        }
        if (channel.uniform != null) {
            float uniform = channel == Channel.OPENING ? MathUtils.cosDeg(value * .5f) : value;
            updateUniform(world.getMapper(ShaderParamsComponent.class).getSafe(id, null), undo, uniform);
        }
        var dirty = world.getSystem(DirtyTrackerSystem.class);
        if (dirty != null) {
            dirty.color(id);
        }
        EditLightingCommand.changed(world, id, tag);
    }

    private int indexOf(ShaderParamsComponent params) {
        if (params != null && params.floats != null && channel.uniform != null) {
            for (int i = 0; i < params.floats.size; i++) {
                var param = params.floats.get(i);
                if (param != null && channel.uniform.equals(param.name)) {
                    return i;
                }
            }
        }
        return -1;
    }

    private void updateUniform(ShaderParamsComponent params, boolean undo, float value) {
        if (params == null) {
            return;
        }
        int index = indexOf(params);
        if (undo && previousUniform == null) {
            if (index >= 0) {
                params.floats.removeIndex(index);
            }
            if (!hadArray && params.floats != null && params.floats.size == 0) {
                params.floats = null;
            }
            return;
        }
        float restored = undo ? previousUniform : value;
        if (index >= 0) {
            params.floats.get(index).value = restored;
        } else {
            if (params.floats == null) {
                params.floats = ShaderParamsComponent.newShaderFloatArray();
            }
            params.floats.add(new ShaderFloatParam(channel.uniform, restored));
        }
    }
}
