package games.pixscape.studio.io;

import com.badlogic.gdx.utils.JsonValue;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.tiled.TileChunk;

import java.util.function.Consumer;
import java.util.function.IntConsumer;

/**
 * Logical cell IDs in an authored Scene, before tile animation IDs are expanded to frames.
 */
public final class TiledLayerTileIds {
    private TiledLayerTileIds() {
    }

    public static void forEach(JsonValue scene, IntConsumer consumer) {
        forEach(scene, consumer, null);
    }

    public static void forEach(JsonValue scene, IntConsumer consumer, Consumer<JsonValue> visitComponents) {
        SceneAssetIds.forEachComponents(scene, components -> {
            if (visitComponents != null) {
                visitComponents.accept(components);
            }
            JsonValue tiled = components.get("TiledLayerComponent");
            if (tiled == null) {
                return;
            }
            if (!tiled.isObject()) {
                throw new IllegalArgumentException("Invalid TiledLayerComponent.");
            }
            SceneAssetIds.readIds(tiled.get("tileAssetIds"), "tileAssetIds", consumer);
            JsonValue data = tiled.get("data");
            if (data == null || data.isNull()) {
                return;
            }
            if (!data.isObject()) {
                throw new IllegalArgumentException("Invalid TiledLayerComponent data.");
            }
            SceneAssetIds.readIds(data.get("tileAssetIds"), "tileAssetIds", consumer);
        });
    }

    /** The sparse save representation may still describe a previous edit. */
    public static void forEach(TiledLayerComponent layer, IntConsumer consumer) {
        if (layer.data == null) {
            for (int i = 0; i < layer.tileAssetIds.size; i++) {
                consumer.accept(layer.tileAssetIds.get(i));
            }
            return;
        }
        for (TileChunk chunk : layer.data.getChunks()) {
            for (int y = 0; y < chunk.chunkHeight; y++) {
                for (int x = 0; x < chunk.chunkWidth; x++) {
                    consumer.accept(chunk.get(x, y));
                }
            }
        }
    }
}
