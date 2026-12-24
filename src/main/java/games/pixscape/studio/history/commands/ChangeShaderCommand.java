package games.pixscape.studio.history.commands;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.utils.Array;
import games.pixscape.runtime.component.RenderMaterialComponent;
import games.pixscape.runtime.component.ShaderFloatParam;
import games.pixscape.runtime.component.ShaderParamsComponent;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;

public final class ChangeShaderCommand implements Command, PreExecutionNoopCommand {
    private final World world;
    private final HistoryIdRegistry ids;
    private final long historyId;
    private final int beforeIdx;
    private final int afterIdx;

    private final ComponentMapper<RenderMaterialComponent> mMat;
    private final ComponentMapper<ShaderParamsComponent> mShaderParams;
    private final DirtyTrackerSystem dirtyTracker;
    private final Array<ShaderFloatParam> beforeFloats;
    private final boolean hadParameters;

    public ChangeShaderCommand(World world, HistoryIdRegistry ids, int entityId, int afterIdx) {
        this.world = world;
        this.ids = ids;
        this.mMat = world.getMapper(RenderMaterialComponent.class);
        this.beforeIdx = mMat.get(entityId).shaderIdx;
        this.afterIdx = afterIdx;
        this.historyId = isNoop() ? -1 : ids.ensureForEntity(entityId);
        this.mShaderParams = world.getMapper(ShaderParamsComponent.class);
        this.dirtyTracker = world.getSystem(DirtyTrackerSystem.class);
        ShaderParamsComponent existing = mShaderParams.get(entityId);
        hadParameters = existing != null;
        beforeFloats = copy(existing == null ? null : existing.floats);
    }

    @Override
    public boolean isNoop() {
        return beforeIdx == afterIdx;
    }

    @Override
    public void redo() {
        // Absence of overrides selects the registered shader's live defaults.
        applyShader(afterIdx, null, false);
    }

    @Override
    public void undo() {
        applyShader(beforeIdx, beforeFloats, hadParameters);
    }

    private void applyShader(int idx, Array<ShaderFloatParam> values, boolean hasComponent) {
        if (isNoop()) {
            return;
        }
        int entityId = ids.entityOfHistoryId(historyId);
        if (entityId < 0 || !world.getEntityManager().isActive(entityId)
                || ids.historyIdOfEntity(entityId) != historyId || !mMat.has(entityId)) {
            return;
        }
        mMat.get(entityId).shaderIdx = idx;
        if (hasComponent) {
            mShaderParams.create(entityId).floats = copy(values);
        } else if (mShaderParams.has(entityId)) {
            mShaderParams.remove(entityId);
        }
        if (dirtyTracker != null) {
            dirtyTracker.material(entityId);
        }
        EventFlow.i().publish(new EventFlow.MaterialChanged(world, entityId));
    }

    private static Array<ShaderFloatParam> copy(Array<ShaderFloatParam> source) {
        if (source == null) {
            return null;
        }
        Array<ShaderFloatParam> result = ShaderParamsComponent.newShaderFloatArray();
        for (ShaderFloatParam parameter : source) {
            result.add(parameter == null ? null : new ShaderFloatParam(parameter.name, parameter.value));
        }
        return result;
    }

    @Override
    public String label() {
        return "Change shader";
    }
}
