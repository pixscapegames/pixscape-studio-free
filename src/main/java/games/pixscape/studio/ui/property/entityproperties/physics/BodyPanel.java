package games.pixscape.studio.ui.property.entityproperties.physics;

import com.artemis.Aspect;
import com.artemis.ComponentMapper;
import com.artemis.utils.IntBag;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.utils.Array;
import com.kotcrab.vis.ui.widget.*;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.ui.modal.StudioDialog;
import games.pixscape.studio.service.physics.PhysicsBodyPropertyService;
import games.pixscape.studio.ui.config.CommonLayout;
import games.pixscape.studio.ui.property.entityproperties.EntityPropertiesContext;
import games.pixscape.studio.ui.widget.CollapsibleVisTable;
import games.pixscape.studio.ui.widget.FloatField;
import games.pixscape.studio.ui.widget.UiBinders;

import java.util.Map;

public final class BodyPanel extends CollapsibleWidget {
    private static final Array<String> BODY_TYPES = Array.with("Static", "Kinematic", "Dynamic");
    private static final String EMPTY_SHAPE_SUMMARY = "0 circles • 0 quads • 0 polygons";
    private static final String EMPTY_JOINT_SUMMARY = "0 joints";

    private final EntityPropertiesContext ctx;
    private final ComponentMapper<PhysicsJointComponent> mJointBase;
    private final ComponentMapper<TiledLayerComponent> mTiled;

    private final boolean showRemovalAction;

    private final VisTable root = new VisTable(true);
    private final CollapsibleVisTable detailsBlock = new CollapsibleVisTable(true);

    private final VisSelectBox<String> bodyTypeBox = new VisSelectBox<>();
    private final FloatField gravityScale;
    private final FloatField linearDamping;
    private final FloatField angularDamping;
    private final VisCheckBox fixedRotationBox = new VisCheckBox("Fixed rotation");
    private final VisCheckBox bulletBox = new VisCheckBox("Bullet");
    private final VisCheckBox allowSleepBox = new VisCheckBox("Allow sleep");
    private final VisLabel shapeSummaryLabel = new VisLabel(EMPTY_SHAPE_SUMMARY);
    private final VisLabel jointSummaryLabel = new VisLabel(EMPTY_JOINT_SUMMARY);
    private final VisTextButton editShapesBtn = new VisTextButton("Edit shapes");

    private final UiBinders.SelectBoxBinder<String> bodyTypeBinder;
    private final UiBinders.CheckBoxBinder fixedRotationBinder;
    private final UiBinders.CheckBoxBinder bulletBinder;
    private final UiBinders.CheckBoxBinder allowSleepBinder;

    private int entityId = -1;
    private boolean internalRefresh = false;

    private final int MY_TAG = EventFlow.tag(this);

    private boolean lastHasPhysics = false;
    private String lastShapeSummary = EMPTY_SHAPE_SUMMARY;
    private String lastJointSummary = EMPTY_JOINT_SUMMARY;

    public BodyPanel(EntityPropertiesContext ctx) {
        this(ctx, true);
    }

    public BodyPanel(EntityPropertiesContext ctx, boolean showRemovalAction) {
        super();
        this.ctx = ctx;
        this.showRemovalAction = showRemovalAction;
        this.mJointBase = ctx.world.getMapper(PhysicsJointComponent.class);
        this.mTiled = ctx.world.getMapper(TiledLayerComponent.class);

        editShapesBtn.setColor(CommonLayout.BUTTON_COLOR);

        gravityScale = new FloatField(
                ctx.world,
                eid -> ctx.mPhysBody.get(eid).gravityScale,
                this::hasPhysics, FloatField.finiteValidator(false), null
        ).setDisplayDecimals(2);

        linearDamping = new FloatField(
                ctx.world,
                eid -> ctx.mPhysBody.get(eid).linearDamping,
                this::hasPhysics, FloatField.finiteValidator(false), null
        ).setDisplayDecimals(2);

        angularDamping = new FloatField(
                ctx.world,
                eid -> ctx.mPhysBody.get(eid).angularDamping,
                this::hasPhysics, FloatField.finiteValidator(false), null
        ).setDisplayDecimals(2);

        gravityScale.setApplier((eid, v) ->
                submitBodyEdit(eid, "gravityScale", v));

        linearDamping.setApplier((eid, v) ->
                submitBodyEdit(eid, "linearDamping", v));

        angularDamping.setApplier((eid, v) ->
                submitBodyEdit(eid, "angularDamping", v));

        editShapesBtn.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (internalRefresh || entityId < 0 || !hasPhysics(entityId)) return;

                ctx.physicsSelectionService.focusBody(entityId);
                ctx.physicsSelectionService.clearSelectionOnly();

                EventFlow.i().publish(new EventFlow.FixtureSelectionCleared(MY_TAG));
                refreshFromModel(entityId);
                event.handle();
            }
        });

        setTable(root);
        root.left().top();
        root.defaults().left().top().pad(1);

        VisTable d = detailsBlock.content();
        d.left().top().padTop(5);
        d.defaults().left().top().pad(1);

        d.add(new VisLabel("Type")).width(CommonLayout.LABEL_WIDTH).left();
        d.add(bodyTypeBox).width(CommonLayout.FIELD_WIDTH).left().row();

        d.add(new VisLabel("Gravity scale")).width(CommonLayout.LABEL_WIDTH).left();
        d.add(gravityScale).left().row();

        d.add(new VisLabel("Lin damping")).width(CommonLayout.LABEL_WIDTH).left();
        d.add(linearDamping).left().row();

        d.add(new VisLabel("Ang damping")).width(CommonLayout.LABEL_WIDTH).left();
        d.add(angularDamping).left().row();

        d.add(fixedRotationBox).left().colspan(2).row();
        d.add(bulletBox).left().colspan(2).row();
        d.add(allowSleepBox).left().colspan(2).row();

        d.addSeparator().colspan(2).growX().padTop(2).padBottom(2).row();
        d.add(new VisLabel("Summary")).center().colspan(2).row();

        d.add(new VisLabel("Shapes")).width(CommonLayout.LABEL_WIDTH).left();
        d.add(shapeSummaryLabel).left().growX().row();

        d.add(new VisLabel("Joints")).width(CommonLayout.LABEL_WIDTH).left();
        d.add(jointSummaryLabel).left().growX().row();

        d.addSeparator().colspan(2).growX().padTop(2).padBottom(2).row();

        VisTable actions = new VisTable(true);
        actions.left().top();
        actions.defaults().left().top().padRight(4f);
        actions.add(editShapesBtn).left();

        d.add(actions).center().colspan(2).padTop(4).row();

        root.add(detailsBlock).padLeft(showRemovalAction ? CommonLayout.PAD_LEFT_SUBMENU : 0).growX().left().row();

        detailsBlock.show(false);

        bodyTypeBinder = new UiBinders.SelectBoxBinder<>(
                ctx.world,
                bodyTypeBox,
                this::hasPhysics,
                eid -> BODY_TYPES.get(PhysicsBodyPropertyService.inspect(ctx.world, eid).values().type()),
                (eid, before, after) -> submitBodyEdit(eid, "type",
                        PhysicsBodyPropertyService.typeName(BODY_TYPES.indexOf(after, false)))
        );
        bodyTypeBinder.setItems(BODY_TYPES);

        fixedRotationBinder = new UiBinders.CheckBoxBinder(
                ctx.world,
                fixedRotationBox,
                this::hasPhysics,
                eid -> ctx.mPhysBody.get(eid).fixedRotation,
                (eid, v) -> submitBodyEdit(eid, "fixedRotation", v)
        );

        bulletBinder = new UiBinders.CheckBoxBinder(
                ctx.world,
                bulletBox,
                this::hasPhysics,
                eid -> ctx.mPhysBody.get(eid).bullet,
                (eid, v) -> submitBodyEdit(eid, "bullet", v)
        );

        allowSleepBinder = new UiBinders.CheckBoxBinder(
                ctx.world,
                allowSleepBox,
                this::hasPhysics,
                eid -> ctx.mPhysBody.get(eid).allowSleep,
                (eid, v) -> submitBodyEdit(eid, "allowSleep", v)
        );
    }

    public void setEntityId(int entityId) {
        this.entityId = entityId;
        gravityScale.setEntityId(entityId);
        linearDamping.setEntityId(entityId);
        angularDamping.setEntityId(entityId);
        refreshFromModel(entityId);
    }

    @Override
    public void act(float delta) {
        super.act(delta);
        if (entityId < 0 || internalRefresh) return;

        boolean has = hasPhysics(entityId);
        String shapeSummary = buildShapeSummary(entityId);
        String jointSummary = buildJointSummary(entityId);

        if (has != lastHasPhysics
                || !shapeSummary.equals(lastShapeSummary)
                || !jointSummary.equals(lastJointSummary)) {
            refreshFromModel(entityId);
        }
    }

    public void addBody() {
        if (ctx.sceneMeta == null || !ctx.sceneMeta.physicsEnabled || entityId < 0 || hasPhysics(entityId)) {
            return;
        }
        if (ctx.document == null || ctx.document.bodies() == null) {
            return;
        }
        try {
            var service = ctx.document.bodies();
            service.apply(service.prepareAdd(entityId, PhysicsBodyComponent.DYNAMIC));
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            report(rejected);
        }
        refreshFromModel(entityId);
    }

    private void report(RuntimeException rejected) {
        if (getStage() != null) {
            com.kotcrab.vis.ui.util.dialog.Dialogs.showOKDialog(getStage(), "Cannot edit Body", rejected.getMessage());
        }
    }

    public boolean canRemoveBody() {
        return showRemovalAction && !internalRefresh && entityId >= 0 && hasPhysics(entityId)
                && ctx.document != null && ctx.document.bodies() != null && !hasLinkedShape(entityId);
    }

    public void removeBody() {
        if (!canRemoveBody() || getStage() == null) {
            return;
        }
        var service = ctx.document.bodies();
        try {
            var plan = service.prepareRemove(entityId);
            var dialog = new StudioDialog("Remove Physics Body") {
                @Override
                protected void result(Object answer) {
                    if (Boolean.TRUE.equals(answer) && entityId == plan.entity() && service == ctx.document.bodies()) {
                        setModal(false);
                        try {
                            service.apply(plan);
                        } catch (IllegalArgumentException | IllegalStateException rejected) {
                            report(rejected);
                        }
                        refreshFromModel(entityId);
                    }
                }
            };
            long indirect = plan.graph().joints().stream().filter(j -> j.affected() && !j.direct()).count();
            dialog.setName("remove-physics-dialog");
            dialog.text("Remove this Body and " + plan.sources().size() + " shapes?\n"
                    + "Joints removed: " + plan.graph().affected() + " (including " + indirect + " indirect Gear).\n"
                    + "The actor and its children will stay. Undo restores the physics.");
            dialog.button("Cancel", false);
            dialog.button("Remove", true);
            dialog.closeOnEscape();
            dialog.setModal(true);
            dialog.show(getStage());
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            report(rejected);
        }
    }

    private void refreshFromModel(int eid) {
        internalRefresh = true;
        try {
            boolean has = hasPhysics(eid);



            detailsBlock.show(has);

            bodyTypeBinder.setEntityId(eid);
            bodyTypeBox.setDisabled(mTiled.has(eid));
            fixedRotationBinder.setEntityId(eid);
            bulletBinder.setEntityId(eid);
            allowSleepBinder.setEntityId(eid);

            gravityScale.setEntityId(eid);
            linearDamping.setEntityId(eid);
            angularDamping.setEntityId(eid);

            String shapeSummary = buildShapeSummary(eid);
            String jointSummary = buildJointSummary(eid);

            shapeSummaryLabel.setText(shapeSummary);
            jointSummaryLabel.setText(jointSummary);

            editShapesBtn.setDisabled(!canAddShape(eid));

            lastHasPhysics = has;
            lastShapeSummary = shapeSummary;
            lastJointSummary = jointSummary;
        } finally {
            internalRefresh = false;
        }
        invalidateHierarchy();
    }

    private boolean hasPhysics(int eid) {
        return eid >= 0 && ctx.mPhysBody.has(eid);
    }

    private boolean canAddShape(int eid) {
        return hasPhysics(eid);
    }

    private String buildShapeSummary(int eid) {
        PhysicsShapesComponent fixtures = ctx.mPhysFixtures.getSafe(eid, null);
        if (fixtures == null || fixtures.shapes == null || fixtures.shapes.size == 0) {
            return EMPTY_SHAPE_SUMMARY;
        }

        int circles = 0;
        int quads = 0;
        int polygons = 0;

        for (int i = 0, n = fixtures.shapes.size; i < n; i++) {
            PhysicsShapeData f = fixtures.shapes.get(i);
            if (f == null) continue;
            int shapeType = f.spatialBlockId > 0
                    ? PhysicsGeometryData.SHAPE_POLYGON
                    : f.geometry != null
                    ? f.geometry.shapeType
                    : -1;
            if (shapeType == PhysicsGeometryData.SHAPE_CIRCLE) circles++;
            else if (shapeType == PhysicsGeometryData.SHAPE_BOX) quads++;
            else if (shapeType == PhysicsGeometryData.SHAPE_POLYGON) polygons++;
        }

        return circles + " circles • " + quads + " quads • " + polygons + " polygons";
    }

    private boolean hasLinkedShape(int eid) {
        PhysicsShapesComponent fixtures = ctx.mPhysFixtures.getSafe(eid, null);
        if (fixtures == null || fixtures.shapes == null) return false;
        for (int i = 0; i < fixtures.shapes.size; i++) {
            PhysicsShapeData shape = fixtures.shapes.get(i);
            if (shape != null && shape.spatialBlockId > 0) return true;
        }
        return false;
    }

    private String buildJointSummary(int eid) {
        return countJoints(eid) + " joints";
    }

    private int countJoints(int bodyEid) {
        if (bodyEid < 0) {
            return 0;
        }
        var sync = ctx.world.getSystem(games.pixscape.runtime.system.Box2dSyncSystem.class);
        if (sync != null) {
            var direct = sync.jointDependencies().jointsForBody(bodyEid);
            return direct == null ? 0 : direct.size;
        }

        IntBag bag = ctx.world.getAspectSubscriptionManager()
                .get(Aspect.all(PhysicsJointComponent.class))
                .getEntities();

        int[] data = bag.getData();
        int count = 0;

        for (int i = 0, n = bag.size(); i < n; i++) {
            int jointEid = data[i];
            PhysicsJointComponent base = mJointBase.getSafe(jointEid, null);
            if (base == null) continue;
            if (base.aEid == bodyEid || base.bEid == bodyEid) count++;
        }
        return count;
    }

    private void submitBodyEdit(int eid, String property, Object value) {
        if (!internalRefresh && hasPhysics(eid)) {
            PhysicsBodyPropertyService.apply(ctx.world, ctx.history, eid, Map.of(property, value),
                    PhysicsBodyPropertyService.Policy.INSPECTOR);
        }
    }
}
