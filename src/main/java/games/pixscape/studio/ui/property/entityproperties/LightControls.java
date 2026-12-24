package games.pixscape.studio.ui.property.entityproperties;

import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.utils.ClickListener;
import com.badlogic.gdx.utils.Array;
import com.kotcrab.vis.ui.VisUI;
import com.kotcrab.vis.ui.widget.VisCheckBox;
import com.kotcrab.vis.ui.widget.VisImage;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisTextButton;
import com.kotcrab.vis.ui.widget.color.ColorPicker;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.service.property.EntityPropertyService.Field;
import games.pixscape.studio.service.property.EntityPropertyService.Key;
import games.pixscape.studio.service.property.EntityPropertyService.Target;
import java.util.function.Supplier;
import games.pixscape.studio.service.property.LightProperty;
import games.pixscape.studio.ui.StudioColorPickerFactory;
import games.pixscape.studio.ui.widget.CollapsibleVisTable;
import games.pixscape.studio.ui.widget.FloatField;
import games.pixscape.studio.ui.widget.UiBinders;

import static games.pixscape.studio.service.property.EntityPropertyService.COLOR;
import static games.pixscape.studio.service.property.EntityPropertyService.ENABLED;
import static games.pixscape.studio.service.property.EntityPropertyService.VISIBLE;

/** One binding for both light inspectors. Refreshes never commit the displayed values. */
final class LightControls {
    final CollapsibleVisTable block = new CollapsibleVisTable(true);
    private final EntityPropertiesContext ctx;
    private final EntityPropertyBinding properties;
    final VisCheckBox visible = new VisCheckBox("Visible");
    private final VisCheckBox enabled = new VisCheckBox("Enabled");
    private final UiBinders.CheckBoxBinder visibility;
    private final UiBinders.CheckBoxBinder activation;
    private final Array<FloatField> fields = new Array<>();
    private final LightingPanel lighting;
    private final ColorPicker picker;
    private final UiBinders.ColorPickerBinder color;
    private int entity = -1;

    LightControls(EntityPropertiesContext ctx, EntityPropertyBinding properties, boolean cone) {
        this.ctx = ctx;
        this.properties = properties;
        visibility = checkbox(visible, VISIBLE);
        activation = checkbox(enabled, ENABLED);
        var table = block.content();
        table.left().top();
        table.defaults().left().pad(1);
        table.add(enabled).left().colspan(2).padBottom(10).row();
        field("X:", Field.X, 3);
        field("Y:", Field.Y, 3);

        var image = new VisImage(VisUI.getSkin().getDrawable("white"));
        var button = new VisTextButton("");
        button.setName("light-color");
        button.setColor(Color.WHITE);
        button.add(image).width(50).height(25);
        picker = StudioColorPickerFactory.create(cone ? "Cone light color" : "Point light color");
        picker.setAllowAlphaEdit(false);
        color = new UiBinders.ColorPickerBinder(ctx.world, picker, id -> applicable(id, COLOR),
                id -> Integer.parseInt(properties.target().describe(COLOR).value().substring(1), 16) << 8 | 255,
                (id, before, after) -> properties.target().write(COLOR, LightProperty.hex(after >>> 8)), image::setColor);
        button.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                if (block.getStage() != null && applicable(entity, COLOR)) {
                    color.refresh();
                    block.getStage().addActor(picker.fadeIn());
                }
            }
        });
        table.add(new VisLabel("Color:")).width(120);
        table.add(button).width(120).left().row();

        field("Intensity:", LightProperty.INTENSITY, 3);
        field("Radius (min 1):", LightProperty.RADIUS, 3);
        if (cone) {
            field("Angle (deg):", LightProperty.OPENING, 2);
            field("Rotation (deg):", Field.ROTATION, 2);
            field("Inclination (deg):", LightProperty.INCLINATION, 2);
            field("Softness:", LightProperty.SOFTNESS, 3);
        }
        field("Falloff (> 0):", LightProperty.FALLOFF, 3);
        lighting = new LightingPanel(ctx, true);
        table.add(lighting).colspan(2).padTop(10).left().row();
        EventFlow.i().subscribe(EventFlow.EntityChanged.class, event -> {
            if (event.entityId() == entity && properties.target().matches(ctx.world, entity)) {
                visibility.refresh();
                activation.refresh();
                color.refresh();
                for (FloatField field : fields) {
                    field.refreshFromModel();
                }
                lighting.setEntityId(entity);
            }
        });
    }

    private boolean applicable(int id, Key<?> key) {
        return properties.target().matches(ctx.world, id) && properties.target().describe(key).editable();
    }

    private UiBinders.CheckBoxBinder checkbox(VisCheckBox box, Key<Boolean> key) {
        box.setName(key == VISIBLE ? "light-visible" : "light-enabled");
        return new UiBinders.CheckBoxBinder(ctx.world, box, id -> applicable(id, key),
                id -> properties.target().describe(key).value(), (id, value) -> {
                    try {
                        properties.target().requestActivation(key, value);
                    } catch (games.pixscape.runtime.render.lighting.LightingAdmissionException refusal) {
                        if (block.getStage() != null) {
                            games.pixscape.studio.ui.modal.Dialogs.showOKDialog(block.getStage(), "Lighting", refusal.getMessage());
                        }
                    } finally {
                        visibility.refresh();
                        activation.refresh();
                    }
                });
    }

    private void field(String label, Key<Float> key, int decimals) {
        var field = sourceField(ctx, properties::target, key, decimals);
        field.setName(key == LightProperty.INCLINATION ? "light-inclination" : key.id().replace('.', '-'));
        fields.add(field);
        block.content().add(new VisLabel(label)).width(120);
        block.content().add(field).width(120).left().row();
    }

    static FloatField sourceField(EntityPropertiesContext ctx, Supplier<Target> source, Key<Float> key, int decimals) {
        var field = new FloatField(ctx.world, id -> source.get().describe(key).value(),
                id -> source.get() != null && source.get().matches(ctx.world, id) && source.get().describe(key).editable()) {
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

    void bind(int id) {
        entity = id;
        visibility.setEntityId(id);
        activation.setEntityId(id);
        color.setEntityId(id);
        for (FloatField field : fields) {
            field.setEntityId(id);
        }
        lighting.setEntityId(id);
    }

    void dispose() {
        picker.remove();
        picker.dispose();
    }
}
