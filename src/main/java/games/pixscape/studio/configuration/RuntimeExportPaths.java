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

    /** Scoped to the replacement dialog. Windows does not supply a directory file key. */
    public record PreviousExport(Path folder, java.nio.file.attribute.FileTime created,
                                 java.nio.file.attribute.FileTime modified, String manifest) {
    }

    public static PreviousExport requireSafeDestination(ProjectConfig cfg, FileHandle studioDir) {
        Path target = runtimeRootPath(cfg).toAbsolutePath().normalize();
        try {
            Path author = studioDir.file().toPath().toRealPath();
            for (Path path : new Path[]{target, target.resolveSibling(".tmp")}) {
                Path existing = path;
                while (Files.notExists(existing, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    existing = existing.getParent();
                }
                Path resolved = existing.toRealPath().resolve(existing.relativize(path));
                if (!resolved.equals(path) || resolved.startsWith(author) || author.startsWith(resolved)) {
                    throw new IllegalStateException("Select a dedicated export folder outside the Studio project. " + path);
                }
            }
            if (Files.notExists(target)) {
                return null;
            }
            try (var files = Files.list(target)) {
                if (files.findAny().isEmpty()) {
                    return null;
                }
            }
            Path manifest = target.resolve(RuntimeExport.PROJECT_JSON);
            String text = Files.readString(manifest);
            JsonValue root = new com.badlogic.gdx.utils.JsonReader().parse(text);
            if (!RuntimeExport.RUNTIME_PROJECT_KIND.equals(root.getString("projectKind", null))
                    || !cfg.projectFileName.equals(root.getString("projectFileName", null))
                    || !Files.isSameFile(target, Path.of(root.getString("runtimeRootDir")))) {
                throw new IllegalStateException("This folder contains another export. " + target);
            }
            var attributes = Files.readAttributes(target, java.nio.file.attribute.BasicFileAttributes.class);
            return new PreviousExport(target, attributes.creationTime(), attributes.lastModifiedTime(), text);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot verify the export folder. " + target, failure);
        }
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
