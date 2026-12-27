package games.pixscape.studio.ui.property.entityproperties.physics;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.kotcrab.vis.ui.widget.VisCheckBox;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisTable;
import games.pixscape.runtime.component.physics.PhysicsRevoluteJointComponent;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.physics.PhysicsJointPropertyService;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.EditRevoluteJointCommand;
import games.pixscape.studio.ui.widget.CollapsibleVisTable;
import games.pixscape.studio.ui.widget.FloatField;
import games.pixscape.studio.ui.widget.UiBinders;

public final class RevoluteJointPropertiesPanel extends VisTable implements JointSpecificPanel {

    private final World world;
    private final ComponentMapper<PhysicsRevoluteJointComponent> mRev;
    private final HistoryManager history;

    private final CollapsibleVisTable root = new CollapsibleVisTable(true);
    private final VisCheckBox limitEnabledBox;
    private final UiBinders.CheckBoxBinder limitEnabledBinder;
    private final FloatField lowerAngleField;
    private final FloatField upperAngleField;
    private final VisCheckBox motorEnabledBox;
    private final UiBinders.CheckBoxBinder motorEnabledBinder;
    private final FloatField motorSpeedField;
    private final FloatField maxTorqueField;

    private int jointEid = -1;

    public RevoluteJointPropertiesPanel(World world, HistoryManager history) {
        super(true);
        top().left();
        add(root).growX().row();
        this.world = world;
        this.mRev = world.getMapper(PhysicsRevoluteJointComponent.class);
        this.history = history;

        limitEnabledBox = new VisCheckBox("Enable limit");
        limitEnabledBinder = new UiBinders.CheckBoxBinder(
                world,
                limitEnabledBox,
                this::isRevoluteJoint,
                eid -> {
                    PhysicsRevoluteJointComponent r = mRev.getSafe(eid, null);
                    return r != null && r.enableLimit;
                },
                (eid, v) -> setRev(eid, "enableLimit", v)
        );

        lowerAngleField = new JointFloatField(world, this::readLowerAngle, this::isRevoluteJoint).setDisplayDecimals(3);
        lowerAngleField.setApplier((jid, v) -> setRev(jid, "upperAngleRad", PhysicsJointPropertyService.radians(v)));

        upperAngleField = new JointFloatField(world, this::readUpperAngle, this::isRevoluteJoint).setDisplayDecimals(3);
        upperAngleField.setApplier((jid, v) -> setRev(jid, "lowerAngleRad", PhysicsJointPropertyService.radians(v)));

        motorEnabledBox = new VisCheckBox("Enable motor");
        motorEnabledBinder = new UiBinders.CheckBoxBinder(
                world,
                motorEnabledBox,
                this::isRevoluteJoint,
                eid -> {
                    PhysicsRevoluteJointComponent r = mRev.getSafe(eid, null);
                    return r != null && r.enableMotor;
                },
                (eid, v) -> setRev(eid, "enableMotor", v)
        );

        motorSpeedField = new JointFloatField(world, this::readMotorSpeed, this::isRevoluteJoint).setDisplayDecimals(3);
        motorSpeedField.setApplier((jid, v) -> setRev(jid, "motorSpeedRad", PhysicsJointPropertyService.radians(v)));

        maxTorqueField = new JointFloatField(world, this::readMaxTorque, this::isRevoluteJoint).setDisplayDecimals(3);
        maxTorqueField.setApplier((jid, v) -> setRev(jid, "maxMotorTorque", v));

        VisTable content = root.content();
        content.left().top();
        content.defaults().left().top().pad(1);
        content.add(limitEnabledBox).left().colspan(2).row();
        content.add(new VisLabel("Min (deg)")).left();
        content.add(lowerAngleField).width(120).left().row();
        content.add(new VisLabel("Max (deg)")).left();
        content.add(upperAngleField).width(120).left().row();
        content.add(motorEnabledBox).left().colspan(2).row();
        content.add(new VisLabel("Speed (deg/s)")).left();
        content.add(motorSpeedField).width(120).left().row();
        content.add(new VisLabel("Max torque:")).left();
        content.add(maxTorqueField).width(120).left().row();
    }

    @Override
    public void setJointEid(int jointEid) {
        this.jointEid = jointEid;
    }

    @Override
    public void refreshFromModel() {
        boolean valid = isRevoluteJoint(jointEid);
        int bindId = valid ? jointEid : -1;
        limitEnabledBinder.setEntityId(bindId);
        lowerAngleField.setEntityId(bindId);
        upperAngleField.setEntityId(bindId);
        motorEnabledBinder.setEntityId(bindId);
        motorSpeedField.setEntityId(bindId);
        maxTorqueField.setEntityId(bindId);
    }

    private boolean isRevoluteJoint(int jointEid) {
        return jointEid >= 0 && mRev.has(jointEid);
    }

    private void setRev(int jointEid, String key, Object value) {
        if (history == null || jointEid < 0 || !mRev.has(jointEid)
                || value instanceof Float number && !Float.isFinite(number)) {
            return;
        }
        var before = EditRevoluteJointCommand.Snapshot.capture(mRev.get(jointEid));
        var after = PhysicsJointPropertyService.revolute(before, key, value,
                PhysicsJointPropertyService.Policy.INSPECTOR);
        executeIfMeaningful(new EditRevoluteJointCommand(world, history.historyIds(), jointEid, before, after));
    }

    private void executeIfMeaningful(Command command) {
        if (command == null) return;
        if (command instanceof HistoryManager.SupportsNoop supportsNoop && supportsNoop.isNoop()) return;
        history.execute(command);
        refreshFromModel();
    }

    private float readLowerAngle(int jointEid) {
        PhysicsRevoluteJointComponent rev = mRev.getSafe(jointEid, null);
        return rev != null ? PhysicsJointPropertyService.clockwise(rev.upperAngleRad) : 0f;
    }

    private float readUpperAngle(int jointEid) {
        PhysicsRevoluteJointComponent rev = mRev.getSafe(jointEid, null);
        return rev != null ? PhysicsJointPropertyService.clockwise(rev.lowerAngleRad) : 0f;
    }

    private float readMotorSpeed(int jointEid) {
        PhysicsRevoluteJointComponent rev = mRev.getSafe(jointEid, null);
        return rev != null ? PhysicsJointPropertyService.clockwise(rev.motorSpeedRad) : 0f;
    }

    private float readMaxTorque(int jointEid) {
        PhysicsRevoluteJointComponent rev = mRev.getSafe(jointEid, null);
        return rev != null ? rev.maxMotorTorque : 0f;
    }
}
