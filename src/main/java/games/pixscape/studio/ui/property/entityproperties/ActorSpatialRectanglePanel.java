package games.pixscape.studio.ui.property.entityproperties;

import games.pixscape.studio.service.property.EntityPropertyService;
import games.pixscape.studio.service.property.SpatialActorProperties;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisTable;
import games.pixscape.studio.ui.config.CommonLayout;
import games.pixscape.studio.ui.widget.FloatField;

/**
 * Selected-visual controls use the same field widths and indentation as the Footprint group.
 */
final class ActorSpatialRectanglePanel {
    private final EntityPropertiesContext ctx;
    private final FloatField[] fields = new FloatField[6];
    private final float[] displayed = new float[6];
    private int entity = -1;
    private EntityPropertyService.Target target;

    ActorSpatialRectanglePanel(EntityPropertiesContext ctx, VisTable table) {
        this.ctx = ctx;
        SpatialActorPanel.addGroupTitle(table, "Occlusion rectangle", "Selected image / local pixels");
        String[] names = {"Width (px):", "Height (px):", "X (px):", "Y (px):", "X (px):", "Y (px):"};
        for (int i = 0; i < fields.length; i++) {
            if (i == 4) {
                SpatialActorPanel.addGroupTitle(table, "Shadow pivot", "Selected representation / footprint owner origin (projected px)");
            }
            FloatField field = EntityPropertyBinding.spatialField(ctx, () -> target, EntityPropertyService.VISUAL.get(i));
            field.setName("actor-spatial-rectangle-" + i);
            fields[i] = field;
            table.add(new VisLabel(names[i])).width(CommonLayout.LABEL_WIDTH).padLeft(CommonLayout.PAD_LEFT_SUBMENU)
                    .expandX().left().padBottom(i == 3 ? 15 : 1);
            table.add(field).width(CommonLayout.FIELD_WIDTH).padBottom(i == 3 ? 15 : 1).row();
        }
    }

    void refresh(int e, EntityPropertyService.Target bound) {
        entity = e;
        target = bound;
        var size = e < 0 ? null : ctx.mDimensions.getSafe(e, null);
        var visual = e < 0 ? null : SpatialActorProperties.visual(ctx.world, e);
        for (int i = 0; i < fields.length; i++) {
            fields[i].setEntityId(e);
            displayed[i] = visual == null ? 0 : SpatialActorProperties.pixels(visual, size, EntityPropertyService.VISUAL.get(i).id());
        }
    }

    void refreshCurrentRepresentation() {
        if (entity < 0 || !ctx.world.getEntityManager().isActive(entity)) {
            return;
        }
        var size = ctx.mDimensions.getSafe(entity, null);
        // Read one borrowed rectangle for all fields, including during a canvas preview.
        var visual = SpatialActorProperties.visual(ctx.world, entity);
        if (visual == null) {
            return;
        }
        for (int i = 0; i < fields.length; i++) {
            float value = SpatialActorProperties.pixels(visual, size, EntityPropertyService.VISUAL.get(i).id());
            if (!fields[i].hasKeyboardFocus() && Float.compare(displayed[i], value) != 0) {
                fields[i].refreshFromModel();
                displayed[i] = value;
            }
        }
    }
}
