package games.pixscape.studio.service;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.ObjectMap;
import games.pixscape.runtime.configuration.AtlasFilter;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.io.StudioFs;

/**
 * Local cache for Studio tools for standalone textures (orig/images).
 * <p>
 * The runtime must not depend on this concept: standalone textures
 * are packed into atlases before execution.
 */
public final class StandaloneTextureCache {

    private static final ObjectMap<String, Texture> path2tex = new ObjectMap<>();

    private StandaloneTextureCache() {
    }

    public static Texture get(String relPath) {
        if (relPath == null || relPath.isBlank() || StudioFs.DIR_ORIG_IMAGES == null) {
            return null;
        }
        // Both editor creation and visual rebind borrow the same project-relative entry.
        return getOrLoadProjectRelative(StudioFs.DIR_ORIG_IMAGES + "/" + relPath);
    }

    public static Texture getOrLoadProjectRelative(String projectRelPath) {
        if (projectRelPath == null || projectRelPath.isBlank()) return null;

        Texture t = path2tex.get(projectRelPath);
        if (t != null) return t;

        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null || cfg.projectFileName == null || cfg.projectFileName.isBlank()) return null;

        FileHandle file = StudioFs.requireStudioProjectDir(cfg).child(projectRelPath);
        if (!file.exists()) {
            if (Gdx.app != null) {
                Gdx.app.error("StandaloneTextureCache", "Texture file not found: " + file.path());
            }
            return null;
        }
        if (file.isDirectory()) return null;

        t = new Texture(file);
        cfg.sceneFilters().apply(t);
        path2tex.put(projectRelPath, t);
        return t;
    }

    public static void applySceneFilter(AtlasFilter.Pair filter) {
        for (Texture texture : path2tex.values()) {
            filter.apply(texture);
        }
    }

    public static Array<Texture> all() {
        Array<Texture> out = new Array<>(path2tex.size);
        for (ObjectMap.Entry<String, Texture> e : path2tex.entries()) {
            out.add(e.value);
        }
        return out;
    }

    /**
     * Reload borrowed handles in place so existing editor bindings remain usable. Render thread only.
     */
    public static void reloadProjectRelative(java.util.Set<String> paths) {
        FileHandle project = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance());
        for (String path : paths) {
            Texture texture = path2tex.get(path);
            if (texture != null && project.child(path).exists()) {
                texture.load(com.badlogic.gdx.graphics.TextureData.Factory.loadFromFile(project.child(path), null, false));
                ProjectConfig.getInstance().sceneFilters().apply(texture);
            }
        }
    }

    public static void clear(boolean disposeTextures) {
        if (disposeTextures) {
            for (Texture t : path2tex.values()) {
                t.dispose();
            }
        }
        path2tex.clear();
    }
}
