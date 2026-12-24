package games.pixscape.studio.ui.widget;

import com.artemis.World;
import games.pixscape.studio.service.property.EntityPropertyService.Constraint;
import games.pixscape.studio.service.property.EntityPropertyService.Field;
import games.pixscape.studio.service.property.EntityPropertyService.Target;

import java.util.function.Supplier;

/** Formatting and binding only. The target is captured when the Inspector binds its selection. */
public final class TransformFieldFactory {
    private final World world;
    private final Supplier<Target> target;

    public TransformFieldFactory(World world, Supplier<Target> target) {
        this.world = world;
        this.target = target;
    }

    public FloatField field(Field key) {
        FloatField field = new FloatField(world, id -> target.get().describe(key).value(),
                id -> target.get().matches(world, id) && target.get().describe(key).applicable());
        field.setValidator(FloatField.finiteValidator(key.constraint() == Constraint.POSITIVE_UNIFORM));
        if (key == Field.SCALE || key == Field.SCALE_X || key == Field.SCALE_Y) {
            field.setDisplayDecimals(2);
        }
        field.setApplier((id, value) -> target.get().write(key, value));
        return field;
    }
}
