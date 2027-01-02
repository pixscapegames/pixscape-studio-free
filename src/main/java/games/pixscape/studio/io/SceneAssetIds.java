package games.pixscape.studio.io;

import com.badlogic.gdx.utils.JsonValue;

import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Positive asset IDs in a saved field, either a JSON array or a serialized IntArray. */
public final class SceneAssetIds {
    private SceneAssetIds() {
    }

    public static final class InvalidData extends IllegalArgumentException {
        private InvalidData(String message) {
            super(message);
        }
    }

    public static void forEachComponents(JsonValue scene, Consumer<JsonValue> visit) {
        if (scene == null || !scene.isObject()) {
            throw new InvalidData("Expected a Scene object.");
        }
        JsonValue entities = scene.get("entities");
        if (entities == null) {
            return;
        }
        if (!entities.isObject()) {
            throw new InvalidData("Expected a Scene entities object.");
        }
        for (JsonValue entity = entities.child; entity != null; entity = entity.next) {
            if (!entity.isObject()) {
                throw new InvalidData("Invalid Scene entity.");
            }
            JsonValue components = entity.get("components");
            if (components == null) {
                continue;
            }
            if (!components.isObject()) {
                throw new InvalidData("Expected a Scene components object.");
            }
            visit.accept(components);
        }
    }

    public static void forEachClip(JsonValue components, String scene, IntConsumer consumer) {
        JsonValue animation = components.get("AnimationComponent");
        if (animation == null) {
            return;
        }
        String field = "Scene '" + scene + "' animationAssetIds";
        if (!animation.isObject()) {
            throw new InvalidData(field + " requires an AnimationComponent object.");
        }
        readIds(animation.get("animationAssetIds"), field, consumer);
    }

    static void readIds(JsonValue bag, String field, IntConsumer consumer) {
        if (bag == null) {
            return;
        }
        JsonValue items = bag.isArray() ? bag : bag.get("items");
        if (items == null || !items.isArray()) {
            throw new InvalidData("Expected " + field + " items.");
        }
        JsonValue size = bag.isArray() ? null : bag.get("size");
        if (size != null && (!size.isLong() || size.asLong() < 0 || size.asLong() > items.size)) {
            throw new InvalidData("Invalid " + field + " size.");
        }
        int count = size == null ? items.size : size.asInt();
        JsonValue item = items.child;
        for (int i = 0; i < count; i++, item = item.next) {
            if (!item.isLong() || item.asLong() != item.asInt()) {
                throw new InvalidData("Expected an integer at " + field + "[" + i + "].");
            }
            int id = item.asInt();
            if (id > 0) {
                consumer.accept(id);
            }
        }
    }
}
