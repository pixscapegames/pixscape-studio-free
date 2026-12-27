package games.pixscape.studio.service.gameobject;

import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.Json;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.studio.history.initializer.GenericEntityInitializer;
import games.pixscape.studio.scene.SceneEditorContext;

import java.util.LinkedHashMap;
import java.util.Map;

/** Authored state and both native identities. Renderer bindings and playback clocks are derived. */
public record InstanceState(Map<Integer, Binding> bindings, boolean forward) {
    public record Binding(long history, int parent, String source, String authored) {}

    public static InstanceState capture(SceneEditorContext context, IntArray entities) {
        var world = context.world();
        var ids = context.identityRegistry();
        var history = context.historyManager().historyIds();
        var bindings = new LinkedHashMap<Integer, Binding>();
        var json = new Json();
        for (int i = 0; i < entities.size; i++) {
            int id = entities.get(i);
            int stable = ids.getStableId(id);
            long key = history.historyIdOfEntity(id);
            if (stable <= 0 || ids.findByStableId(stable) != id || bindings.containsKey(stable)
                    || key <= 0 || history.entityOfHistoryId(key) != id) {
                throw new IllegalStateException("Missing instance identity.");
            }
            var group = world.getMapper(GameObjectComponent.class).getSafe(id, null);
            var member = world.getMapper(GameObjectMemberComponent.class).getSafe(id, null);
            var capture = new GenericEntityInitializer(world);
            capture.syncFrom(id);
            var data = capture.toSnapshotData(0);
            data.materialTextureHandle = 0;
            data.materialDebugAtlasTag = null;
            data.assetRefAtlasTag = null;
            data.textureU1 = data.textureV1 = data.textureU2 = data.textureV2 = 0;
            data.texturePixW = data.texturePixH = 0;
            data.textureValid = false;
            data.animationFrame = -1;
            data.animationStateTime = 0;
            var authored = json.toJson(data) + json.toJson(capture.copyCapturedPointLight())
                    + json.toJson(capture.copyCapturedConeLight());
            bindings.put(stable, new Binding(key, member == null ? -1 : member.parentStableId,
                    group == null ? null : group.sourceAssetId == null ? "" : group.sourceAssetId, authored));
        }
        return new InstanceState(Map.copyOf(bindings), context.sceneMeta().forwardLighting);
    }

    /** Undo is a cold deletion boundary. Reject a new child or outside joint incident on the instance. */
    public boolean matches(SceneEditorContext context) {
        var ids = context.identityRegistry();
        var entities = new IntArray();
        for (int stable : bindings.keySet()) {
            int id = ids.findByStableId(stable);
            if (id < 0) {
                return false;
            }
            entities.add(id);
        }
        if (!equals(capture(context, entities))) {
            return false;
        }
        var world = context.world();
        var all = new IntArray();
        ids.collectIndexedEntityIds(all);
        for (int i = 0; i < all.size; i++) {
            int id = all.get(i);
            if (bindings.containsKey(ids.getStableId(id))) {
                continue;
            }
            var member = world.getMapper(GameObjectMemberComponent.class).getSafe(id, null);
            var joint = world.getMapper(PhysicsJointComponent.class).getSafe(id, null);
            if (member != null && bindings.containsKey(member.parentStableId)
                    || joint != null && (bindings.containsKey(ids.getStableId(joint.aEid))
                    || bindings.containsKey(ids.getStableId(joint.bEid)))) {
                return false;
            }
        }
        return true;
    }

    public boolean removed(SceneEditorContext context) {
        return bindings.entrySet().stream().allMatch(entry -> context.identityRegistry().findByStableId(entry.getKey()) < 0
                && context.historyManager().historyIds().entityOfHistoryId(entry.getValue().history) < 0);
    }
}
