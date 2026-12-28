package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.hud.HudScreenAssetId;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Worker-side directory observation. A listing is never evidence of document validity. */
public final class HudScreenCatalog {
    private record Stamp(Object key, FileTime created, FileTime modified, long size) {
        Stamp(BasicFileAttributes attributes) {
            this(attributes.fileKey(), attributes.creationTime(), attributes.lastModifiedTime(), attributes.size());
        }
    }

    private record Observation(Path root, Stamp directory, Map<String, Stamp> files) {
    }

    private final Observation observation;
    private final List<String> names;

    private HudScreenCatalog(Observation observation) {
        this.observation = observation;
        var sorted = new ArrayList<>(observation.files.keySet());
        sorted.sort(String::compareTo);
        names = sorted.stream().map(file -> file.substring(0, file.length() - HudScreenAsset.EXTENSION.length())).toList();
    }

    public List<String> names() {
        return names;
    }

    /** Positive and negative lookups are both indexed, including an association outside the page. */
    public boolean contains(String name) {
        return observation.files.containsKey(name + HudScreenAsset.EXTENSION);
    }

    /** Reobserve metadata even on a hit. No file content, decoding or sorting on a warm page. */
    public static HudScreenCatalog read(Path project, HudScreenCatalog previous, Runnable check) throws IOException {
        var current = observe(project, check);
        if (previous != null && previous.observation.equals(current)) {
            return previous;
        }
        var result = new HudScreenCatalog(current);
        if (!current.equals(observe(project, check))) {
            throw new IOException("HUD catalog changed during discovery.");
        }
        return result;
    }

    private static Observation observe(Path project, Runnable check) throws IOException {
        check.run();
        Path root = project.toRealPath();
        if (!Files.isDirectory(root)) {
            throw new IOException("Project unavailable.");
        }
        Path folder = root.resolve(HudScreenAssetId.DIRECTORY);
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(folder, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException empty) {
            return new Observation(root, null, Map.of());
        }
        if (!attributes.isDirectory() || !folder.equals(folder.toRealPath())) {
            throw new IOException("Invalid HUD directory.");
        }
        Map<String, Stamp> files = new HashMap<>();
        Files.walkFileTree(folder, java.util.Set.of(), 1, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attr) {
                check.run();
                String filename = file.getFileName().toString();
                if (attr.isRegularFile() && filename.endsWith(HudScreenAsset.EXTENSION)) {
                    String name = filename.substring(0, filename.length() - HudScreenAsset.EXTENSION.length());
                    String id = HudScreenAssetId.DIRECTORY + "/" + name;
                    try {
                        if (id.equals(HudScreenAssetId.normalize(id))) {
                            files.put(filename, new Stamp(attr));
                        }
                    } catch (IllegalArgumentException invalid) {
                        // This filename cannot be addressed as a logical screen.
                    }
                }
                return FileVisitResult.CONTINUE;
            }
        });
        return new Observation(root, new Stamp(attributes), files);
    }
}
