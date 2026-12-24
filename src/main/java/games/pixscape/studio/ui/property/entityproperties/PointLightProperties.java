package games.pixscape.studio.ui.property.entityproperties;

import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.utils.Array;
import com.kotcrab.vis.ui.widget.*;
import games.pixscape.runtime.component.*;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.helper.MetaTagsHelper;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.ui.config.CommonLayout;
import games.pixscape.studio.ui.widget.SimpleTextField;

import java.util.List;

public final class PointLightProperties extends VisTable {

    private final VisLabel entityIdValueLabel = new VisLabel();
    private final VisLabel typeLabelValue = new VisLabel();
    private final VisImage icon = new VisImage();

    private final VisLabel zIndexValueLabel = new VisLabel();
    private final VisLabel layerValueLabel = new VisLabel();
    private final VisLabel tagsLabel = new VisLabel("");
    private final CustomPropertiesEditorRow customPropertiesRow;

    private final EntityPropertyBinding properties;
    private final SimpleTextField entityName = new SimpleTextField();
    private final VisTextButton editTagsBtn;

    private final LightControls controls;
    private final EntityPropertiesContext ctx;

    private int currentEntityId = -1;

    public PointLightProperties(EntityPropertiesContext ctx) {
        super(true);
        this.ctx = ctx;
        properties = new EntityPropertyBinding(ctx.document.entityProperties(), entityName);
        controls = new LightControls(ctx, properties, false);
        editTagsBtn = new VisTextButton("Edit tags…");
        editTagsBtn.setColor(CommonLayout.BUTTON_COLOR);
        editTagsBtn.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                openEditTagsDialog();
            }
        });
        customPropertiesRow = new CustomPropertiesEditorRow(ctx.world, ctx.history, ctx.sourceTag, ctx.markCurrentSceneSaveRequired);

        defaults().left().top().pad(5);
        add(buildCommonHeader()).growX().left().row();
        add(controls.block).growX().left().row();
    }

    private VisTable buildCommonHeader() {
        VisTable header = new VisTable(true);
        header.left().top();
        header.defaults().left().pad(1);

        VisTable type = new VisTable(true);
        type.add(typeLabelValue).padRight(10);
        type.add(icon);
        header.add(type)
                .colspan(3)
                .center()
                .padBottom(CommonLayout.PROPERTY_SECTION_TITLE_BOTTOM_PAD)
                .growX()
                .row();

        header.add(new VisLabel("Internal ID:")).left();
        header.add(entityIdValueLabel).colspan(2).left().row();

        header.add(new VisLabel("Name:")).left();
        header.add(entityName).colspan(2).width(200).left().row();

        header.add(new VisLabel("Tags:")).left();
        header.add(tagsLabel).left().width(100).growX();
        header.add(editTagsBtn).right().row();

        header.add(new VisLabel("Properties:")).left();
        header.add(customPropertiesRow).colspan(2).growX().left().row();

        header.add(new VisLabel("Layer:")).left();
        new Tooltip.Builder("Members inherit the layer of their top-level Game Object.")
                .target(layerValueLabel).build();
        header.add(layerValueLabel).colspan(2).left().row();

        header.add(new VisLabel("Zindex:")).left();
        header.add(zIndexValueLabel).colspan(2).left().row();

        header.add(controls.visible).colspan(3).left().padTop(6).row();

        header.pack();
        return header;
    }

    public void refreshLayerInfo() {
        if (currentEntityId < 0 || !ctx.world.getEntityManager().isActive(currentEntityId)) return;
        layerValueLabel.setText(ctx.layerService.describeEffectiveLayer(currentEntityId));
    }

    public void setEntityId(int entityId) {
        if (entityId < 0 || !ctx.world.getEntityManager().isActive(entityId)) return;

        currentEntityId = entityId;

        PixscapeIdentityComponent identity = ctx.mIdentity.getSafe(entityId, null);
        int stableId = (identity != null && identity.stableId > 0) ? identity.stableId : 0;
        entityIdValueLabel.setText(String.valueOf(stableId));
        icon.setDrawable(ctx.iconResolver.iconForEntity(entityId));

        EntityMetaComponent meta = ctx.mMeta.getSafe(entityId, null);
        EntityKind kind = (meta != null && meta.kind != null) ? meta.kind : EntityKind.UNKNOWN;
        typeLabelValue.setText(kind.name());
        properties.bind(entityId);
        // EntityIndexComponent can be absent for some entities.
        EntityIndexComponent entityIndex = ctx.mEntityIndex.getSafe(entityId, null);

        int zIndex = (entityIndex != null) ? entityIndex.getZIndex() : 0;
        zIndexValueLabel.setText(String.valueOf(zIndex));

        refreshLayerInfo();

        controls.bind(entityId);
        refreshTagsLabel();
        customPropertiesRow.setEntityId(entityId);
    }

    private void refreshTagsLabel() {
        if (currentEntityId < 0) {
            tagsLabel.setText("");
            return;
        }
        PixscapeTagComponent tags = ctx.mTags.getSafe(currentEntityId, null);
        tagsLabel.setText(tags != null ? MetaTagsHelper.toCsv(tags.tags) : "");
    }

    private void openEditTagsDialog() {
        if (currentEntityId < 0) return;

        PixscapeTagComponent tags = ctx.mTags.has(currentEntityId) ? ctx.mTags.get(currentEntityId) : null;
        List<String> beforeTags =
                (tags != null && tags.tags != null)
                        ? MetaTagsHelper.toList(tags.tags)
                        : java.util.Collections.emptyList();

        EditTagsDialog dlg = new EditTagsDialog("Edit Tags", beforeTags, this::applyTags);
        dlg.show(getStage());
    }

    private void applyTags(Array<String> newTags) {
        if (currentEntityId < 0) return;

        ctx.tagRegistry.setTags(currentEntityId, newTags);
        refreshTagsLabel();
    }

    public void dispose() {
        controls.dispose();
    }
}
