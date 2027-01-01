package games.pixscape.studio.ui.property;

import com.artemis.Aspect;
import com.artemis.World;
import com.artemis.utils.IntBag;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.InputListener;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.kotcrab.vis.ui.widget.*;
import com.kotcrab.vis.ui.widget.spinner.SimpleFloatSpinnerModel;
import com.kotcrab.vis.ui.widget.spinner.Spinner;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.service.Box2dWorldService;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.system.Box2dSyncSystem;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneAmbientLighting;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.LayerService;
import games.pixscape.studio.service.SelectionService;
import games.pixscape.studio.service.physics.PhysicsSelectionReconciler;
import games.pixscape.studio.service.physics.ScenePhysicsSettingsService;
import games.pixscape.studio.service.physics.ScenePhysicsSettingsService.Request;
import games.pixscape.studio.system.UiRefreshDispatchSystem;
import games.pixscape.studio.ui.config.CommonLayout;
import games.pixscape.studio.ui.log.StudioLog;
import games.pixscape.studio.ui.modal.StudioDialog;
import games.pixscape.studio.ui.widget.*;

import java.util.ArrayList;
import java.util.List;

public class SceneProperties extends VisTable {
    private final SimpleTextField nameField;
    private final VisLabel logicalNameValue;
    private final SimpleTextArea descriptionField;

    private final CollapsibleVisTable physicsBlock;
    private final VisCheckBox physicsEnabled;
    private final SimpleFloatField pixelsPerMeter;
    private final SimpleFloatField gravityXField;
    private final SimpleFloatField gravityYField;
    private final VisCheckBox physicsParallaxCheckBox;
    private final CollapsibleVisTable physicsParallaxBlock;
    private final Spinner physicsParallaxXSpinner;
    private final Spinner physicsParallaxYSpinner;
    private final SimpleFloatSpinnerModel physicsParallaxXModel;
    private final SimpleFloatSpinnerModel physicsParallaxYModel;
    private boolean internalParallaxRefresh = false;

    private SceneMeta boundScene;
    private java.util.function.Consumer<Boolean> prepareLighting;
    private final VisCheckBox enableLighting = new VisCheckBox("Enable lighting");

    public void bindLighting(SceneMeta scene, java.util.function.Consumer<Boolean> prepare) {
        boundScene = scene;
        prepareLighting = prepare;
        refreshLightingFromMeta();
    }

    private final CollapsibleVisTable lightingBlock;
    private final ColorPickerField ambientColorPicker;
    private final SimpleFloatSlider ambientIntensitySlider;
    private boolean internalLightingRefresh = false;
    private boolean internalPhysicsRefresh = false;

    private final int MY_TAG = EventFlow.tag(this);
    private boolean dirtyUi = false;
    private String pendingSceneName;
    private String pendingDescription;

    private String currentSceneName = "New Scene";
    private String lastValidName = "New Scene";
    private String lastValidDescription = "";

    private static final float DEFAULT_AMBIENT_R = 0.20f;
    private static final float DEFAULT_AMBIENT_G = 0.20f;
    private static final float DEFAULT_AMBIENT_B = 0.35f;

    private final World world;
    private final LayerService layerService;
    private final SelectionService selectionService;
    private final HistoryManager historyManager;
    private final PhysicsService physicsService;
    private final PhysicsSelectionReconciler physicsSelectionReconciler;
    private final Runnable markCurrentSceneSaveRequired;
    private final Runnable teardownBox2dAfterPurge;
    private SceneMeta pendingPhysicsPurge;
    private ScenePhysicsSettingsService settings;
    private boolean physicsDirty;

    void bindPhysics(ScenePhysicsSettingsService settings) {
        this.settings = settings;
        physicsDirty = true;
    }

    private void configure(Request request) {
        if (!internalPhysicsRefresh && settings != null) {
            try {
                settings.editInspector(request);
            } catch (IllegalArgumentException | IllegalStateException rejected) {
                com.badlogic.gdx.Gdx.app.error("ScenePhysics", "Cannot apply physics settings.", rejected);
            }
            refreshPhysicsFromMeta();
        }
    }

    public SceneProperties(World world,
                           HistoryManager historyManager,
                           PhysicsService physicsService,
                           SelectionService selectionService,
                           LayerService layerService,
                           PhysicsSelectionReconciler physicsSelectionReconciler,
                           Runnable teardownBox2dAfterPurge,
                           Runnable markCurrentSceneSaveRequired) {
        super(true);
        this.world = world;
        this.historyManager = historyManager;
        this.physicsService = physicsService;
        this.selectionService = selectionService;
        this.layerService = layerService;
        this.physicsSelectionReconciler = physicsSelectionReconciler;
        this.teardownBox2dAfterPurge = teardownBox2dAfterPurge;
        this.markCurrentSceneSaveRequired = markCurrentSceneSaveRequired;

        top().left();

        VisLabel nameLabel = new VisLabel("Scene Name:");
        VisLabel logicalNameLabel = new VisLabel("Logical name:");
        VisLabel descriptionLabel = new VisLabel("Description:");

        nameField = new SimpleTextField();
        logicalNameValue = new VisLabel();
        descriptionField = new SimpleTextArea();
        descriptionField.setPrefRows(4);

        nameField.setTextFieldFilter((tf, c) ->
                Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == ' '
        );

        nameField.addListener(new InputListener() {
            @Override
            public boolean keyDown(InputEvent event, int keycode) {
                if (keycode == Input.Keys.ENTER || keycode == Input.Keys.NUMPAD_ENTER) {
                    stripNewlines(nameField);
                    commitNameAndDescription();
                    if (getStage() != null) {
                        getStage().setKeyboardFocus(null);
                    }
                    return true;
                }
                return false;
            }
        });

        nameField.setTextFieldListener((tf, c) -> {
            if (c == '\n' || c == '\r') {
                stripNewlines(nameField);
                commitNameAndDescription();
                if (getStage() != null) {
                    getStage().setKeyboardFocus(null);
                }
            }
        });

        descriptionField.addListener(new InputListener() {
            @Override
            public boolean keyDown(InputEvent event, int keycode) {
                if (keycode == Input.Keys.ENTER || keycode == Input.Keys.NUMPAD_ENTER) {
                    commitDescription();
                    if (getStage() != null) {
                        getStage().setKeyboardFocus(null);
                    }
                    return true;
                }
                return false;
            }
        });

        add(new VisLabel("SCENE"))
                .center()
                .padBottom(CommonLayout.PROPERTY_SECTION_TITLE_BOTTOM_PAD)
                .colspan(2)
                .row();
        add(nameLabel).left();
        add(nameField).growX().row();

        add(logicalNameLabel).left();
        add(logicalNameValue).left().row();

        add(descriptionLabel).left().padTop(15).colspan(2).row();
        add(descriptionField).colspan(2).growX().row();

        physicsEnabled = new VisCheckBox("Enable physics");
        add(physicsEnabled).left().colspan(2).row();

        physicsBlock = new CollapsibleVisTable(true, true);

        gravityXField = new SimpleFloatField();
        gravityYField = new SimpleFloatField();
        pixelsPerMeter = new SimpleFloatField().validateCommitWith(
                value -> value != null
                        && Float.isFinite(value)
                        && value > 0f);

        physicsBlock.content().add(new VisLabel("Gravity X:")).left();
        physicsBlock.content().add(gravityXField).width(100).left().row();

        physicsBlock.content().add(new VisLabel("Gravity Y:")).left();
        physicsBlock.content().add(gravityYField).width(100).left().row();

        physicsBlock.content().add(new VisLabel("Pixels/m:")).left();
        physicsBlock.content().add(pixelsPerMeter).width(100).left().row();

        physicsParallaxCheckBox = new VisCheckBox("Parallax");
        physicsParallaxCheckBox.setChecked(false);

        physicsParallaxXModel = new SimpleFloatSpinnerModel(1f, 0f, 10f, 0.01f);
        physicsParallaxYModel = new SimpleFloatSpinnerModel(1f, 0f, 10f, 0.01f);

        physicsParallaxXSpinner = new Spinner("Parallax x:", physicsParallaxXModel);
        physicsParallaxYSpinner = new Spinner("Parallax y:", physicsParallaxYModel);
        physicsParallaxXSpinner.setDisabled(true);
        physicsParallaxYSpinner.setDisabled(true);
        physicsParallaxXModel.setPrecision(2);
        physicsParallaxYModel.setPrecision(2);

        physicsParallaxBlock = new CollapsibleVisTable(true, true);
        physicsParallaxBlock.content().add(physicsParallaxXSpinner).left().growX().row();
        physicsParallaxBlock.content().add(physicsParallaxYSpinner).left().growX().row();

        physicsBlock.content().add(physicsParallaxCheckBox).left().colspan(2).row();
        physicsBlock.content().add(physicsParallaxBlock).padLeft(CommonLayout.PAD_LEFT_SUBMENU).left().colspan(2).row();

        add(physicsBlock).padLeft(CommonLayout.PAD_LEFT_SUBMENU).left().colspan(2).row();
        physicsBlock.show(false);

        physicsEnabled.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (internalPhysicsRefresh) return;

                SceneMeta m = currentMeta();
                if (m == null) return;

                boolean requestedEnabled = physicsEnabled.isChecked();
                if (!requestedEnabled && m.physicsEnabled) {
                    showRemoveAllPhysicsDialog(m);
                    return;
                }

                if (requestedEnabled) {
                    configure(new Request(true, null, null, null));
                }
            }
        });

        physicsParallaxCheckBox.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (internalParallaxRefresh) return;
                applyPhysicsParallaxSelection();
            }
        });

        physicsParallaxXSpinner.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (internalParallaxRefresh) return;
                applyPhysicsParallaxSpinners();
            }
        });

        physicsParallaxYSpinner.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (internalParallaxRefresh) return;
                applyPhysicsParallaxSpinners();
            }
        });

        enableLighting.setName("scene-enable-lighting");
        add(enableLighting).left().colspan(2).row();
        VisLabel lightingMessage = new VisLabel("");
        lightingMessage.setWrap(true);
        var messageCell = this.<VisLabel>add().colspan(2).growX();
        row();
        EventFlow.i().subscribe(EventFlow.SceneLightingRefused.class, event -> {
            if (event.scene() == boundScene) {
                lightingMessage.setText(event.reason());
                messageCell.setActor(lightingMessage);
                refreshLightingFromMeta();
            }
        });
        EventFlow.i().subscribe(EventFlow.MaterialBlendResult.class, result -> {
            if (result.world() == world && result.refusal() == null) messageCell.clearActor();
        });
        enableLighting.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (internalLightingRefresh || prepareLighting == null || boundScene == null) return;
                try {
                    historyManager.execute(new games.pixscape.studio.history.commands.SetSceneLightingCommand(
                            world, boundScene, enableLighting.isChecked(), prepareLighting, markCurrentSceneSaveRequired));
                } catch (RuntimeException failure) {
                    if (getStage() == null) throw failure;
                    com.kotcrab.vis.ui.util.dialog.Dialogs.showOKDialog(getStage(), "Lighting", failure.getMessage());
                } finally {
                    refreshLightingFromMeta();
                }
            }
        });
        EventFlow.i().subscribe(EventFlow.SceneLightingChanged.class, event -> {
            if (event.scene() == boundScene) {
                messageCell.clearActor();
                refreshLightingFromMeta();
            }
        });

        lightingBlock = new CollapsibleVisTable(true, true);

        ambientColorPicker = new ColorPickerField("Ambient color", "Choose color...")
                .allowAlpha(false)
                .useColorSwatch(50f, 25f);
        ambientIntensitySlider = new SimpleFloatSlider(0.0f, 1.0f, 0.01f);

        lightingBlock.content().add(new VisLabel("Color:")).left();
        lightingBlock.content().add(ambientColorPicker).left().row();

        lightingBlock.content().add(new VisLabel("Bright")).left();
        lightingBlock.content().add(new VisLabel("Dark")).right().row();

        lightingBlock.content().add(ambientIntensitySlider).left().colspan(2).growX().row();

        add(lightingBlock).padLeft(CommonLayout.PAD_LEFT_SUBMENU).left().colspan(2).row();

        ambientColorPicker.bind(
                () -> {
                    SceneMeta m = currentMeta();
                    if (m == null) return new Color(DEFAULT_AMBIENT_R, DEFAULT_AMBIENT_G, DEFAULT_AMBIENT_B, 1f);
                    return new Color(
                            clamp01(fallbackIfNaN(m.ambientColorR, DEFAULT_AMBIENT_R)),
                            clamp01(fallbackIfNaN(m.ambientColorG, DEFAULT_AMBIENT_G)),
                            clamp01(fallbackIfNaN(m.ambientColorB, DEFAULT_AMBIENT_B)),
                            1f
                    );
                },
                color -> {
                    if (internalLightingRefresh) return;
                    SceneMeta m = currentMeta();
                    if (m == null) return;
                    m.ambientColorR = clamp01(color.r);
                    m.ambientColorG = clamp01(color.g);
                    m.ambientColorB = clamp01(color.b);
                    publishAmbientFromColorAndIntensity(m);
                }
        );

        ambientIntensitySlider.bind(
                () -> {
                    SceneMeta m = currentMeta();
                    if (m == null) return 0.0f;
                    return clamp01(fallbackIfNaN(m.ambientIntensity, 0.0f));
                },
                value -> {
                    if (internalLightingRefresh) return;
                    SceneMeta m = currentMeta();
                    if (m == null) return;
                    m.ambientIntensity = clamp01(value);
                    publishAmbientFromColorAndIntensity(m);
                }
        );

        EventFlow.i().subscribe(EventFlow.LayerOrderChanged.class, evt -> {
            if (evt.sourceTag() == MY_TAG) return;
            markDirty();
        });


        UiRefreshDispatchSystem postProcess = world.getSystem(UiRefreshDispatchSystem.class);
        EventFlow.i().subscribe(EventFlow.ScenePhysicsEnabledChanged.class, event -> physicsDirty = true);
        EventFlow.i().subscribe(EventFlow.ScenePhysicsPixelsPerMeterChanged.class, event -> physicsDirty = true);
        EventFlow.i().subscribe(EventFlow.SceneGravityChanged.class, event -> physicsDirty = true);
        postProcess.add(this::updateIfDirty);
        postProcess.add(this::completePendingPhysicsPurge);

        EventFlow.i().subscribe(EventFlow.CurrentSceneMeta.class, ev -> {
            if (ev.sourceTag() == MY_TAG) return;
            pendingSceneName = ev.sceneName();
            pendingDescription = ev.description();
            markDirty();
        });
    }

    private void flagPreviewSaveRequired() {
        if (markCurrentSceneSaveRequired != null) {
            markCurrentSceneSaveRequired.run();
        }
    }

    private void publishAmbientFromColorAndIntensity(SceneMeta m) {
        float t = clamp01(fallbackIfNaN(m.ambientIntensity, 0f));
        float r = clamp01(fallbackIfNaN(m.ambientColorR, DEFAULT_AMBIENT_R));
        float g = clamp01(fallbackIfNaN(m.ambientColorG, DEFAULT_AMBIENT_G));
        float b = clamp01(fallbackIfNaN(m.ambientColorB, DEFAULT_AMBIENT_B));

        m.ambientIntensity = t;
        m.ambientColorR = r;
        m.ambientColorG = g;
        m.ambientColorB = b;

        SceneAmbientLighting.deriveRuntimeMultipliers(m);

        publishAmbient(m);
        flagPreviewSaveRequired();
    }

    private void commitNameAndDescription() {
        commitName();
        commitDescription();
    }

    private void commitName() {
        String raw = nameField.getText();
        String after = raw != null ? raw.trim() : "";

        if (after.equals(lastValidName)) {
            return;
        }
        if (after.isEmpty() || ProjectConfig.getInstance().getSceneMeta(after) != null) {
            if (!after.isEmpty()) {
                StudioLog.warn("Scene name already in use: " + after);
            }
            nameField.setText(lastValidName);
            nameField.setCursorPosition(lastValidName.length());
            return;
        }

        String before = lastValidName;

        lastValidName = after;
        currentSceneName = after;

        nameField.setText(after);
        nameField.setCursorPosition(after.length());

        EventFlow.i().publish(new EventFlow.SceneNameChanged(before, after, MY_TAG));
        flagPreviewSaveRequired();
    }

    private void commitDescription() {
        if (currentSceneName == null) {
            return;
        }

        String text = descriptionField.getText();
        if (text == null) text = "";

        if (text.equals(lastValidDescription)) {
            return;
        }

        lastValidDescription = text;
        EventFlow.i().publish(new EventFlow.SceneDescriptionChanged(currentSceneName, text, MY_TAG));
        flagPreviewSaveRequired();
    }

    private static void stripNewlines(VisTextField field) {
        String t = field.getText();
        if (t == null) return;
        if (t.indexOf('\n') >= 0 || t.indexOf('\r') >= 0) {
            t = t.replace("\n", "").replace("\r", "");
            field.setText(t);
            field.setCursorPosition(t.length());
        }
    }

    private void refreshLogicalNameLabel() {
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null) {
            logicalNameValue.setText("(no project)");
            return;
        }

        SceneMeta meta = cfg.getSceneMeta(currentSceneName);
        if (meta == null) {
            logicalNameValue.setText("(unknown)");
            return;
        }

        String canonicalTag = cfg.canonicalSceneTagFor(meta);
        logicalNameValue.setText(canonicalTag != null ? canonicalTag : "(unknown)");
    }

    private SceneMeta currentMeta() {
        if (boundScene != null) return boundScene;
        ProjectConfig cfg = ProjectConfig.getInstance();
        return cfg != null ? cfg.getCurrentSceneMeta() : null;
    }

    private void markDirty() {
        dirtyUi = true;
    }

    private void updateIfDirty() {
        if (!dirtyUi) {
            if (physicsDirty) {
                refreshPhysicsFromMeta();
            }
            return;
        }
        dirtyUi = false;

        currentSceneName = pendingSceneName != null ? pendingSceneName : "New Scene";
        lastValidName = currentSceneName;
        lastValidDescription = pendingDescription != null ? pendingDescription : "";

        nameField.setText(lastValidName);
        nameField.setCursorPosition(lastValidName.length());
        refreshLogicalNameLabel();

        descriptionField.setText(lastValidDescription);
        descriptionField.setCursorPosition(lastValidDescription.length());

        refreshPhysicsFromMeta();
        refreshLightingFromMeta();
    }

    private void refreshPhysicsFromMeta() {
        physicsDirty = false;
        SceneMeta m = currentMeta();
        if (m == null) {
            internalPhysicsRefresh = true;
            try {
                physicsEnabled.setChecked(false);
                physicsBlock.show(false);
                setPhysicsParallaxControlsEnabled(false);
            } finally {
                internalPhysicsRefresh = false;
            }
            return;
        }

        internalPhysicsRefresh = true;
        try {
            physicsEnabled.setChecked(m.physicsEnabled);
            physicsBlock.show(m.physicsEnabled);

            pixelsPerMeter.bind(() -> m.pixelsPerMeter, v -> configure(new Request(false, null, null, v)));
            pixelsPerMeter.refresh();
            gravityXField.bind(() -> m.gravityX, v -> configure(new Request(false, v, m.gravityY, null)));
            gravityXField.refresh();
            gravityYField.bind(() -> m.gravityY, v -> configure(new Request(false, m.gravityX, v, null)));
            gravityYField.refresh();

            refreshPhysicsParallaxFromMeta(m);
        } finally {
            internalPhysicsRefresh = false;
        }
    }

    private void refreshLightingFromMeta() {
        SceneMeta m = currentMeta();
        boolean enabled = m != null && m.lightingEnabled;
        internalLightingRefresh = true;
        try {
            enableLighting.setChecked(enabled);
            lightingBlock.show(enabled);
            ambientColorPicker.setDisabled(!enabled);
            ambientIntensitySlider.setDisabled(!enabled);
            if (m == null) {
                ambientIntensitySlider.setValue(0.0f);
                return;
            }
            ambientColorPicker.refresh();
            ambientIntensitySlider.refresh();
        } finally {
            internalLightingRefresh = false;
        }
    }

    private void refreshPhysicsParallaxFromMeta(SceneMeta m) {
        internalParallaxRefresh = true;
        try {
            boolean enabled = !(Float.isNaN(m.physicsParallaxX) && Float.isNaN(m.physicsParallaxY));
            physicsParallaxCheckBox.setChecked(enabled);

            physicsParallaxXModel.setValue(Float.isNaN(m.physicsParallaxX) ? 1f : m.physicsParallaxX);
            physicsParallaxYModel.setValue(Float.isNaN(m.physicsParallaxY) ? 1f : m.physicsParallaxY);

            setPhysicsParallaxControlsEnabled(enabled && physicsEnabled.isChecked());
        } finally {
            internalParallaxRefresh = false;
        }
    }

    private void applyPhysicsParallaxSelection() {
        SceneMeta m = currentMeta();
        if (m == null) return;

        boolean enabled = physicsParallaxCheckBox.isChecked();
        if (!enabled) {
            m.physicsParallaxX = Float.NaN;
            m.physicsParallaxY = Float.NaN;
        } else {
            m.physicsParallaxX = physicsParallaxXModel.getValue();
            m.physicsParallaxY = physicsParallaxYModel.getValue();
        }
        setPhysicsParallaxControlsEnabled(enabled && physicsEnabled.isChecked());
        flagPreviewSaveRequired();
    }

    private void applyPhysicsParallaxSpinners() {
        SceneMeta m = currentMeta();
        if (m == null) return;

        if (!physicsParallaxCheckBox.isChecked()) {
            return;
        }

        m.physicsParallaxX = physicsParallaxXModel.getValue();
        m.physicsParallaxY = physicsParallaxYModel.getValue();
        flagPreviewSaveRequired();
    }

    private void setPhysicsParallaxControlsEnabled(boolean enabled) {
        physicsParallaxBlock.show(enabled);
        physicsParallaxXSpinner.setDisabled(!enabled);
        physicsParallaxYSpinner.setDisabled(!enabled);
    }

    private void showRemoveAllPhysicsDialog(SceneMeta m) {
        if (m == null) {
            refreshPhysicsFromMeta();
            return;
        }

        VisDialog dialog = new StudioDialog("Warning") {
            @Override
            protected void result(Object object) {
                if (Boolean.TRUE.equals(object)) {
                    beginPhysicsPurge(m);
                } else {
                    refreshPhysicsFromMeta();
                }
            }
        };

        dialog.text(
                """
                        Disabling physics will permanently delete all physics in this scene.
                        This includes bodies, fixtures, sensors and attached joints.
                        Layers and non-physics entities will remain unchanged.
                        
                        Do you want to continue?"""
        );
        dialog.button("Remove", true);
        dialog.button("Cancel", false);
        dialog.setModal(true);
        dialog.setResizable(false);
        dialog.pack();

        if (getStage() != null) {
            dialog.show(getStage());
        } else {
            refreshPhysicsFromMeta();
        }
    }

    private void beginPhysicsPurge(SceneMeta sceneMeta) {
        List<Integer> bodyEntityIds = entitiesWith(Aspect.all(PhysicsBodyComponent.class));
        validateActive(bodyEntityIds);
        com.badlogic.gdx.utils.IntArray jointEntityIds =
                new com.badlogic.gdx.utils.IntArray(false, 16);
        com.badlogic.gdx.utils.IntSet uniqueJointIds =
                new com.badlogic.gdx.utils.IntSet();
        com.badlogic.gdx.utils.IntArray connected =
                new com.badlogic.gdx.utils.IntArray(false, 8);
        for (int bodyEntityId : bodyEntityIds) {
            physicsService.collectJointsAffectedByBodyRemoval(
                    bodyEntityId, connected);
            for (int i = 0; i < connected.size; i++) {
                int jointEntityId = connected.get(i);
                if (uniqueJointIds.add(jointEntityId)) {
                    jointEntityIds.add(jointEntityId);
                }
            }
        }

        for (int bodyEntityId : bodyEntityIds) {
            physicsService.removePhysics(bodyEntityId);
            EventFlow.i().publish(new EventFlow.PhysicsBodyStructureChanged(bodyEntityId, MY_TAG));
        }
        for (int i = 0; i < jointEntityIds.size; i++) {
            historyManager.historyIds().unbindEntity(jointEntityIds.get(i));
        }
        pendingPhysicsPurge = sceneMeta;
        if (settings != null) {
            settings.setPurgePending(true);
        }
    }

    private void completePendingPhysicsPurge() {
        if (pendingPhysicsPurge == null) return;
        Box2dSyncSystem sync = world.getSystem(Box2dSyncSystem.class);
        Box2dWorldService box2d = sync != null ? sync.getBox2d() : null;
        if (box2d != null && box2d.world != null
                && (box2d.world.getBodyCount() != 0 || box2d.world.getJointCount() != 0)) {
            return;
        }

        if (teardownBox2dAfterPurge != null) {
            teardownBox2dAfterPurge.run();
        }
        historyManager.historyIds().pruneInactive(world);
        if (physicsSelectionReconciler != null) {
            physicsSelectionReconciler.reconcile();
        }
        clearInactiveGeneralSelection();

        SceneMeta completed = pendingPhysicsPurge;
        pendingPhysicsPurge = null;
        if (settings != null) {
            settings.setPurgePending(false);
        }
        completed.physicsEnabled = false;
        physicsBlock.show(false);
        setPhysicsParallaxControlsEnabled(false);
        flagPreviewSaveRequired();
        historyManager.resetAfterIrreversibleChange();
        EventFlow.i().publish(new EventFlow.ScenePhysicsEnabledChanged(false, MY_TAG));
    }

    private void clearInactiveGeneralSelection() {
        if (selectionService == null) return;
        com.badlogic.gdx.utils.IntArray selected = selectionService.getSelectionSnapshot();
        for (int i = 0; i < selected.size; i++) {
            if (!world.getEntityManager().isActive(selected.get(i))) {
                selectionService.clearSelection();
                return;
            }
        }
    }

    private void validateActive(List<Integer> entityIds) {
        for (int i = 0; i < entityIds.size(); i++) {
            int entityId = entityIds.get(i);
            if (!world.getEntityManager().isActive(entityId)) {
                throw new IllegalStateException(
                        "Physics purge target is inactive: entityId " + entityId + ".");
            }
        }
    }

    private List<Integer> entitiesWith(Aspect.Builder aspect) {
        IntBag entities = world.getAspectSubscriptionManager().get(aspect).getEntities();
        List<Integer> result = new ArrayList<>(entities.size());
        int[] data = entities.getData();
        for (int i = 0, n = entities.size(); i < n; i++) {
            result.add(data[i]);
        }
        return result;
    }

    private static float clamp01(float v) {
        if (v < 0f) return 0f;
        if (v > 1f) return 1f;
        return v;
    }

    private static float fallbackIfNaN(float v, float fallback) {
        return Float.isNaN(v) ? fallback : v;
    }

    private void publishAmbient(SceneMeta m) {
        EventFlow.i().publish(new EventFlow.SceneAmbientMulChanged(
                m.ambientMulR, m.ambientMulG, m.ambientMulB, MY_TAG
        ));
    }
}
