package games.pixscape.studio.ui.property.entityproperties.physics;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisTable;
import games.pixscape.runtime.component.physics.PhysicsWeldJointComponent;
import games.pixscape.studio.service.physics.PhysicsJointPropertyService;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.EditWeldJointCommand;
import games.pixscape.studio.ui.widget.FloatField;

public final class WeldJointPropertiesPanel extends JointTypeProperties {

    private final World world;
    private final ComponentMapper<PhysicsWeldJointComponent> mWeld;
    private final HistoryManager history;

    private final FloatField referenceAngleField;
    private final FloatField frequencyField;
    private final FloatField dampingField;

    public WeldJointPropertiesPanel(World world, HistoryManager history) {
        this.world = world;
        this.mWeld = world.getMapper(PhysicsWeldJointComponent.class);
        this.history = history;

        referenceAngleField = new JointFloatField(world, this::readReferenceAngleDeg, this::isWeldJoint).setDisplayDecimals(3);
        referenceAngleField.setApplier((jid, v) -> setWeld(jid, "referenceAngleRad", PhysicsJointPropertyService.radians(v)));

        frequencyField = new JointFloatField(world, this::readFrequency, this::isWeldJoint).setDisplayDecimals(3);
        frequencyField.setApplier((jid, v) -> setWeld(jid, "frequencyHz", v));

        dampingField = new JointFloatField(world, this::readDampingRatio, this::isWeldJoint).setDisplayDecimals(3);
        dampingField.setApplier((jid, v) -> setWeld(jid, "dampingRatio", v));

        VisTable content = root.content();
        content.left().top();
        content.defaults().left().top().pad(1);

        content.add(new VisLabel("Relative (deg):")).left();
        content.add(referenceAngleField).width(120).left().row();

        content.add(new VisLabel("Frequency (Hz):")).left();
        content.add(frequencyField).width(120).left().row();

        content.add(new VisLabel("Damping ratio:")).left();
        content.add(dampingField).width(120).left().row();
    }

    @Override
    public void refreshFromModel() {
        boolean valid = isWeldJoint(jointEid);
        int bindId = valid ? jointEid : -1;

        referenceAngleField.setEntityId(bindId);
        frequencyField.setEntityId(bindId);
        dampingField.setEntityId(bindId);
    }

    private boolean isWeldJoint(int jointEid) {
        return jointEid >= 0 && mWeld.has(jointEid);
    }

    private void setWeld(int id, String key, Object value) {
        if (history == null || !isWeldJoint(id)) {
            return;
        }
        var before = EditWeldJointCommand.Snapshot.capture(mWeld.get(id));
        EditWeldJointCommand.Snapshot after;
        try {
            after = PhysicsJointPropertyService.weld(before, key, value,
                    PhysicsJointPropertyService.Policy.INSPECTOR);
        } catch (IllegalArgumentException invalid) {
            refreshFromModel();
            return;
        }
        if (!before.sameAs(after)) {
            history.execute(new EditWeldJointCommand(world, history.historyIds(), id, before, after));
        }
        refreshFromModel();
    }

    private float readReferenceAngleDeg(int jointEid) {
        PhysicsWeldJointComponent weld = mWeld.getSafe(jointEid, null);
        return weld != null ? PhysicsJointPropertyService.clockwise(weld.referenceAngleRad) : 0f;
    }

    private float readFrequency(int jointEid) {
        PhysicsWeldJointComponent weld = mWeld.getSafe(jointEid, null);
        return weld != null ? weld.frequencyHz : 0f;
    }

    private float readDampingRatio(int jointEid) {
        PhysicsWeldJointComponent weld = mWeld.getSafe(jointEid, null);
        return weld != null ? weld.dampingRatio : 0f;
    }
}
