package games.pixscape.studio.configuration;

import com.badlogic.gdx.utils.Json;
import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;

public final class EditorSettings {
    public int msaaSamples = 8;

    /**
     * Optional process override for Preview only; Scene owns the persisted selection.
     */
    public static Boolean forwardLightingOverride() {
        String mode = System.getProperty("pixscape.lighting");
        if (mode == null) return null;
        if ("forward".equalsIgnoreCase(mode)) return true;
        if ("legacy".equalsIgnoreCase(mode)) return false;
        throw new IllegalArgumentException("pixscape.lighting must be forward or legacy");
    }

    public boolean autoRepackAtlases = true;
    public boolean gridOnTop = false;
    // Logical units. Zero keeps the original first-layout split ratio.
    public int dockLeftWidth;
    public int dockRightWidth;
    public int dockAssetsHeight;
    public com.badlogic.gdx.utils.ObjectMap<String, com.badlogic.gdx.utils.IntArray> hiddenTiledItems =
            new com.badlogic.gdx.utils.ObjectMap<>();
    public String lastProjectPath;
    public ArrayList<String> recentProjectPaths = new ArrayList<>();

    private static EditorSettings INSTANCE;

    private EditorSettings() {
    }

    public static EditorSettings get() {
        if (INSTANCE == null) INSTANCE = new EditorSettings();
        return INSTANCE;
    }

    public static void load() {
        Path dir = Paths.get(System.getProperty("user.home"), ".pixscape-studio");
        Path file = dir.resolve("pixscape-studio.json");
        if (!Files.exists(file)) {
            INSTANCE = new EditorSettings();
            return;
        }

        try {
            String jsonStr = Files.readString(file, StandardCharsets.UTF_8);
            Json json = new Json();
            json.setIgnoreUnknownFields(true);
            JsonValue data = new JsonReader().parse(jsonStr);
            validateDockSize(data, "dockLeftWidth");
            validateDockSize(data, "dockRightWidth");
            validateDockSize(data, "dockAssetsHeight");
            EditorSettings loaded = json.readValue(EditorSettings.class, data);
            INSTANCE = (loaded != null) ? loaded : new EditorSettings();
        } catch (Exception e) {
            // fallback: default settings
            INSTANCE = new EditorSettings();
        }
    }

    // Drop corrupt fields individually so one bad size cannot reset unrelated settings.
    private static void validateDockSize(JsonValue data, String key) {
        JsonValue size = data.get(key);
        if (size != null && (!size.isLong() || size.asLong() < 0 || size.asLong() > 65535)) {
            data.remove(key);
        }
    }

    public static void save() {
        Path dir = Paths.get(System.getProperty("user.home"), ".pixscape-studio");
        Path file = dir.resolve("pixscape-studio.json");

        try {
            Files.createDirectories(dir);

            Json json = new Json();
            json.setIgnoreUnknownFields(true);
            json.setUsePrototypes(false);
            String jsonStr = json.prettyPrint(get());
            byte[] bytes = jsonStr.getBytes(StandardCharsets.UTF_8);

            writeAtomic(file, bytes);

        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    // ---------------------------------------------------------------------
    // Atomic file write (same-dir temp + atomic move)
    // ---------------------------------------------------------------------

    private static void writeAtomic(Path target, byte[] bytes) throws Exception {
        Path dir = target.getParent();
        if (dir == null) throw new IllegalStateException("Target has no parent: " + target);

        Path tmp = dir.resolve(target.getFileName().toString() + ".tmp");
        Path bak = dir.resolve(target.getFileName() + ".bak");

        // 1) write tmp
        try (OutputStream out = Files.newOutputStream(
                tmp,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
        )) {
            out.write(bytes);
            out.flush();
        }

        // 2) best-effort backup of current
        if (Files.exists(target)) {
            try {
                Files.move(target, bak, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(target, bak, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ignored) {
                // backup failed -> continue anyway (better to save than to fail)
            }
        }

        // 3) move tmp -> target (atomic if possible)
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }

    }
}
