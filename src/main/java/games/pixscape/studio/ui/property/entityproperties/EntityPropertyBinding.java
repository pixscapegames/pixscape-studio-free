package games.pixscape.studio.ui.property.entityproperties;

import games.pixscape.studio.service.property.SpatialActorProperties;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.service.property.EntityPropertyService;
import games.pixscape.studio.service.property.EntityPropertyService.Target;
import games.pixscape.studio.service.property.EntityPropertyService.Key;
import games.pixscape.studio.ui.widget.FloatField;
import games.pixscape.studio.ui.widget.SimpleTextField;

import java.util.function.Supplier;

import static games.pixscape.studio.service.property.EntityPropertyService.NAME;

/** Each Inspector owns its binding, even when several panels share the document. */
final class EntityPropertyBinding {
    private final EntityPropertyService properties;
    private final SimpleTextField name;
    private int entityId = -1;
    private Target target;

    EntityPropertyBinding(EntityPropertyService properties, SimpleTextField name) {
        this.properties = properties;
        this.name = name;
        target = properties.target(-1);
        name.bind(() -> target.describe(NAME).value(), value -> target.write(NAME, value));
        EventFlow.i().subscribe(EventFlow.EntityNameChanged.class, event -> {
            if (event.entityId() == entityId) {
                name.refresh();
            }
        });
    }

    static FloatField floatField(EntityPropertiesContext ctx, Supplier<Target> source, Key<Float> key, int decimals) {
        var field = new FloatField(ctx.world, id -> source.get().describe(key).value(),
                id -> source.get() != null && source.get().matches(ctx.world, id) && source.get().describe(key).editable(),
                FloatField.finiteValidator(false), null) {
            @Override
            protected Float parse(String text) {
                // Leaving a rounded display untouched must not rewrite a more precise or historical value.
                if (getEntityId() >= 0 && source.get() != null) {
                    Float current = source.get().describe(key).value();
                    if (text.equals(formatValue(current))) {
                        return current;
                    }
                }
                return super.parse(text);
            }
        }.setDisplayDecimals(decimals);
        field.setApplier((id, value) -> {
            var target = source.get();
            target.write(key, target.describe(key).constraint().bounded(value));
        });
        return field;
    }

    static FloatField spatialField(EntityPropertiesContext ctx, Supplier<Target> source, Key<Float> key) {
        FloatField field = floatField(ctx, source, key, 2);
        field.setKeepInvalidInput(true);
        field.setValidator(FloatField.finiteValidator(SpatialActorProperties.positive(key.id())));
        field.addListener(event -> {
            if (event instanceof com.badlogic.gdx.scenes.scene2d.InputEvent input
                    && input.getType() == com.badlogic.gdx.scenes.scene2d.InputEvent.Type.keyDown
                    && input.getKeyCode() == com.badlogic.gdx.Input.Keys.ESCAPE) {
                field.refreshFromModel();
                event.stop();
                return true;
            }
            return false;
        });
        return field;
    }

    void bind(int id) {
        entityId = id;
        target = properties.target(id);
        name.setDisabled(!target.describe(NAME).editable());
        name.refresh();
    }

    Target target() {
        return target;
    }
}
