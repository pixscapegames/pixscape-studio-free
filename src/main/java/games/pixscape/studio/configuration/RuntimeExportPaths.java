package games.pixscape.studio.configuration;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.GdxRuntimeException;
import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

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

    /** Validate the current scene as well as the destination at the Preview handoff. */
    public static boolean matchesPreviewExport(ProjectConfig cfg, Path runtimeRoot, JsonValue project) throws IOException {
        String scene = cfg.getCurrentSceneName();
        return matchesDestination(cfg, runtimeRoot, project)
                && scene != null && scene.equals(project.getString("currentSceneName", null));
    }

    private static boolean matchesDestination(ProjectConfig cfg, Path runtimeRoot, JsonValue project) throws IOException {
        if (project == null || !project.isObject()
                || !RuntimeExport.RUNTIME_PROJECT_KIND.equals(project.getString("projectKind", null))
                || cfg.projectFileName == null || !cfg.projectFileName.equals(project.getString("projectFileName", null))) {
            return false;
        }
        String location = project.getString("runtimeRootDir", null);
        return location != null && !location.isBlank() && Files.isSameFile(runtimeRoot, Path.of(location));
    }

    /** Replacement authority is independent of which scene was last played. */
    static void requireDedicatedDestination(ProjectConfig cfg, Path root) {
        Path author = Path.of(cfg.projectDirectoryPath).toAbsolutePath().normalize();
        if (author.startsWith(root) || root.startsWith(author.resolve("orig"))
                || root.startsWith(author.resolve("atlases")) || root.startsWith(author.resolve("scenes"))
                || root.startsWith(author.resolve("gameobjects")) || root.startsWith(author.resolve("hud"))) {
            throw new IllegalArgumentException("Select a dedicated Runtime export directory outside authoring data: " + root);
        }
        try {
            for (Path parent = root; parent != null; parent = parent.getParent()) {
                if (Files.notExists(parent, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                var attributes = Files.readAttributes(parent, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isDirectory() || attributes.isOther() || attributes.isSymbolicLink()) {
                    throw new IllegalArgumentException("Unsafe Runtime directory: " + parent);
                }
            }
            if (Files.notExists(root)) {
                if (Files.isDirectory(root.getParent())) {
                    try (var backups = Files.newDirectoryStream(root.getParent(), ".backup-" + root.getFileName() + "-*")) {
                        if (backups.iterator().hasNext()) {
                            throw new IllegalArgumentException("Check the Runtime backup before replacing " + root);
                        }
                    }
                }
                return;
            }
            Path file = root.resolve(RuntimeExport.PROJECT_JSON);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                var project = new JsonReader().parse(Files.readString(file));
                if (matchesDestination(cfg, root, project)) {
                    return;
                }
            } else {
                try (var entries = Files.list(root)) {
                    if (entries.findAny().isEmpty()) {
                        return;
                    }
                }
            }
            throw new IllegalArgumentException("Runtime directory is not dedicated to this project: " + root);
        } catch (IOException failure) {
            throw new GdxRuntimeException("Cannot verify " + root + ": " + failure.getMessage(), failure);
        }
    }

    /** Automatic replacement has no authority over files outside the generated delivery. */
    static void requireGeneratedContents(Path root, Path candidate) {
        if (Files.notExists(root)) {
            return;
        }
        try (var paths = Files.find(root, Integer.MAX_VALUE, (path, attributes) -> {
            Path proposed = candidate.resolve(root.relativize(path));
            return attributes.isOther() || attributes.isSymbolicLink()
                    || (attributes.isDirectory() ? !Files.isDirectory(proposed) : !Files.isRegularFile(proposed));
        })) {
            var foreign = paths.findFirst();
            if (foreign.isPresent()) {
                throw new IllegalArgumentException("Unrecognized Runtime entry. Move it before Preview: " + foreign.get());
            }
        } catch (IOException | UncheckedIOException failure) {
            throw new GdxRuntimeException("Cannot verify " + root + ": " + failure.getMessage(), failure);
        }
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
