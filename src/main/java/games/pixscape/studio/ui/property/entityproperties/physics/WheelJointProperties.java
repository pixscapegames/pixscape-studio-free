package games.pixscape.studio.ui.property.entityproperties.physics;

import com.artemis.ComponentMapper;
import com.artemis.World;
import java.util.Map;
import com.kotcrab.vis.ui.widget.VisCheckBox;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisTable;
import games.pixscape.runtime.component.physics.PhysicsWheelJointComponent;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.physics.PhysicsJointPropertyService;
import games.pixscape.studio.history.commands.EditWheelJointCommand;
import games.pixscape.studio.ui.widget.FloatField;
import games.pixscape.studio.ui.widget.UiBinders;

public final class WheelJointProperties extends JointTypeProperties {

    private final World world;
    private final ComponentMapper<PhysicsWheelJointComponent> mWheel;
    private final HistoryManager history;
    private final FloatField axisXField;
    private final FloatField axisYField;
    private final FloatField frequencyField;
    private final FloatField dampingField;
    private final VisCheckBox motorEnabledBox;
    private final UiBinders.CheckBoxBinder motorEnabledBinder;
    private final FloatField motorSpeedField;
    private final FloatField maxTorqueField;


    public WheelJointProperties(World world, HistoryManager history) {
        this.world = world;
        this.mWheel = world.getMapper(PhysicsWheelJointComponent.class);
        this.history = history;

        axisXField = new JointFloatField(world, this::readAxisX, this::isWheelJoint).setDisplayDecimals(3);
        axisXField.setApplier((jid, v) -> setWheel(jid, "axis", Map.of("x", v, "y", readAxisY(jid))));

        axisYField = new JointFloatField(world, this::readAxisY, this::isWheelJoint).setDisplayDecimals(3);
        axisYField.setApplier((jid, v) -> setWheel(jid, "axis", Map.of("x", readAxisX(jid), "y", v)));

        frequencyField = new JointFloatField(world, this::readFrequency, this::isWheelJoint).setDisplayDecimals(3);
        frequencyField.setApplier((jid, v) -> setWheel(jid, "frequencyHz", v));

        dampingField = new JointFloatField(world, this::readDampingRatio, this::isWheelJoint).setDisplayDecimals(3);
        dampingField.setApplier((jid, v) -> setWheel(jid, "dampingRatio", v));

        motorEnabledBox = new VisCheckBox("Enable motor");
        motorEnabledBinder = new UiBinders.CheckBoxBinder(
                world,
                motorEnabledBox,
                this::isWheelJoint,
                eid -> {
                    PhysicsWheelJointComponent w = mWheel.getSafe(eid, null);
                    return w != null && w.enableMotor;
                },
                (eid, v) -> setWheel(eid, "enableMotor", v)
        );

        motorSpeedField = new JointFloatField(world, this::readMotorSpeed, this::isWheelJoint).setDisplayDecimals(3);
        motorSpeedField.setApplier((jid, v) -> setWheel(jid, "motorSpeedRad", PhysicsJointPropertyService.radians(v)));

        maxTorqueField = new JointFloatField(world, this::readMaxTorque, this::isWheelJoint).setDisplayDecimals(3);
        maxTorqueField.setApplier((jid, v) -> setWheel(jid, "maxMotorTorque", v));

        VisTable content = root.content();
        content.left().top();
        content.defaults().left().top().pad(1);
        content.add(new VisLabel("Axis X:")).left();
        content.add(axisXField).width(120).left().row();
        content.add(new VisLabel("Axis Y:")).left();
        content.add(axisYField).width(120).left().row();
        content.add(new VisLabel("Frequency (Hz):")).left();
        content.add(frequencyField).width(120).left().row();
        content.add(new VisLabel("Damping ratio:")).left();
        content.add(dampingField).width(120).left().row();
        content.add(motorEnabledBox).left().colspan(2).row();
        content.add(new VisLabel("Speed (deg/s):")).left();
        content.add(motorSpeedField).width(120).left().row();
        content.add(new VisLabel("Max motor torque:")).left();
        content.add(maxTorqueField).width(120).left().row();
    }

    @Override
    public void refreshFromModel() {
        boolean valid = isWheelJoint(jointEid);
        int bindId = valid ? jointEid : -1;
        axisXField.setEntityId(bindId);
        axisYField.setEntityId(bindId);
        frequencyField.setEntityId(bindId);
        dampingField.setEntityId(bindId);
        motorEnabledBinder.setEntityId(bindId);
        motorSpeedField.setEntityId(bindId);
        maxTorqueField.setEntityId(bindId);
    }

    private boolean isWheelJoint(int jointEid) {
        return jointEid >= 0 && mWheel.has(jointEid);
    }

    private void setWheel(int id, String key, Object value) {
        if (history == null || !isWheelJoint(id)) {
            return;
        }
        var before = EditWheelJointCommand.Snapshot.capture(mWheel.get(id));
        EditWheelJointCommand.Snapshot after;
        try {
            after = PhysicsJointPropertyService.wheel(before, key, value,
                    PhysicsJointPropertyService.Policy.INSPECTOR);
        } catch (IllegalArgumentException invalid) {
            refreshFromModel();
            return;
        }
        if (!before.sameAs(after)) {
            history.execute(new EditWheelJointCommand(world, history.historyIds(), id, before, after));
        }
        refreshFromModel();
    }

    private float readAxisX(int jointEid) {
        PhysicsWheelJointComponent wheel = mWheel.getSafe(jointEid, null);
        return wheel != null ? wheel.axisX : 0f;
    }

    private float readAxisY(int jointEid) {
        PhysicsWheelJointComponent wheel = mWheel.getSafe(jointEid, null);
        return wheel != null ? wheel.axisY : 0f;
    }

    private float readFrequency(int jointEid) {
        PhysicsWheelJointComponent wheel = mWheel.getSafe(jointEid, null);
        return wheel != null ? wheel.frequencyHz : 0f;
    }

    private float readDampingRatio(int jointEid) {
        PhysicsWheelJointComponent wheel = mWheel.getSafe(jointEid, null);
        return wheel != null ? wheel.dampingRatio : 0f;
    }

    private float readMotorSpeed(int jointEid) {
        PhysicsWheelJointComponent wheel = mWheel.getSafe(jointEid, null);
        return wheel != null ? PhysicsJointPropertyService.clockwise(wheel.motorSpeedRad) : 0f;
    }

    private float readMaxTorque(int jointEid) {
        PhysicsWheelJointComponent wheel = mWheel.getSafe(jointEid, null);
        return wheel != null ? wheel.maxMotorTorque : 0f;
    }
}
