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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

    // Full validation of the directory, including additions. No model content is opened.
    Map<String, ModelStamp> observe() throws IOException {
        Path dir = directory();
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return Map.of();
        }
        try {
            if (java.io.File.separatorChar == '\\') {
                if (!Files.getFileStore(dir).type().equalsIgnoreCase("NTFS") || dir.toString().startsWith("\\\\")) {
                    return null;
                }
                return NtfsModelDirectory.observe(dir);
            }
            if (!dir.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                return null;
            }
            var entries = new HashMap<String, ModelStamp>();
            int count = 0;
            try (var stream = Files.newDirectoryStream(dir)) {
                for (Path path : stream) {
                    limit(++count <= 8192);
                    var name = path.getFileName().toString();
                    if (name.endsWith(GameObjectAsset.EXTENSION)) {
                        var attrs = Files.readAttributes(path, "unix:fileKey,lastModifiedTime,ctime,size,isRegularFile,isDirectory",
                                LinkOption.NOFOLLOW_LINKS);
                        if (Boolean.TRUE.equals(attrs.get("isRegularFile"))) {
                            ModelStamp.add(entries, name, new ModelStamp(attrs.get("fileKey"), attrs.get("lastModifiedTime"),
                                    attrs.get("ctime"), (long) attrs.get("size"), 0));
                        } else if (!Boolean.TRUE.equals(attrs.get("isDirectory"))) {
                            return null;
                        }
                    }
                }
            }
            return Map.copyOf(entries);
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException | LinkageError
                 | IllegalCallerException | SecurityException unavailable) {
            // No reliable change evidence. Reuse nothing, including negative observations.
            return null;
        }
    }

    List<Entry> refresh(Map<String, ModelStamp> current, Map<String, ModelStamp> before,
                        List<Entry> previous) throws IOException {
        var retained = new HashMap<String, Entry>();
        for (var entry : previous) {
            if (!entry.digest().isEmpty() && before.get(entry.name()).equals(current.get(entry.name()))) {
                retained.put(entry.name(), entry);
            }
        }
        var result = new ArrayList<Entry>(current.size());
        for (var item : current.entrySet()) {
            var name = item.getKey();
            var cached = retained.get(name);
            if (cached == null) {
                result.add(inspect(name));
            } else {
                long size = item.getValue().size();
                if (size <= FILE_LIMIT) {
                    limit(size <= remaining);
                    remaining -= (int) size;
                }
                result.add(cached);
            }
        }
        result.sort(Comparator.comparing(Entry::name, ORDER));
        return List.copyOf(result);
    }

    private Entry inspect(String name) {
        try {
            return read(name).entry;
        } catch (IOException inaccessible) {
            return new Entry(name, "", "", "");
        }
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
                    result.add(inspect(name));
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
        String key = identity(before);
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
        if (bytes.length != size || after.size() != size || !key.equals(identity(after))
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

    private static String identity(BasicFileAttributes attributes) {
        return attributes.fileKey() + "/" + attributes.creationTime();
    }

    public static java.io.Closeable pinDirectory(Path path) throws IOException {
        return java.io.File.separatorChar == '\\' ? NtfsModelDirectory.pin(path) : () -> {};
    }

    public static Object publicationKey(Path path, Object identity) throws IOException {
        return java.io.File.separatorChar == '\\' ? List.of(identity, NtfsModelDirectory.identity(path)) : identity;
    }

    public record Encoded(byte[] bytes, GameObjectModel model) {}

    /** Native writer and strict reader use fresh codecs per operation, on detached data only. */
    public static Encoded encode(GameObjectAsset asset) {
        var loader = new games.pixscape.runtime.gameobject.GameObjectAssetLoader();
        String text = loader.toJson(asset);
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        limit(bytes.length <= FILE_LIMIT);
        var decoded = GameObjectModel.load(bytes);
        if (!text.equals(loader.toJson(decoded.asset()))) {
            throw new IllegalArgumentException("The model cannot round-trip through the native writer.");
        }
        return new Encoded(bytes, decoded.model());
    }

    /** Cold creation only. Reserve space for the model and its deferred preview in the reader limits. */
    public void requireRoom(String name, int size) throws IOException {
        limit(size > 0 && size <= FILE_LIMIT);
        var dir = directory();
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        // Reuse A3's fresh directory metadata for sizes. Still check every leaf, including
        // orphan thumbnails and entries that arrived after the observation.
        var stamps = observe();
        int count = 2;
        int models = 1;
        long total = size;
        var model = name + GameObjectAsset.EXTENSION;
        var preview = name + ".preview.png";
        try (var files = Files.newDirectoryStream(dir)) {
            for (var file : files) {
                limit(++count <= 8192);
                String leaf = file.getFileName().toString();
                String key = java.text.Normalizer.normalize(leaf, java.text.Normalizer.Form.NFKC);
                if (model.equalsIgnoreCase(key) || preview.equalsIgnoreCase(key)) {
                    throw new java.nio.file.FileAlreadyExistsException(name);
                }
                if (leaf.endsWith(GameObjectAsset.EXTENSION)) {
                    limit(++models <= 1024 && leaf.length() <= 255 + GameObjectAsset.EXTENSION.length());
                    String base = leaf.substring(0, leaf.length() - GameObjectAsset.EXTENSION.length());
                    var stamp = stamps == null ? null : stamps.get(base);
                    long bytes = stamp == null ? attributes(file).size() : stamp.size();
                    if (bytes <= FILE_LIMIT) {
                        total += bytes;
                        limit(total <= TOTAL_LIMIT);
                    }
                }
            }
        }
    }

    /** Issue a real entry only after a targeted strict read of the final name. */
    public Entry published(String name, String digest) throws IOException {
        var content = read(name);
        if (!digest.equals(content.entry.digest())) {
            throw new IOException("Unexpected model content.");
        }
        GameObjectModel.load(content.bytes);
        verify(content.entry);
        return content.entry;
    }

    public GameObjectModel detail(Entry expected) throws IOException {
        return load(expected).model();
    }

    /** Decode only the verified bytes. Never hand a file path to the instantiator. */
    public GameObjectModel.Decoded load(Entry expected) throws IOException {
        var content = read(expected.name);
        if (!expected.equals(content.entry)) {
            throw new IOException("Stale model.");
        }
        limit(content.bytes != null);
        var result = GameObjectModel.load(content.bytes);
        verify(expected);
        return result;
    }

    public void verify(Entry expected) throws IOException {
        if (!expected.equals(read(expected.name).entry)) {
            throw new IOException("Stale model.");
        }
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
