package games.pixscape.studio.ui.property.entityproperties.physics;

import com.artemis.World;
import games.pixscape.studio.ui.widget.FloatField;

import java.util.function.IntFunction;
import java.util.function.IntPredicate;

/** An unchanged rounded display must not overwrite full precision on focus loss. */
final class JointFloatField extends FloatField {
    private final IntFunction<Float> read;

    JointFloatField(World world, IntFunction<Float> read, IntPredicate valid) {
        super(world, read, valid);
        this.read = read;
    }

    @Override
    protected Float parse(String text) {
        if (read != null && getEntityId() >= 0 && formatValue(read.apply(getEntityId())).equals(text)) {
            return null;
        }
        return super.parse(text);
    }
}
