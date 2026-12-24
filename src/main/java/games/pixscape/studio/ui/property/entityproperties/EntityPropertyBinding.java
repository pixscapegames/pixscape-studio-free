package games.pixscape.studio.ui.property.entityproperties;

import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.service.property.EntityPropertyService;
import games.pixscape.studio.service.property.EntityPropertyService.Target;
import games.pixscape.studio.ui.widget.SimpleTextField;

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
