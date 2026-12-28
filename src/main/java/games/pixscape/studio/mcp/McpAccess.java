package games.pixscape.studio.mcp;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** One socket generation. Permissions never change in place. Sessions belong to a single credential. */
final class McpAccess {
    static final String SESSION = "Mcp-Session-Id";
    private final Map<String, byte[]> credentials = new HashMap<>();
    private final Map<String, byte[]> sessions = new ConcurrentHashMap<>();
    private final Map<String, Instant> activity = new ConcurrentHashMap<>();
    private final boolean view;
    private final boolean scene;
    private final boolean assets;
    private volatile boolean closed;

    McpAccess(boolean view, boolean scene, boolean assets) {
        this.view = view;
        this.scene = scene;
        this.assets = assets;
    }

    boolean allows(String tool) {
        return !closed && switch (tool) {
            case "get_scene", "inspect_hud", "inspect_game_object", "inspect_physics", "inspect_tiled_spatial", "list_entities", "get_entity", "get_selection", "list_layers", "list_assets",
                    "list_placeable_assets", "get_editable_properties", "get_viewport", "capture_viewport", "capture_hud" -> true;
            case "frame_entities", "set_viewport" -> view;
            case "open_hud_screen", "set_scene_hud", "edit_hud", "undo_hud", "edit_game_object", "instantiate_game_object", "align_entities", "apply_batch", "create_entity_from_asset", "create_sprite", "create_layer",
                    "delete_entity", "delete_layer", "duplicate_entities", "duplicate_entity", "move_entity",
                    "move_to_layer", "reorder_layer", "select_entities", "set_active_layer", "set_layer_properties",
                    "configure_scene_physics", "edit_physics_body", "edit_physics_joint", "edit_physics_shape", "configure_spatial_actor", "configure_spatial_layer", "configure_tiled_depth", "edit_spatial_volume", "set_properties", "transform_entities", "undo" -> scene;
            case "create_hud_screen", "publish_game_object", "preview_animation_asset", "preview_image_import", "preview_particle_asset",
                    "create_animation_asset", "create_particle_asset", "import_image_asset" -> assets;
            default -> false;
        };
    }

    synchronized void replace(String client, String token) {
        byte[] old = credentials.remove(client);
        if (old != null) {
            sessions.values().removeIf(value -> value == old);
            activity.remove(client);
        }
        if (!closed && token != null) {
            credentials.put(client, ("Bearer " + token).getBytes(StandardCharsets.US_ASCII));
        }
    }

    synchronized byte[] authenticate(String header, String id) {
        if (closed || header == null) {
            return null;
        }
        byte[] actual = header.getBytes(StandardCharsets.US_ASCII);
        for (var entry : credentials.entrySet()) {
            var key = entry.getValue();
            if (MessageDigest.isEqual(key, actual) && (id == null || sessions.get(id) == key)) {
                activity.put(entry.getKey(), Instant.now());
                return key;
            }
        }
        return null;
    }

    Instant activity(String client) {
        return activity.get(client);
    }

    boolean live(String id) {
        return !closed && id != null && sessions.containsKey(id);
    }

    synchronized void bind(String id, byte[] key) {
        if (!closed && credentials.containsValue(key) && id != null) {
            sessions.putIfAbsent(id, key);
        }
    }

    void ended(String id) {
        sessions.remove(id);
    }

    synchronized void close() {
        closed = true;
        credentials.clear();
        sessions.clear();
    }
}

final class SessionResponse extends HttpServletResponseWrapper {
    private final McpAccess access;
    private final byte[] key;

    SessionResponse(HttpServletResponse response, McpAccess access, byte[] key) {
        super(response);
        this.access = access;
        this.key = key;
    }

    @Override
    public void setHeader(String name, String value) {
        if (McpAccess.SESSION.equalsIgnoreCase(name)) {
            access.bind(value, key);
        }
        super.setHeader(name, value);
    }

    @Override
    public void addHeader(String name, String value) {
        if (McpAccess.SESSION.equalsIgnoreCase(name)) {
            access.bind(value, key);
        }
        super.addHeader(name, value);
    }
}
