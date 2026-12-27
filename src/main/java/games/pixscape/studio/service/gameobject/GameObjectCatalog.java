package games.pixscape.studio.service.gameobject;

import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.gameobject.GameObjectAssetId;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

import static games.pixscape.studio.service.gameobject.GameObjectInspection.limit;

/** Worker-side, bounded content snapshots. Discovery fingerprints bytes without decoding models. */
public final class GameObjectCatalog {
    static final Comparator<String> ORDER = String.CASE_INSENSITIVE_ORDER.thenComparing(Comparator.naturalOrder());
    private static final int FILE_LIMIT = 4 * 1024 * 1024;
    private static final int TOTAL_LIMIT = 32 * 1024 * 1024;

    public record Entry(String name, String fileKey, String modified, String digest) {}

    public record Source(String status, String name) {}

    private final Path project;
    private int remaining = TOTAL_LIMIT;

    public GameObjectCatalog(Path project) throws IOException {
        this.project = project.toRealPath();
    }

    private Path directory() throws IOException {
        Path dir = project.resolve(GameObjectAssetId.DIRECTORY);
        if (!Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) {
            var attrs = attributes(dir);
            if (!attrs.isDirectory()) {
                throw new IOException("Invalid catalog directory.");
            }
        }
        return dir;
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink() || attrs.isOther() || !path.equals(path.toRealPath())) {
            throw new IOException("Indirect asset path.");
        }
        return attrs;
    }

    public List<Entry> scan() throws IOException {
        Path dir = directory();
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        List<Entry> result = new ArrayList<>();
        int count = 0;
        try (var stream = Files.newDirectoryStream(dir)) {
            for (var file : stream) {
                limit(++count <= 8192);
                String leaf = file.getFileName().toString();
                if (leaf.endsWith(GameObjectAsset.EXTENSION) && !Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
                    String name = leaf.substring(0, leaf.length() - GameObjectAsset.EXTENSION.length());
                    limit(result.size() < 1024 && name.length() <= 255);
                    try {
                        result.add(read(name).entry);
                    } catch (IOException inaccessible) {
                        result.add(new Entry(name, "", "", ""));
                    }
                }
            }
        }
        result.sort(Comparator.comparing(Entry::name, ORDER));
        return List.copyOf(result);
    }

    private record Content(Entry entry, byte[] bytes) {}

    private Content read(String name) throws IOException {
        if (name.isBlank() || name.contains("/") || name.contains("\\") || name.contains(":")) {
            throw new IOException("Invalid model name.");
        }
        Path path = directory().resolve(name + GameObjectAsset.EXTENSION);
        var before = attributes(path);
        if (!before.isRegularFile()) {
            throw new IOException("Not a regular asset.");
        }
        String key = String.valueOf(before.fileKey());
        String time = before.lastModifiedTime().toString();
        if (before.size() > FILE_LIMIT) {
            return new Content(new Entry(name, key, time, "oversize"), null);
        }
        int size = (int) before.size();
        limit(remaining >= size);
        remaining -= size;
        byte[] bytes;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(size + 1);
        }
        var after = attributes(path);
        if (bytes.length != size || after.size() != size || !key.equals(String.valueOf(after.fileKey()))
                || !before.lastModifiedTime().equals(after.lastModifiedTime())) {
            throw new IOException("Asset changed during inspection.");
        }
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            return new Content(new Entry(name, key, time, digest), bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    public GameObjectModel detail(Entry expected) throws IOException {
        var content = read(expected.name);
        if (!expected.equals(content.entry)) {
            throw new IOException("Stale model.");
        }
        limit(content.bytes != null);
        var result = GameObjectModel.decode(content.bytes);
        if (!expected.equals(read(expected.name).entry)) {
            throw new IOException("Stale model.");
        }
        return result;
    }

    /** File presence only. Resource metadata has already been detached on the Studio thread. */
    public boolean available(GameObjectModel.Resource resource) {
        String relative = resource.location();
        if (relative == null || !relative.startsWith("orig/") || relative.contains("\\") || relative.contains(":")) {
            return false;
        }
        try {
            Path file = project;
            for (String part : relative.split("/")) {
                if (part.isBlank() || part.equals("..") || part.equals(".")) {
                    return false;
                }
                file = file.resolve(part);
                attributes(file);
            }
            if (!resource.type().equals("ANIMATION")) {
                return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(file);
            }
            int examined = 0;
            try (var frames = Files.newDirectoryStream(file)) {
                for (Path frame : frames) {
                    limit(++examined <= 4096);
                    if (frame.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".png")
                            && attributes(frame).isRegularFile() && Files.isReadable(frame)) {
                        return true;
                    }
                }
            }
        } catch (IOException | java.nio.file.InvalidPathException inaccessible) {
            return false;
        }
        return false;
    }

    public Source source(String sourceId) {
        if (sourceId == null) {
            return new Source("SCENE_ONLY", null);
        }
        try {
            String name = GameObjectAssetId.assetName(sourceId);
            if (Files.notExists(directory().resolve(name + GameObjectAsset.EXTENSION), LinkOption.NOFOLLOW_LINKS)) {
                return new Source("MISSING", name);
            }
            var content = read(name);
            limit(content.bytes != null);
            GameObjectModel.decode(content.bytes);
            return new Source("RESOLVED", name);
        } catch (IOException | IllegalArgumentException badSource) {
            return new Source("UNREADABLE", null);
        }
    }
}
