package games.pixscape.studio.configuration;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.Json;
import games.pixscape.runtime.helper.RuntimeFs;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.runtimeavailability.SceneHudRuntimeExport;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/** One complete delivery. No assumptions about the editor atlas, timestamps or the previous process. */
public record RuntimeDelivery(Path project, Path target, String documents, Map<Path, String> inputs,
                              Map<Path, String> output) {
    public static RuntimeDelivery inspect(ProjectConfig config, FileHandle project, FileHandle root,
                                          RuntimeExport.Documents documents) {
        Path author = project.file().toPath().toAbsolutePath().normalize();
        Path target = root.child(RuntimeExport.RUNTIME_DIR_NAME).file().toPath().toAbsolutePath().normalize();
        var sources = new HashMap<Path, String>();
        for (String name : new String[]{StudioFs.FILE_ASSETS_JSON, RuntimeFs.FILE_TILE_ANIMATIONS_JSON,
            StudioFs.withExt(config.projectFileName, StudioFs.EXT_JSON), StudioFs.DIR_GAME_OBJECTS,
            StudioFs.DIR_SCENES, "hud", "orig"}) {
            collect(author, author.resolve(name), sources);
        }
        var json = new Json();
        json.setUsePrototypes(false);
        String version = json.toJson(config) + json.toJson(documents.scenes()) + json.toJson(documents.models());
        version += SceneHudRuntimeExport.sourceStamp(project, config, documents.hud());
        return new RuntimeDelivery(author, target, version, Map.copyOf(sources), files(target));
    }

    public boolean matches(RuntimeDelivery previous) {
        if (previous == null || !project.equals(previous.project) || inputs.size() >= previous.inputs.size()) {
            return equals(previous);
        }
        var checked = new HashMap<>(inputs);
        previous.inputs.keySet().forEach(path -> include(checked, path));
        return new RuntimeDelivery(project, target, documents, checked, output).equals(previous);
    }

    private void include(Map<Path, String> sources, Path relative) {
        if (sources.containsKey(relative)) {
            return;
        }
        Path file = project.resolve(relative);
        if (relative.isAbsolute() || !file.startsWith(project) || Files.isDirectory(file)) {
            throw new IllegalArgumentException("Cannot verify WORLD source: " + file);
        }
        collect(project, file, sources);
        // An absent direct particle image can later take priority over the orig/images fallback.
        sources.putIfAbsent(relative, "");
    }

    public RuntimeDelivery publish(ProjectConfig config, FileHandle author, FileHandle root,
                                   RuntimeExport.Documents documents, RuntimeDelivery previous, Runnable check) {
        if (matches(previous)) {
            check.run();
            return previous;
        }
        var owned = previous != null && previous.target.equals(target) && previous.project.equals(project)
            && previous.output.equals(output);
        if (documents == RuntimeExport.Documents.SAVED && previous != null && previous.target.equals(target)
            && !owned && !output.isEmpty()) {
            throw new com.badlogic.gdx.utils.GdxRuntimeException("Export files changed outside Studio: " + target);
        }
        var candidateFiles = new HashMap<Path, String>();
        var sources = new HashMap<>(inputs);
        RuntimeExport.exportRuntime(config, author, root, documents, path -> include(sources, Path.of(path).normalize()), candidate -> {
            check.run();
            var prepared = new RuntimeDelivery(project, target, this.documents, sources, output);
            if (!inspect(config, author, root, documents).matches(prepared)) {
                throw new com.badlogic.gdx.utils.GdxRuntimeException("Sources or destination changed during export. Retry.");
            }
            candidateFiles.putAll(files(candidate.file().toPath()));
            if (!owned) {
                for (Path existing : output.keySet()) {
                    if (!candidateFiles.containsKey(existing)) {
                        throw new com.badlogic.gdx.utils.GdxRuntimeException("Unrecognized file in export folder: " + existing);
                    }
                }
            }
        });
        return new RuntimeDelivery(project, target, this.documents, Map.copyOf(sources), Map.copyOf(candidateFiles));
    }

    public static Map<Path, String> files(Path directory) {
        var result = new HashMap<Path, String>();
        collect(directory, directory, result);
        return Map.copyOf(result);
    }

    private static void collect(Path root, Path start, Map<Path, String> result) {
        if (Files.notExists(start, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            Files.walkFileTree(start, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (attrs.isOther() || !dir.toRealPath().equals(dir.toAbsolutePath().normalize())) {
                        throw new IOException("Unexpected directory alias " + dir);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (!attrs.isRegularFile() || attrs.isOther()) {
                        throw new IOException("Unexpected link or special file " + file);
                    }
                    try (var stream = new DigestInputStream(Files.newInputStream(file), digest)) {
                        stream.transferTo(OutputStream.nullOutputStream());
                    }
                    result.put(root.relativize(file), HexFormat.of().formatHex(digest.digest()));
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException failure) {
            throw new com.badlogic.gdx.utils.GdxRuntimeException("Cannot verify " + start + ". " + failure.getMessage(), failure);
        } catch (NoSuchAlgorithmException failure) {
            throw new AssertionError(failure);
        }
    }
}
