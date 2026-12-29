package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.document.*;
import org.junit.Test;

import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Locale;

import static org.junit.Assert.*;

public class HudDocumentCopiesTest {
    @Test
    public void everyWidgetAndMutableFieldSurvivesWithoutSharing() throws ReflectiveOperationException {
        var kinds = EnumSet.allOf(HudNodeKind.class);
        kinds.remove(HudNodeKind.GROUP);
        kinds.remove(HudNodeKind.STACK);
        for (var field : HudNode.class.getFields()) {
            kinds.removeIf(kind -> kind.name().replace("_", "").toLowerCase(Locale.ROOT)
                    .equals(field.getName().toLowerCase(Locale.ROOT)));
        }
        assertTrue("Missing widget payloads " + kinds, kinds.isEmpty());

        // Exercise all payloads simultaneously. This is a copy fixture, not a valid layout.
        var source = (HudDocumentV1) populated(HudDocumentV1.class, false);
        var codec = new HudDocumentCodec();
        String reference = codec.write(source);
        var copy = HudDocumentCopies.copy(source);
        assertEquals(reference, codec.write(copy));
        assertIndependent(source, copy);
        copy.root.dialog.resultButtons.clear();
        assertEquals(reference, codec.write(source));
        source.root.imageTextButton.imageCheckedOver.resourceName = "changed";
        assertEquals("resourceName", copy.root.imageTextButton.imageCheckedOver.resourceName);
    }

    @Test
    public void defaultsAndExplicitNullsRemainDistinct() throws ReflectiveOperationException {
        var source = new HudDocumentV1(new HudNode("root", HudNodeKind.TABLE));
        source.root.table = new HudTableLayout();
        var row = new HudTableRow();
        source.root.table.rows.add(row);
        var cell = new HudTableCell();
        row.cells.add(cell);
        assertIndependent(source, HudDocumentCopies.copy(source));
        cell.constraints = null;
        source.root.children = null;
        source.root.actor = null;
        assertIndependent(source, HudDocumentCopies.copy(source));
    }

    // Only the test walks the schema reflectively. Override constructor defaults to expose omissions.
    private static Object populated(Class<?> type, boolean insideNode) throws ReflectiveOperationException {
        if (type == HudNode.class && insideNode) {
            return new HudNode("nested", HudNodeKind.GROUP);
        }
        var instance = type.getConstructor().newInstance();
        for (var field : type.getFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            var valueType = field.getType();
            if (valueType == ArrayList.class) {
                var element = (Class<?>) ((ParameterizedType) field.getGenericType()).getActualTypeArguments()[0];
                var values = new ArrayList<>();
                values.add(element == String.class ? "first" : populated(element, true));
                values.add(null);
                field.set(instance, values);
            } else if (valueType == String.class) {
                field.set(instance, field.getName());
            } else if (valueType == boolean.class) {
                field.setBoolean(instance, !field.getBoolean(instance));
            } else if (valueType == int.class || valueType == Integer.class) {
                field.set(instance, 73);
            } else if (valueType == float.class || valueType == Float.class) {
                field.set(instance, 7.25f);
            } else if (valueType.isEnum()) {
                var options = valueType.getEnumConstants();
                field.set(instance, options[0] == field.get(instance) ? options[1] : options[0]);
            } else {
                field.set(instance, populated(valueType, insideNode || type == HudNode.class));
            }
        }
        return instance;
    }

    private static void assertIndependent(Object source, Object copy) throws IllegalAccessException {
        if (source == null || source instanceof String || source instanceof Enum<?>
                || source instanceof Integer || source instanceof Float || source instanceof Boolean) {
            assertEquals(source, copy);
            return;
        }
        assertNotNull(copy);
        assertEquals(source.getClass(), copy.getClass());
        assertNotSame(source, copy);
        if (source instanceof ArrayList<?> items) {
            var copied = (ArrayList<?>) copy;
            assertEquals(items.size(), copied.size());
            for (int i = 0; i < items.size(); i++) {
                assertIndependent(items.get(i), copied.get(i));
            }
            return;
        }
        for (var field : source.getClass().getFields()) {
            if (!Modifier.isStatic(field.getModifiers())) {
                assertIndependent(field.get(source), field.get(copy));
            }
        }
    }
}
