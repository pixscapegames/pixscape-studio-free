package games.pixscape.studio.service.gameobject;

import games.pixscape.runtime.gameobject.GameObjectAsset;

import java.io.IOException;
import java.util.Map;

/** An observation, never a substitute for checking the bytes of a targeted model. */
record ModelStamp(Object key, Object modified, Object changed, long size, int flags) {
    static void add(Map<String, ModelStamp> entries, String leaf, ModelStamp stamp) throws IOException {
        String name = leaf.substring(0, leaf.length() - GameObjectAsset.EXTENSION.length());
        GameObjectInspection.limit(entries.size() < 1024 && name.length() <= 255);
        if (stamp.key == null || stamp.changed == null || entries.putIfAbsent(name, stamp) != null) {
            throw new IOException("Ambiguous directory observation.");
        }
    }
}
