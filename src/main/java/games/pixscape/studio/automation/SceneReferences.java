package games.pixscape.studio.automation;

import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.studio.scene.SceneEditorContext;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** One namespace per scene attachment and handle type. Never allocate a model identity. */
final class SceneReferences {
    private final Map<Integer, String> byStable = new HashMap<>();
    private final Map<String, Integer> byRef = new HashMap<>();

    private final Map<Integer, Long> layerHistory = new HashMap<>();

    private final IntConsumer expiry = this::remove;
    private final Consumer<String> onRemove;

    SceneReferences() {
        this(null);
    }

    SceneReferences(SceneEditorContext context) {
        this(context, null);
    }

    SceneReferences(SceneEditorContext context, Consumer<String> onRemove) {
        this.onRemove = onRemove;
        if (context != null) {
            context.observeReferenceExpiry(expiry);
        }
    }

    void clear() {
        layerHistory.clear();
        joints.clear();
        byJointRef.clear();
        byStable.clear();
        byRef.clear();
    }

    void remove(int stable) {
        layerHistory.remove(stable);
        String ref = byStable.remove(stable);
        if (ref != null) {
            byRef.remove(ref);
            if (onRemove != null) {
                onRemove.accept(ref);
            }
        }
    }

    String issue(int stable) {
        StudioAutomation.require(stable > 0, "INVALID_REFERENCE");
        return byStable.computeIfAbsent(stable, key -> {
            String ref = StudioAutomation.reference();
            byRef.put(ref, key);
            return ref;
        });
    }

    // Native joints can lack both a stable ID and (after loading) a history binding.
    // In that case issue a read handle for this component in this revision only.
    private record Joint(String ref, int entity, long history, java.lang.ref.WeakReference<PhysicsJointComponent> base) {
        boolean matches(SceneEditorContext context) {
            var world = context.world();
            return world.getEntityManager().isActive(entity)
                    && world.getMapper(PhysicsJointComponent.class).has(entity)
                    && base.refersTo(world.getMapper(PhysicsJointComponent.class).get(entity))
                    && (history <= 0 || context.historyManager().historyIds().historyIdOfEntity(entity) == history)
                    && stable(context, entity) <= 0;
        }
    }

    private long revision = -1;
    private final Map<Integer, Joint> joints = new HashMap<>();
    private final Map<String, Joint> byJointRef = new HashMap<>();

    private void refreshJoints(SceneEditorContext context) {
        long current = context.historyManager().getMutationRevision();
        if (revision != current) {
            joints.clear();
            byJointRef.clear();
            revision = current;
        }
    }

    String issueJoint(SceneEditorContext context, int id) {
        var world = context.world();
        StudioAutomation.require(id >= 0 && world.getEntityManager().isActive(id)
                && world.getMapper(PhysicsJointComponent.class).has(id), "BUSY");
        int key = stable(context, id);
        if (key > 0) {
            return issue(key);
        }
        refreshJoints(context);
        var entry = joints.get(id);
        if (entry == null || !entry.matches(context)) {
            if (entry != null) {
                byJointRef.remove(entry.ref);
            }
            entry = new Joint(StudioAutomation.reference(), id, context.historyManager().historyIds().historyIdOfEntity(id),
                    new java.lang.ref.WeakReference<>(world.getMapper(PhysicsJointComponent.class).get(id)));
            joints.put(id, entry);
            byJointRef.put(entry.ref, entry);
        }
        return entry.ref;
    }

    int resolveJoint(SceneEditorContext context, String ref) {
        refreshJoints(context);
        var entry = byJointRef.get(ref);
        if (entry != null) {
            StudioAutomation.require(entry.matches(context), "INVALID_REFERENCE");
            return entry.entity;
        }
        int id = resolve(context, ref);
        StudioAutomation.require(context.world().getMapper(PhysicsJointComponent.class).has(id), "INVALID_REFERENCE");
        return id;
    }

    String issueLayer(SceneEditorContext context, int key) {
        int id = context.identityRegistry().findByStableId(key);
        long history = context.historyManager().historyIds().historyIdOfEntity(id);
        if (layerHistory.getOrDefault(key, history) != history) {
            remove(key);
        }
        layerHistory.put(key, history);
        return issue(key);
    }

    int resolveLayer(SceneEditorContext context, String ref) {
        int id = resolve(context, ref);
        long history = layerHistory.getOrDefault(resolveKey(ref), -1L);
        StudioAutomation.require(history > 0 && context.historyManager().historyIds().entityOfHistoryId(history) == id,
                "INVALID_REFERENCE");
        return id;
    }

    int resolveKey(String ref) {
        Integer key = byRef.get(ref);
        StudioAutomation.require(key != null, "INVALID_REFERENCE");
        return key;
    }

    int resolve(SceneEditorContext context, String ref) {
        int key = resolveKey(ref);
        int id = context.identityRegistry().findByStableId(key);
        StudioAutomation.require(id >= 0 && stable(context, id) == key, "INVALID_REFERENCE");
        return id;
    }

    static int stable(SceneEditorContext context, int id) {
        if (id < 0 || !context.world().getEntityManager().isActive(id)) {
            return -1;
        }
        var registry = context.identityRegistry();
        int key = registry.getStableId(id);
        return key > 0 && registry.findByStableId(key) == id ? key : -1;
    }
}
