package games.pixscape.studio.automation;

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
