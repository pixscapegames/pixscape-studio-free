package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.helper.InternalAssets;
import games.pixscape.studio.io.StudioIO;

import java.util.HashSet;
import java.util.Set;

/**
 * Shared low-level file projection used by Scene and HUD atlas membership collectors.
 */
final class AtlasInputFileSync {
    private static final String INTERNAL_DIR = "__pixscape_internal__";

    private AtlasInputFileSync() {
    }

    static AtlasInputSyncResult sync(FileHandle projectDir, FileHandle inputDir,
                                     Set<String> requiredProjectRelativePaths) {
        return sync(projectDir, inputDir, requiredProjectRelativePaths, true);
    }

    static AtlasInputSyncResult sync(FileHandle projectDir, FileHandle inputDir,
                                     Set<String> requiredProjectRelativePaths,
                                     boolean failOnMissingSource) {
        return sync(projectDir, inputDir, requiredProjectRelativePaths, failOnMissingSource, false);
    }

    /**
     * HUD workers compare content, including same-size/same-timestamp source replacements.
     */
    static AtlasInputSyncResult sync(FileHandle projectDir, FileHandle inputDir,
                                     Set<String> requiredProjectRelativePaths,
                                     boolean failOnMissingSource, boolean compareContent) {
        return sync(projectDir, inputDir, requiredProjectRelativePaths, failOnMissingSource, compareContent, null);
    }

    static AtlasInputSyncResult sync(FileHandle projectDir, FileHandle inputDir, Set<String> requiredProjectRelativePaths,
                                     boolean failOnMissingSource, boolean compareContent, java.util.function.Consumer<String> replacing) {
        if (projectDir == null) throw new IllegalArgumentException("projectDir is null");
        if (inputDir == null) throw new IllegalArgumentException("inputDir is null");
        Set<String> required = requiredProjectRelativePaths != null
                ? requiredProjectRelativePaths : Set.of();

        inputDir.mkdirs();
        ensureInternalWhitePixel(inputDir);
        int deleted = cleanupUnusedInputFiles(inputDir, requiredFileNames(required), replacing);
        int copied = 0;
        for (String relPath : required) {
            if (relPath == null || relPath.isBlank()) continue;
            FileHandle source = projectDir.child(relPath);
            if (!source.exists() || source.isDirectory()) {
                String message = "Missing atlas input source: " + relPath + ".";
                if (failOnMissingSource) throw new IllegalArgumentException(message);
                if (Gdx.app != null) Gdx.app.error("AtlasInputFileSync", message);
                continue;
            }
            FileHandle dest = inputDir.child(source.name());
            if (compareContent) {
                if (copyChanged(source, dest, replacing)) {
                    copied++;
                }
            } else if (copyIfDifferent(source, dest)) copied++;
        }
        return new AtlasInputSyncResult(deleted > 0 || copied > 0, copied, deleted);
    }

    static boolean copyChanged(FileHandle source, FileHandle dest, java.util.function.Consumer<String> replacing) {
        try {
            if (dest.exists() && java.nio.file.Files.mismatch(
                    source.file().toPath(), dest.file().toPath()) == -1) {
                return false;
            }
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Unable to compare atlas input: " + source, failure);
        }
        if (replacing != null) {
            replacing.accept(dest.name());
        }
        source.copyTo(dest);
        return true;
    }

    static void ensureInternalWhitePixel(FileHandle inputDir) {
        FileHandle whitePixel = inputDir.child(INTERNAL_DIR)
                .child(InternalAssets.WHITE_PIXEL_FILE);
        if (!whitePixel.exists()) InternalAssets.copyWhitePixelTo(whitePixel);
    }

    static boolean copyIfDifferent(FileHandle source, FileHandle dest) {
        return StudioIO.copyIfDifferent(source, dest);
    }

    private static Set<String> requiredFileNames(Set<String> requiredPaths) {
        Set<String> names = new HashSet<>();
        for (String path : requiredPaths) {
            String name = fileName(path);
            if (!name.isBlank() && !names.add(name)) {
                throw new IllegalArgumentException(
                        "Atlas inputs must have unique file names; duplicate: " + name + ".");
            }
        }
        return names;
    }

    private static int cleanupUnusedInputFiles(FileHandle inputDir, Set<String> requiredNames,
                                               java.util.function.Consumer<String> replacing) {
        if (!inputDir.exists()) return 0;
        int deleted = 0;
        for (FileHandle child : inputDir.list()) {
            if (child == null) continue;
            if (child.isDirectory()) {
                if (!INTERNAL_DIR.equals(child.name())) {
                    if (replacing != null) {
                        replacing.accept(child.name());
                    }
                    child.deleteDirectory();
                    deleted++;
                }
            } else if (games.pixscape.studio.io.StudioFs.isImageFile(child.name())
                    && !requiredNames.contains(child.name())) {
                if (replacing != null) {
                    replacing.accept(child.name());
                }
                child.delete();
                deleted++;
            }
        }
        return deleted;
    }

    private static String fileName(String path) {
        if (path == null) return "";
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return slash >= 0 ? path.substring(slash + 1) : path;
    }
}
