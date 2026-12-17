package games.pixscape.studio.service;

import com.artemis.World;
import com.badlogic.gdx.math.MathUtils;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.EditLightingCommand;
import games.pixscape.studio.history.commands.EditLightingCommand.Property;

/**
 * One transient light or sprite altitude preview followed by the existing history command.
 */
public final class LightValueGesture {
    private final World world;
    private final HistoryManager history;
    private int entity = -1;
    private long historyId;
    private Property property;
    private float before;
    private float pressX, pressY;
    private boolean fine;

    public LightValueGesture(World world, HistoryManager history) {
        this.world = world;
        this.history = history;
    }

    public void begin(int e, Property property, float screenX, float screenY, boolean fine) {
        cancel();
        if (!EditLightingCommand.canPreview(world, e, property)
                || property == Property.ALTITUDE && EditLightingCommand.read(world, e, property) <= 0f) {
            throw new IllegalArgumentException("Invalid lighting handle target");
        }
        entity = e;
        historyId = history.historyIds().ensureForEntity(e);
        this.property = property;
        before = EditLightingCommand.read(world, e, property);
        pressX = screenX;
        pressY = screenY;
        this.fine = fine;
    }

    public boolean active() {
        return entity >= 0;
    }

    public int entity() {
        return entity;
    }

    public Property property() {
        return property;
    }

    public float pressX() {
        return pressX;
    }

    public float pressY() {
        return pressY;
    }

    public void preview(float displacement) {
        if (!valid()) {
            cancel();
            return;
        }
        float value = before + displacement * (fine ? .1f : 1f);
        if (property == Property.INCLINATION) {
            value = MathUtils.clamp(value, ConeLightComponent.MIN_INCLINATION_DEG, ConeLightComponent.MAX_INCLINATION_DEG);
        }
        if (Float.isFinite(value)) {
            EditLightingCommand.previewLightValue(world, entity, property, value);
        }
    }

    public void commit() {
        if (!valid()) {
            cancel();
            return;
        }
        int e = entity;
        float after = EditLightingCommand.read(world, e, property);
        cancel();
        if (before != after) {
            history.execute(new EditLightingCommand(world, history.historyIds(), e, property, after));
        }
    }

    public void cancel() {
        if (valid()) {
            EditLightingCommand.previewLightValue(world, entity, property, before);
        }
        entity = -1;
    }

    public boolean valid() {
        return entity >= 0 && history.historyIds().entityOfHistoryId(historyId) == entity
                && EditLightingCommand.canPreview(world, entity, property);
    }
}
