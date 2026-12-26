package games.pixscape.studio.ui.property;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.kotcrab.vis.ui.widget.VisCheckBox;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisTable;
import com.kotcrab.vis.ui.widget.spinner.SimpleFloatSpinnerModel;
import com.kotcrab.vis.ui.widget.spinner.Spinner;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.LayerParallaxComponent;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.SpatialLayerTransition;
import games.pixscape.studio.service.LayerService;
import games.pixscape.studio.service.property.LayerPropertyService;
import games.pixscape.studio.service.property.LayerPropertyService.Patch;
import games.pixscape.studio.ui.config.CommonLayout;
import games.pixscape.studio.ui.modal.StudioDialog;
import games.pixscape.studio.ui.widget.CollapsibleVisTable;
import games.pixscape.studio.ui.widget.TextField;
import games.pixscape.studio.ui.widget.UiBinders;
import games.pixscape.studio.ui.widget.UiFieldFactory;

import java.util.function.BooleanSupplier;

public class LayerProperties extends VisTable {

    private final World world;
    private final HistoryManager history;
    private final LayerService layerService;

    private final ComponentMapper<LayerComponent> mIndex;
    private final ComponentMapper<LayerParallaxComponent> mParallax;

    public final VisLabel indexValueLabel;
    public final TextField nameField;
    public final TextField descriptionField;

    private final UiBinders.FloatSpinnerBinder parallaxXBinder;
    private final UiBinders.FloatSpinnerBinder parallaxYBinder;

    private final VisCheckBox parallaxCheckBox;
    private final VisCheckBox spatialCheckBox;

    private final CollapsibleVisTable layerOptions = new CollapsibleVisTable(true, true);
    private final CollapsibleVisTable spatialRow = new CollapsibleVisTable(false, true);
    private final CollapsibleVisTable parallaxBlock = new CollapsibleVisTable(true, true);

    private final LayerPropertyService properties;
    private final BooleanSupplier editable;
    private LayerPropertyService.Target target;
    private boolean internalParallaxRefresh = false;
    private boolean internalSpatialRefresh = false;
    private final Runnable markCurrentSceneSaveRequired;

    public LayerProperties(
            World world, HistoryManager history,
            LayerService layerService,
            Runnable markCurrentSceneSaveRequired) {
        this(world, history, layerService, markCurrentSceneSaveRequired,
                new LayerPropertyService(layerService, history, () -> true, () -> 0L, () -> 0), () -> true);
    }

    LayerProperties(World world, HistoryManager history, LayerService layerService,
                    Runnable markCurrentSceneSaveRequired, LayerPropertyService properties,
                    BooleanSupplier editable) {
        super(true);
        this.properties = properties;
        this.editable = editable;
        this.world = world;
        this.history = history;
        this.layerService = layerService;
        this.markCurrentSceneSaveRequired = markCurrentSceneSaveRequired;

        this.mIndex = world.getMapper(LayerComponent.class);
        this.mParallax = world.getMapper(LayerParallaxComponent.class);

        UiFieldFactory factory = new UiFieldFactory(world);

        VisLabel nameLabel = new VisLabel("Name:");
        VisLabel descriptionLabel = new VisLabel("Description:");
        VisLabel indexLabel = new VisLabel("Index:");

        indexValueLabel = new VisLabel();
        nameField = factory.layerName((eid, value) ->
                apply(new Patch(value, null, null, null, null, null, null)));
        nameField.blurOnEnter();
        descriptionField = factory.layerDescription((eid, value) ->
                apply(new Patch(null, value, null, null, null, null, null)));

        parallaxCheckBox = new VisCheckBox("Parallax");
        parallaxCheckBox.left();

        spatialCheckBox = new VisCheckBox("Spatial");
        spatialCheckBox.left();

        SimpleFloatSpinnerModel modelX = factorModel();
        SimpleFloatSpinnerModel modelY = factorModel();

        Spinner parallaxXSpinner = new Spinner("Parallax x", modelX);
        Spinner parallaxYSpinner = new Spinner("Parallax y", modelY);
        modelX.setPrecision(2);
        modelY.setPrecision(2);

        parallaxXBinder = new UiBinders.FloatSpinnerBinder(world, parallaxXSpinner, modelX,
                mParallax::has, eid -> displayFactor(mParallax.get(eid).factorX),
                (eid, value) -> apply(new Patch(null, null, null, null, null, value, null)));
        parallaxYBinder = new UiBinders.FloatSpinnerBinder(world, parallaxYSpinner, modelY,
                mParallax::has, eid -> displayFactor(mParallax.get(eid).factorY),
                (eid, value) -> apply(new Patch(null, null, null, null, null, null, value)));

        parallaxCheckBox.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (internalParallaxRefresh || nameField.getEntityId() < 0) {
                    return;
                }
                apply(new Patch(null, null, null, null, parallaxCheckBox.isChecked(), null, null));
                refreshFromModel(nameField.getEntityId());
            }
        });

        spatialCheckBox.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (internalSpatialRefresh) {
                    return;
                }

                int layerEntityId = nameField.getEntityId();
                if (layerEntityId < 0) {
                    return;
                }

                boolean currentlyActive = mIndex.get(layerEntityId).spatialEnabled;
                boolean requestedActive = spatialCheckBox.isChecked();
                if (requestedActive == currentlyActive) {
                    refreshFromModel(layerEntityId);
                    return;
                }

                try {
                    var plan = SpatialLayerTransition.inspect(world, layerService, layerEntityId, requestedActive);
                    if (!requestedActive && !plan.effects().isEmpty()) {
                        showDisableSpatialDialog(layerEntityId, plan);
                    } else {
                        executeCommand(plan.command(world, layerService, history));
                    }
                } catch (IllegalArgumentException | IllegalStateException unavailable) {
                    if (getStage() != null) {
                        com.kotcrab.vis.ui.util.dialog.Dialogs.showOKDialog(getStage(), "Spatial", unavailable.getMessage());
                    }
                }
                refreshFromModel(layerEntityId);
            }
        });

        parallaxBlock.content().add(parallaxXSpinner).width(80).left().growX().row();
        parallaxBlock.content().add(parallaxYSpinner).width(80).left().growX().row();
        parallaxBlock.show(false);

        add(new VisLabel("LAYER"))
                .center()
                .padBottom(CommonLayout.PROPERTY_SECTION_TITLE_BOTTOM_PAD)
                .colspan(2)
                .row();

        add(nameLabel).left();
        add(nameField).growX().row();

        add(descriptionLabel).top().left();
        add(descriptionField).growX().row();

        add(indexLabel).left();
        add(indexValueLabel).left().row();

        spatialRow.content().add(spatialCheckBox).left().growX().row();
        layerOptions.content().addSeparator().growX().row();
        layerOptions.content().add(parallaxCheckBox).left().growX().row();
        layerOptions.content().add(parallaxBlock).padLeft(55).left().growX().row();
        layerOptions.content().add(spatialRow).left().growX().row();
        add(layerOptions).colspan(2).left().growX().row();
    }

    private void flagPreviewSaveRequired() {
        if (markCurrentSceneSaveRequired != null) {
            markCurrentSceneSaveRequired.run();
        }
    }

    private static SimpleFloatSpinnerModel factorModel() {
        return new SimpleFloatSpinnerModel(LayerPropertyService.DEFAULT_FACTOR, LayerPropertyService.MIN_FACTOR,
                LayerPropertyService.MAX_FACTOR, 0.01f);
    }

    private static float displayFactor(float value) {
        return Float.isFinite(value)
                ? Math.clamp(value, LayerPropertyService.MIN_FACTOR, LayerPropertyService.MAX_FACTOR)
                : LayerPropertyService.DEFAULT_FACTOR;
    }

    private void apply(Patch patch) {
        if (editable.getAsBoolean()) {
            properties.apply(target, patch);
        }
    }

    void refreshChanged(EventFlow.LayerPropertiesChanged change) {
        if (change.name()) {
            nameField.refreshFromModel();
        }
        if (change.description()) {
            descriptionField.refreshFromModel();
        }
        if (change.parallax()) {
            refreshFromModel(change.layerEntityId());
        }
    }

    public void setLayerEntityId(int layerEntityId) {
        target = properties.target(layerEntityId);
        nameField.setEntityId(layerEntityId);
        descriptionField.setEntityId(layerEntityId);
        refreshFromModel(layerEntityId);
    }

    private void refreshFromModel(int layerEntityId) {
        LayerComponent lic = mIndex.getSafe(layerEntityId, null);
        if (lic == null) {
            Gdx.app.error(
                    "LayerProperties",
                    "Layer entity has no LayerComponent. layerEntityId=" +
                            layerEntityId +
                            " (likely stale id after world rebuild)"
            );
            return;
        }

        indexValueLabel.setText(lic.layerIndex);
        boolean ordinarySpatialVisible = shouldShowOrdinarySpatialProperty(
                lic.spatialEnabled,
                layerService.hasOtherSpatialActorLayer(layerEntityId));
        boolean supportsParallax = supportsEditableParallax(lic);
        boolean hasParallax = mParallax.has(layerEntityId);

        internalParallaxRefresh = true;
        try {
            parallaxCheckBox.setChecked(hasParallax);
            layerOptions.show(supportsParallax);
            parallaxBlock.show(supportsParallax && hasParallax);
        } finally {
            internalParallaxRefresh = false;
        }

        if (supportsParallax) {
            parallaxXBinder.setEntityId(layerEntityId);
            parallaxYBinder.setEntityId(layerEntityId);
        } else {
            parallaxXBinder.setEntityId(-1);
            parallaxYBinder.setEntityId(-1);
        }

        internalSpatialRefresh = true;
        try {
            spatialCheckBox.setChecked(lic.spatialEnabled);
            spatialRow.show(ordinarySpatialVisible);
        } finally {
            internalSpatialRefresh = false;
        }

        invalidateHierarchy();
    }

    private boolean supportsEditableParallax(LayerComponent lic) {
        return lic != null;
    }

    private void executeCommand(Command command) {
        if (command instanceof HistoryManager.SupportsNoop supportsNoop && supportsNoop.isNoop()) {
            return;
        }
        long revision = history.getMutationRevision();
        history.execute(command);
        if (history.getMutationRevision() != revision) {
            flagPreviewSaveRequired();
        }
    }

    private void showDisableSpatialDialog(int layerEntityId, SpatialLayerTransition plan) {
        if (getStage() == null) {
            return;
        }
        long revision = history.getMutationRevision();
        var layer = mIndex.get(layerEntityId);
        StudioDialog dialog = new StudioDialog("Disable Spatial") {
            @Override
            protected void result(Object result) {
                if (Boolean.TRUE.equals(result) && history.getMutationRevision() == revision
                        && world.getEntityManager().isActive(layerEntityId)
                        && mIndex.getSafe(layerEntityId, null) == layer && layer.spatialEnabled
                        && plan.current(world, layerService)) {
                    executeCommand(plan.command(world, layerService, history));
                }
                refreshFromModel(nameField.getEntityId());
            }
        };
        dialog.setName("disable-layer-spatial-dialog");
        dialog.text("Disabling Spatial will remove all footprints in this layer,\n"
                + "including those owned by objects inside its compositions.\n"
                + "Undo restores footprints. Enabling again only restores the role.");
        dialog.button("Cancel", false);
        dialog.button("OK", true);
        dialog.closeOnEscape();
        dialog.setModal(true);
        dialog.setResizable(false);
        dialog.show(getStage());
    }

    static boolean shouldShowOrdinarySpatialProperty(
            boolean currentlyEnabled,
            boolean anotherOrdinaryLayerEnabled) {
        return currentlyEnabled || !anotherOrdinaryLayerEnabled;
    }
}
