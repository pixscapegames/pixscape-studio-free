package games.pixscape.studio.ui.property.entityproperties;

import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.ui.Cell;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.scenes.scene2d.utils.ClickListener;
import com.badlogic.gdx.utils.Array;
import com.kotcrab.vis.ui.VisUI;
import com.kotcrab.vis.ui.widget.*;
import com.kotcrab.vis.ui.widget.color.ColorPicker;
import games.pixscape.runtime.component.RenderMaterialComponent;
import games.pixscape.runtime.render.BlendMode;
import games.pixscape.runtime.service.ShaderRegistry;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.service.property.EntityPropertyService.Target;
import games.pixscape.studio.ui.StudioColorPickerFactory;
import games.pixscape.studio.ui.config.CommonLayout;
import games.pixscape.studio.ui.widget.ShaderSelectBox;
import games.pixscape.studio.ui.widget.UiBinders;

import static games.pixscape.studio.service.property.MaterialProperties.*;

public final class MaterialPanel extends CollapsibleWidget {

    private final EntityPropertiesContext ctx;
    private final VisTable root = new VisTable(true);

    private final VisSelectBox<String> shaderBox = new ShaderSelectBox();
    private final VisSelectBox<BlendMode> blendBox = new VisSelectBox<>();

    private final ColorPicker picker;
    private final VisImage colorImage = new VisImage(VisUI.getSkin().getDrawable("white"));
    private final VisTextButton buttonPicker = new VisTextButton("");
    private final VisCheckBox showExamplesBox;

    private final UiBinders.SelectBoxBinder<String> shaderBinder;
    private final VisLabel blendMessage = new VisLabel("");
    private final Cell<VisLabel> blendMessageCell;
    private final UiBinders.ColorPickerBinder pickerBinder;

    private Target target;
    private int entityId = -1;

    public MaterialPanel(EntityPropertiesContext ctx) {
        super();
        buttonPicker.setColor(CommonLayout.BUTTON_COLOR);
        this.ctx = ctx;

        setTable(root);
        root.left().top().pad(5);
        root.defaults().left();

        buttonPicker.setColor(Color.WHITE);
        buttonPicker.add(colorImage).width(50).height(25);

        picker = StudioColorPickerFactory.create("Sprite color chooser");
        picker.setAllowAlphaEdit(true);
        pickerBinder = new UiBinders.ColorPickerBinder(
                ctx.world,
                picker,
                e -> target.matches(ctx.world, e) && target.describe(TINT).editable(),
                e -> ctx.mTint.get(e).getRgba(),
                (e, before, after) -> target.write(TINT, rgba(after)),
                colorImage::setColor
        );

        buttonPicker.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                if (getStage() != null && target.describe(TINT).editable()) {
                    pickerBinder.refresh();
                    getStage().addActor(picker.fadeIn());
                }
            }
        });

        shaderBinder = new UiBinders.SelectBoxBinder<>(
                ctx.world,
                shaderBox,
                e -> target.matches(ctx.world, e) && target.describe(SHADER).editable(),
                e -> target.describe(SHADER).value(),
                (e, oldShader, newShader) -> {
                    if (newShader != null) {
                        target.write(SHADER, newShader);
                    }
                }
        );

        showExamplesBox = new VisCheckBox("Show example shaders");
        showExamplesBox.setChecked(false);
        showExamplesBox.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                refreshShaderList();
            }
        });

        blendBox.setItems(BlendMode.values());
        blendBox.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (entityId < 0 || blendBox.getSelected() == null) {
                    return;
                }
                target.write(BLEND, blendBox.getSelected().name());
                refreshBlend();
            }
        });
        EventFlow.i().subscribe(EventFlow.MaterialChanged.class, event -> {
            if (event.world() == ctx.world && event.entity() == entityId && target.matches(ctx.world, entityId)) {
                pickerBinder.refresh();
                refreshShaderList();
            }
        });
        EventFlow.i().subscribe(EventFlow.SceneLightingChanged.class, event -> {
            if (event.scene() == ctx.sceneMeta) showBlendMessage(null);
        });
        EventFlow.i().subscribe(EventFlow.MaterialBlendResult.class, result -> {
            if (result.world() == ctx.world && result.entity() == entityId) {
                refreshBlend();
                showBlendMessage(result.refusal());
            }
        });

        VisTextButton shaderParamsButton = new VisTextButton("Parameters");
        shaderParamsButton.setColor(CommonLayout.BUTTON_COLOR);
        shaderParamsButton.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                if (entityId < 0) return;

                RenderMaterialComponent mat = ctx.mMat.get(entityId);
                if (mat == null) return;

                int shaderIdx = mat.getShaderIdx();
                String shaderName = ShaderRegistry.getName(shaderIdx);

                ShaderParamsDialog dlg = new ShaderParamsDialog(ctx.world, entityId, shaderName, ctx.history);
                if (getStage() != null) getStage().addActor(dlg.fadeIn());
            }
        });

        root.add(new VisLabel("Shader:")).width(CommonLayout.LABEL_WIDTH).left();
        root.add(shaderBox).width(CommonLayout.FIELD_WIDTH).left().growX();
        root.add(shaderParamsButton).right().row();
        root.add(showExamplesBox).left().colspan(2).row();

        root.add(new VisLabel("Blend:")).width(CommonLayout.LABEL_WIDTH).left();
        root.add(blendBox).width(CommonLayout.FIELD_WIDTH).left().colspan(2).growX().row();
        blendMessage.setWrap(true);
        blendMessageCell = root.<VisLabel>add().colspan(3).growX();
        root.row();
        root.add(new VisLabel("Color:")).width(CommonLayout.LABEL_WIDTH).left();
        root.add(buttonPicker).left().colspan(2).row();
    }

    public void setEntityId(int entityId) {
        if (this.entityId != entityId) showBlendMessage(null);
        this.entityId = entityId;
        target = ctx.document.entityProperties().target(entityId);
        shaderBinder.setEntityId(entityId);
        refreshShaderList();
        buttonPicker.setDisabled(!target.describe(TINT).editable());
        refreshBlend();
        pickerBinder.setEntityId(entityId);
    }

    private void refreshBlend() {
        var blend = target.describe(BLEND);
        blendBox.setDisabled(!blend.editable());
        if (!blend.editable()) {
            return;
        }
        blendBox.getSelection().setProgrammaticChangeEvents(false);
        try {
            blendBox.setSelected(BlendMode.valueOf(blend.value()));
        } finally {
            blendBox.getSelection().setProgrammaticChangeEvents(true);
        }
    }

    private void showBlendMessage(String message) {
        blendMessage.setText(message == null ? "" : message);
        blendMessageCell.setActor(message == null ? null : blendMessage);
    }

    public void refreshShaderList() {
        if (target == null) {
            return;
        }
        var result = new Array<String>();
        String current = target.describe(SHADER).value();
        for (var choice : target.choices(SHADER)) {
            if (showExamplesBox.isChecked() || !choice.example() || choice.value().equals(current)) {
                result.add((String) choice.value());
            }
        }
        // Keep the user's filter and the current selection even when the active shader is an example.
        shaderBinder.setItems(result);
    }

    /** Releases the color picker owned by this scene editor. */
    public void dispose() {
        picker.remove();
        picker.dispose();
    }

}
