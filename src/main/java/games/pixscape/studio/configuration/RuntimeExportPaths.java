package games.pixscape.studio.configuration;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.JsonValue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

public final class RuntimeExportPaths {
    private RuntimeExportPaths() {
    }

    public static Path userRootPath(ProjectConfig cfg) {
        if (cfg == null || cfg.exportRootPathDir == null || cfg.exportRootPathDir.isBlank()) {
            return null;
        }
        return userRootPath(Path.of(cfg.exportRootPathDir));
    }

    public static Path userRootPath(Path configuredExportRoot) {
        if (configuredExportRoot == null) {
            return null;
        }
        Path normalized = configuredExportRoot.normalize();
        Path fileName = normalized.getFileName();
        if (fileName != null && RuntimeExport.RUNTIME_DIR_NAME.equals(fileName.toString())) {
            Path parent = normalized.getParent();
            if (parent != null) {
                return parent;
            }
        }
        return normalized;
    }

    public static Path runtimeRootPath(ProjectConfig cfg) {
        Path userRoot = userRootPath(cfg);
        return userRoot != null ? userRoot.resolve(RuntimeExport.RUNTIME_DIR_NAME) : null;
    }

    /** Used by the save guard and checked again before either player can reuse the export. */
    public static boolean matchesPreviewExport(ProjectConfig cfg, Path runtimeRoot, JsonValue project) throws IOException {
        String scene = cfg.getCurrentSceneName();
        if (project == null || !project.isObject()
                || !RuntimeExport.RUNTIME_PROJECT_KIND.equals(project.getString("projectKind", null))
                || cfg.projectFileName == null || !cfg.projectFileName.equals(project.getString("projectFileName", null))
                || scene == null || !scene.equals(project.getString("currentSceneName", null))) {
            return false;
        }
        String location = project.getString("runtimeRootDir", null);
        return location != null && !location.isBlank() && Files.isSameFile(runtimeRoot, Path.of(location));
    }

    public static FileHandle userRootFileHandle(ProjectConfig cfg) {
        Path userRoot = userRootPath(cfg);
        return userRoot != null ? new FileHandle(userRoot.toFile()) : null;
    }

    public static String normalizeExportRootPath(String exportRootPath) {
        if (exportRootPath == null || exportRootPath.isBlank()) {
            return exportRootPath;
        }
        try {
            return userRootPath(Path.of(exportRootPath)).toString();
        } catch (InvalidPathException ex) {
            return exportRootPath;
        }
    }
}
