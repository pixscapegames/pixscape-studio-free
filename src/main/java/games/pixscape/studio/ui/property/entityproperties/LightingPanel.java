package games.pixscape.studio.ui.property.entityproperties;

import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.ui.SelectBox.SelectBoxStyle;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.utils.Array;
import com.kotcrab.vis.ui.widget.Tooltip;
import com.kotcrab.vis.ui.widget.VisCheckBox;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisTable;
import games.pixscape.runtime.component.SurfaceLightingComponent;
import games.pixscape.runtime.component.SurfaceLightingComponent.Surface;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.runtime.system.GameObjectCompositionSystem;
import games.pixscape.studio.history.commands.EditLightingSurfaceCommand;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;
import games.pixscape.studio.service.property.EntityPropertyService.Target;
import games.pixscape.studio.service.property.LightProperty;
import games.pixscape.studio.history.commands.EditLightingCommand;
import games.pixscape.studio.history.commands.EditLightingCommand.Property;
import games.pixscape.studio.ui.config.CommonLayout;
import games.pixscape.studio.ui.widget.CollapsibleVisTable;
import games.pixscape.studio.ui.widget.FloatField;
import games.pixscape.studio.ui.widget.SimpleFloatSlider;
import games.pixscape.studio.ui.widget.SimpleSelectBox;

import java.util.Locale;

/**
 * Authored controls shared by point/cone and ordinary sprite inspectors.
 */
public final class LightingPanel extends VisTable {
    private final EntityPropertiesContext ctx;
    private int entity = -1;
    private boolean refresh;
    private Target source;
    private FloatField height;
    private final Array<VisCheckBox> checks = new Array<>();
    private final Array<Property> checkProperties = new Array<>();
    private SimpleSelectBox<String> quality;
    private SimpleSelectBox<Integer> resolution;
    private CollapsibleVisTable surfaceRow, altitudeRow;
    private SimpleSelectBox<String> surface;
    private FloatField altitude;
    private VisCheckBox cast;
    private Tooltip surfaceTip, castTip;
    private boolean ground;
    private long revision;
    private int owner = -1;
    private CollapsibleVisTable casterFields;
    private SimpleFloatSlider threshold;
    private VisLabel thresholdValue;
    private boolean thresholdPreview, thresholdCancelled;
    private float thresholdBefore;
    private games.pixscape.studio.ui.widget.SceneNormalMapsCheckBox normalMaps;

    public LightingPanel(EntityPropertiesContext ctx, boolean light) {
        super(light);
        this.ctx = ctx;
        defaults().left().pad(5);
        if (light) {
            left().top();
            defaults().pad(1);
            normalMaps = new games.pixscape.studio.ui.widget.SceneNormalMapsCheckBox(ctx.sceneMeta, ctx.history,
                    enabled -> ctx.atlasStudioService.prepareSceneNormalMaps(ctx.sceneMeta, enabled), ctx.markCurrentSceneSaveRequired);
            add(normalMaps).colspan(2).left().row();
            add(new games.pixscape.studio.ui.widget.SceneForwardRenderingCheckBox(ctx.world, ctx.sceneMeta, ctx.history)).colspan(2).left().row();
            height = EntityPropertyBinding.floatField(ctx, () -> source, LightProperty.HEIGHT, 3);
            height.setName("light-source-height");
            add(new VisLabel("Source height:")).width(120);
            add(height).width(120).left().row();
            quality = new SimpleSelectBox<>();
            quality.setName("light-shadow-quality");
            String[] modes = {"None", "Hard", "PCF"};
            quality.setItems(modes);
            quality.bind(() -> modes[(int) readSource(LightProperty.QUALITY, 1)],
                    value -> source.write(LightProperty.QUALITY, (float) quality.getSelectedIndex()));
            add(new VisLabel("Shadows:")).width(120);
            add(quality).width(120).left().row();
            resolution = new SimpleSelectBox<>();
            resolution.setItems(256, 512, 1024);
            resolution.setName("light-shadow-resolution");
            resolution.bind(() -> (int) readSource(LightProperty.RESOLUTION, 512),
                    value -> source.write(LightProperty.RESOLUTION, value.floatValue()));
            add(new VisLabel("Resolution:")).width(120);
            add(resolution).width(120).left().row();
        } else {
            buildSurfaceRows();
            check("Receive light", Property.RECEIVE).setName("lighting-receive-light");
            cast = check("Cast shadow", Property.CAST);
            // Preserve the skin's disabled icons while keeping the locked values readable.
            var castStyle = new VisCheckBox.VisCheckBoxStyle((VisCheckBox.VisCheckBoxStyle) cast.getStyle());
            castStyle.disabledFontColor = Color.LIGHT_GRAY;
            cast.setStyle(castStyle);
            castTip = new Tooltip.Builder("Cast shadows from opaque pixels.").target(cast).build();
            casterFields = new CollapsibleVisTable(false, true);
            casterFields.setName("actor-caster-fields");
            casterFields.content().defaults().left().pad(5);
            threshold = new SimpleFloatSlider(0, 1, .01f);
            threshold.setName("lighting-alpha-threshold");
            thresholdValue = new VisLabel();
            threshold.bind(() -> read(Property.ALPHA_THRESHOLD), this::changeThreshold);
            threshold.addCaptureListener(new com.badlogic.gdx.scenes.scene2d.InputListener() {
                @Override
                public boolean touchDown(com.badlogic.gdx.scenes.scene2d.InputEvent event, float x, float y, int pointer, int button) {
                    return !threshold.isDisabled();
                }

                @Override
                public void touchUp(com.badlogic.gdx.scenes.scene2d.InputEvent event, float x, float y, int pointer, int button) {
                    thresholdCancelled = event.isTouchFocusCancel();
                }
            });
            new Tooltip.Builder("Alpha threshold for casting shadows. Pixels below this opacity are ignored.").target(threshold).build();
            casterFields.content().add(new VisLabel("Threshold:")).width(CommonLayout.LABEL_WIDTH);
            casterFields.content().add(threshold).width(CommonLayout.FIELD_WIDTH);
            casterFields.content().add(thresholdValue).row();
            add(casterFields).colspan(2).pad(0).padLeft(games.pixscape.studio.ui.config.CommonLayout.PAD_LEFT_SUBMENU).growX().row();
            // Legacy receiver support values remain stored, but are not actor authoring controls.
        }
    }

    private void buildSurfaceRows() {
        surfaceRow = new CollapsibleVisTable(false, true);
        surfaceRow.content().left().defaults().left().pad(5);
        var label = new VisLabel("Surface:");
        new Tooltip.Builder("Defines how the image receives lighting in pseudo-3D space.").target(label).build();
        surface = new SimpleSelectBox<>();
        var style = new SelectBoxStyle(surface.getStyle());
        style.disabledFontColor = Color.LIGHT_GRAY;
        surface.setStyle(style);
        surface.setName("lighting-surface");
        surface.setItems("Sprite", "Ground");
        surface.bind(() -> ground ? "Ground" : "Sprite", this::changeSurface);
        surfaceTip = new Tooltip.Builder("").target(surface).build();
        surfaceRow.content().add(label).width(CommonLayout.LABEL_WIDTH);
        surfaceRow.content().add(surface).width(CommonLayout.FIELD_WIDTH);
        add(surfaceRow).colspan(2).pad(0).growX().row();

        altitudeRow = new CollapsibleVisTable(false, true);
        altitudeRow.content().left().defaults().left().pad(5);
        altitude = new FloatField(ctx.world, e -> EditLightingCommand.read(ctx.world, e, Property.ALTITUDE),
                e -> e == entity && !surface.isDisabled(), FloatField.finiteValidator(false), (field, c) -> true) {
            @Override
            protected String formatValue(Float value) {
                // A focus change must never round the authored altitude.
                return Float.toString(value);
            }
        };
        altitude.setName("lighting-altitude");
        altitude.setKeepInvalidInput(true);
        altitude.setApplier((e, v) -> edit(Property.ALTITUDE, v));
        altitude.addListener(new com.badlogic.gdx.scenes.scene2d.InputListener() {
            @Override
            public boolean keyDown(com.badlogic.gdx.scenes.scene2d.InputEvent event, int key) {
                if (key == com.badlogic.gdx.Input.Keys.ESCAPE) {
                    altitude.refreshFromModel();
                    event.stop();
                    return true;
                }
                return false;
            }
        });
        new Tooltip.Builder("Absolute height in world pixels.\nSprite moves with its anchor. Ground keeps its image fixed.")
                .target(altitude).build();
        altitudeRow.content().add(new VisLabel("Altitude (px)")).width(CommonLayout.LABEL_WIDTH);
        altitudeRow.content().add(altitude).width(CommonLayout.FIELD_WIDTH);
        add(altitudeRow).colspan(2).pad(0).growX().row();
    }

    private void changeSurface(String mode) {
        if (refresh || entity < 0 || surface.isDisabled()) {
            return;
        }
        cancelThresholdPreview();
        Surface target = "Ground".equals(mode) ? Surface.GROUND : Surface.SPRITE;
        ctx.history.execute(new EditLightingSurfaceCommand(ctx.world, ctx.history.historyIds(), entity, target));
        setEntityId(entity);
    }

    private int currentOwner() {
        var composition = ctx.world.getSystem(GameObjectCompositionSystem.class);
        return composition == null ? SpatialActorAdmission.authoredOwner(ctx.world, entity)
                : composition.spatialOwner(entity);
    }

    private void refreshSurface() {
        boolean classic = EditLightingSurfaceCommand.supportsSelection(ctx.world, entity);
        owner = classic ? currentOwner() : -1;
        var lighting = entity < 0 ? null : ctx.world.getMapper(SurfaceLightingComponent.class).getSafe(entity, null);
        ground = classic && owner < 0 && lighting != null && lighting.surface == Surface.GROUND;
        surfaceRow.show(classic);
        surface.setDisabled(!classic || owner >= 0);
        surface.refresh();
        surfaceTip.setText(owner >= 0 ? "Surface and altitude are controlled by Spatial."
                : ground ? "Horizontal surface for floors, painted backgrounds and ground effects."
                : "Vertical surface for characters, trees and upright objects.");
        boolean editable = classic && owner < 0;
        altitudeRow.show(editable);
        altitude.setEntityId(editable ? entity : -1);
        if (!editable && getStage() != null && getStage().getKeyboardFocus() == altitude) {
            getStage().setKeyboardFocus(null);
        }
        cast.setDisabled(ground);
        castTip.setText(ground ? "Ground surfaces can receive shadows but cannot cast them."
                : "Cast shadows from opaque pixels.");
    }

    @Override
    public void act(float delta) {
        if (surface != null && entity >= 0 && ctx.world.getEntityManager().isActive(entity)) {
            var composition = ctx.world.getSystem(GameObjectCompositionSystem.class);
            if (revision != ctx.history.getMutationRevision()
                    || (composition != null && !surfaceRow.isCollapsed() && composition.spatialOwner(entity) != owner)) {
                setEntityId(entity);
            }
        }
        super.act(delta);
    }

    private float read(Property p) {
        return entity < 0 ? 0 : EditLightingCommand.read(ctx.world, entity, p);
    }

    private float readSource(LightProperty key, float fallback) {
        Float value = source == null ? null : source.describe(key).value();
        return value == null ? fallback : value;
    }

    private void edit(Property p, float value) {
        if (refresh || entity < 0) return;
        if (p == Property.CAST) cancelThresholdPreview();
        EditLightingCommand command = new EditLightingCommand(ctx.world, ctx.history.historyIds(), entity, p, value);
        if (!command.isNoop()) ctx.history.execute(command);
        if (p == Property.CAST) refreshCasterFields();
    }

    private VisCheckBox check(String label, Property p) {
        // Native checkbox has no ECS wrapper; command owns every authored mutation.
        VisCheckBox c = new VisCheckBox(label);
        if (p == Property.CAST) {
            c.setName("lighting-cast-shadow");
        }
        checks.add(c);
        checkProperties.add(p);
        add(c).colspan(2).left().row();
        c.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (!c.isDisabled()) {
                    edit(p, c.isChecked() ? 1 : 0);
                }
            }
        });
        return c;
    }

    private void refreshCasterFields() {
        if (casterFields != null) {
            boolean casting = !ground && read(Property.CAST) != 0;
            casterFields.show(casting);
            if (!thresholdPreview) {
                threshold.setDisabled(entity < 0 || !casting);
                threshold.refresh();
                updateThresholdValue();
            }
        }
    }

    private void updateThresholdValue() {
        thresholdValue.setText(String.format(Locale.ROOT, "%.3f", read(Property.ALPHA_THRESHOLD)));
    }

    private void previewThreshold(float value) {
        if (entity < 0 || !ctx.world.getEntityManager().isActive(entity)) return;
        SurfaceLightingComponent s = ctx.world.getMapper(SurfaceLightingComponent.class).getSafe(entity, null);
        if (s == null) return;
        s.alphaThreshold = value;
        DirtyTrackerSystem dirty = ctx.world.getSystem(DirtyTrackerSystem.class);
        if (dirty != null) dirty.material(entity);
    }

    private void cancelThresholdPreview() {
        if (thresholdPreview) {
            previewThreshold(thresholdBefore);
            thresholdPreview = false;
        }
    }

    private void changeThreshold(float value) {
        if (refresh || entity < 0 || !ctx.world.getEntityManager().isActive(entity)) return;
        if (threshold.isDisabled()) {
            return;
        }
        if (thresholdCancelled) {
            thresholdCancelled = false;
            cancelThresholdPreview();
            updateThresholdValue();
            return;
        }
        if (threshold.isDragging()) {
            if (!thresholdPreview) {
                thresholdBefore = read(Property.ALPHA_THRESHOLD);
                thresholdPreview = true;
            }
            previewThreshold(value);
        } else {
            cancelThresholdPreview();
            edit(Property.ALPHA_THRESHOLD, value);
        }
        updateThresholdValue();
    }

    public void setEntityId(int e) {
        if (e != entity) cancelThresholdPreview();
        entity = e;
        refresh = true;
        try {
            if (normalMaps != null) normalMaps.refresh();
            if (height != null) {
                source = ctx.document.entityProperties().target(e);
                height.setEntityId(e);
            }
            if (surface != null) {
                revision = ctx.history.getMutationRevision();
                refreshSurface();
            }
            for (int i = 0; i < checks.size; i++) {
                var check = checks.get(i);
                check.setChecked(!check.isDisabled() && read(checkProperties.get(i)) != 0);
            }
            if (quality != null) quality.refresh();
            if (resolution != null) resolution.refresh();
            refreshCasterFields();
        } finally {
            refresh = false;
        }
    }
}
