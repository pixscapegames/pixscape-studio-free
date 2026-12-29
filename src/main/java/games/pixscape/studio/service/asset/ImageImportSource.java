package games.pixscape.studio.service.asset;

import com.badlogic.gdx.graphics.Pixmap;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.io.AtomicDirectoryPublication;
import games.pixscape.studio.io.StudioFs;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.zip.CRC32;

/** CPU-only validation of one explicitly named input. Never retains decoded images. */
public final class ImageImportSource {
    static final int MAX_BYTES = 32 * 1024 * 1024;
    private final Path directory;
    private final Object key;

    public static final class Rejected extends RuntimeException {
        public Rejected(String code) {
            super(code);
        }
    }

    public ImageImportSource(Path path) throws IOException {
        validateRoot(path);
        directory = path;
        key = directoryKey(directory);
    }

    /** Reusing a listener also reuses its pinned input identity. A path alone is insufficient. */
    public boolean sameDirectory(ImageImportSource other) {
        return other != null && directory.equals(other.directory) && key.equals(other.key);
    }

    public static Path defaultDirectory() {
        return Path.of(StudioFs.STUDIO_HOME_DIR, "mcp-imports").toAbsolutePath();
    }

    public static boolean overlaps(Path directory, Path project) {
        return directory.startsWith(project) || project.startsWith(directory);
    }

    private static void validateRoot(Path path) throws IOException {
        String raw = path.toString();
        if (!path.isAbsolute() || path.getParent() == null || !path.equals(path.normalize())
                || raw.startsWith("\\\\") || raw.startsWith("//")) {
            throw new IOException("Invalid input root");
        }
        if (overlaps(path, defaultDirectory().resolveSibling("mcp"))) {
            throw new IOException("Protected Studio directory");
        }
    }

    /** Only the explicit settings action may create these two fixed, direct children. */
    public static void prepareDefault(Path project) throws IOException {
        Path target = defaultDirectory();
        validateRoot(target);
        if (project != null && overlaps(target, project)) {
            throw new Rejected("INVALID_IMPORT_DIRECTORY");
        }
        Path studio = target.getParent();
        directoryKey(studio.getParent());
        ensureChild(studio);
        ensureChild(target);
    }

    private static void ensureChild(Path child) throws IOException {
        try {
            Files.createDirectory(child);
        } catch (java.nio.file.FileAlreadyExistsException exists) {
            // Validate an existing or concurrently created directory exactly like a new one.
        }
        directoryKey(child);
    }

    static Object directoryKey(Path path) throws IOException {
        // Mapped Windows drives may look like ordinary drive letters.
        if (java.io.File.separatorChar == '\\') {
            try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
                long function = org.lwjgl.system.windows.Kernel32.getLibrary().getFunctionAddress("GetDriveTypeW");
                if (function == 0 || org.lwjgl.system.JNI.callPI(
                        org.lwjgl.system.MemoryUtil.memAddress(stack.UTF16(path.getRoot().toString())), function) != 3) {
                    throw new IOException("Expected a local fixed drive");
                }
            }
        }
        AtomicDirectoryPublication.rejectSymlinks(path);
        if (java.io.File.separatorChar == '\\') {
            Path part = path.getRoot();
            for (Path name : path) {
                part = part.resolve(name);
                // Junctions are reparse points, but Files.isSymbolicLink does not identify all of them.
                int flags = (int) Files.getAttribute(part, "dos:attributes", LinkOption.NOFOLLOW_LINKS);
                if ((flags & 0x400) != 0) {
                    throw new IOException("Redirected directory");
                }
            }
        }
        var stat = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!stat.isDirectory() || !Files.isReadable(path) || !path.toRealPath().equals(path)
                || !localStore(path)) {
            throw new IOException("Invalid directory");
        }
        return identity(stat);
    }

    static Object identity(BasicFileAttributes attributes) {
        // Windows BasicFileAttributes has no file key. File contents are independently hashed.
        return Objects.requireNonNullElse(attributes.fileKey(), attributes.creationTime());
    }

    private static boolean localStore(Path path) throws IOException {
        return switch (Files.getFileStore(path).type().toLowerCase(Locale.ROOT)) {
            case "ntfs", "refs", "apfs", "hfs", "ext2", "ext3", "ext4", "xfs", "btrfs", "zfs",
                    "overlay", "tmpfs", "ufs" -> true;
            default -> false;
        };
    }

    Path inputFile(String file) {
        return directory.resolve(file);
    }

    public void checkProject(Path project) throws IOException {
        if (overlaps(directory, project)
                || !key.equals(directoryKey(directory)) || Files.isSameFile(directory, project)) {
            throw new Rejected("INVALID_IMPORT_DIRECTORY");
        }
    }

    static void name(String value) {
        if (value == null || !value.matches("[\\p{L}\\p{N}_-][\\p{L}\\p{N}_ -]{0,119}") || value.endsWith(" ")
                || value.matches("(?i)CON|PRN|AUX|NUL|COM[0-9¹²³]|LPT[0-9¹²³]|.*__a[0-9]+.*")) {
            throw new Rejected("INVALID_IMAGE_NAME");
        }
    }

    record Image(String file, String name, String extension, String format, int width, int height,
                 int bytes, String hash, Object fileKey) {}

    record Input(Image image, byte[] bytes) {}

    Input read(String file, String requested) throws IOException {
        int dot = file.lastIndexOf('.');
        if (dot <= 0 || !file.substring(dot + 1).matches("(?i)png|jpe?g")) {
            throw new Rejected("INVALID_IMAGE");
        }
        String base = file.substring(0, dot);
        name(base);
        String logical = requested == null ? base : requested;
        name(logical);
        Path path = directory.resolve(file);
        return decode(path, file, logical);
    }

    public static Path catalogPng(Path project, AssetMetaDatabase db, int id, String error) {
        var asset = db.findById(id);
        if (asset == null || !asset.isUserVisible() || asset.type() != AssetType.IMAGE) {
            throw new Rejected(error);
        }
        String relative = asset.sourceRelPath();
        if (relative == null || !relative.startsWith(StudioFs.DIR_ORIG_IMAGES + "/")
                || !relative.toLowerCase(Locale.ROOT).endsWith(".png") || relative.contains("\\")
                || relative.contains(":") || db.sourceOwnerCount(relative) != 1
                || db.findUniqueBySourceRelPath(relative, AssetType.IMAGE) != asset) {
            throw new Rejected(error);
        }
        Path path = project.resolve(relative);
        if (!path.equals(path.normalize()) || !path.startsWith(project.resolve(StudioFs.DIR_ORIG_IMAGES))) {
            throw new Rejected(error);
        }
        return path;
    }

    /** Detached evidence from the existing project source, without retaining its bytes or a texture. */
    public record VerifiedImage(String region, Path source, Object fileKey, long length,
                                java.nio.file.attribute.FileTime modified, String hash) {
        public boolean current(Path path) {
            try {
                var stat = attributes(path);
                return source.equals(path) && fileKey.equals(identity(stat)) && length == stat.size()
                        && modified.equals(stat.lastModifiedTime());
            } catch (IOException | Rejected invalid) {
                return false;
            }
        }
    }

    /** Worker-only. Decode again on confirmation, even when timestamps and lengths are identical. */
    public static VerifiedImage verifyImage(Path source, String region) {
        try {
            var image = decode(source, source.getFileName().toString(), region).image();
            return new VerifiedImage(region, source, image.fileKey(), image.bytes(),
                    attributes(source).lastModifiedTime(), image.hash());
        } catch (IOException | RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid project image.");
        }
    }

    static Input decode(Path path, String file, String logical) throws IOException {
        int dot = file.lastIndexOf('.');
        var before = attributes(path);
        byte[] bytes = bounded(path, MAX_BYTES, before);
        if (!identity(before).equals(identity(attributes(path)))) {
            throw new Rejected("STALE_IMPORT");
        }
        String extension = file.substring(dot + 1);
        String format = extension.equalsIgnoreCase("png") ? "PNG" : "JPEG";
        var size = validateImage(bytes, format);
        return new Input(new Image(file, logical, extension, format, size.width(), size.height(),
                bytes.length, digest(bytes), identity(before)), bytes);
    }

    record Dimensions(int width, int height) {}

    static Dimensions validateImage(byte[] bytes, String format) throws IOException {
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var reader = ImageIO.getImageReadersByFormatName(format).next();
            try {
                reader.setInput(input, true, true);
                reader.addIIOReadWarningListener((source, message) -> {
                    throw new Rejected("INVALID_IMAGE");
                });
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || width > StudioFs.MAX_IMAGE_SIZE || height > StudioFs.MAX_IMAGE_SIZE) {
                    throw new Rejected("IMAGE_SIZE_LIMIT");
                }
                if (format.equals("PNG")) {
                    verifyPng(bytes);
                } else if (bytes[bytes.length - 2] != (byte) 0xff || bytes[bytes.length - 1] != (byte) 0xd9) {
                    throw new Rejected("INVALID_IMAGE");
                }
                reader.read(0).flush();
                var pixels = new Pixmap(bytes, 0, bytes.length);
                try {
                    if (pixels.getWidth() != width || pixels.getHeight() != height) {
                        throw new Rejected("INVALID_IMAGE");
                    }
                } finally {
                    pixels.dispose();
                }
                return new Dimensions(width, height);
            } finally {
                reader.dispose();
            }
        } catch (Rejected refused) {
            throw refused;
        } catch (IOException | RuntimeException invalid) {
            throw new Rejected("INVALID_IMAGE");
        }
    }

    // Some readers accept a truncated stream once all pixel rows have been decoded.
    private static void verifyPng(byte[] bytes) {
        var buffer = ByteBuffer.wrap(bytes);
        buffer.position(8);
        var crc = new CRC32();
        while (buffer.remaining() >= 12) {
            int length = buffer.getInt();
            if (length < 0 || length > buffer.remaining() - 8) {
                break;
            }
            crc.reset();
            crc.update(bytes, buffer.position(), length + 4);
            int type = buffer.getInt();
            buffer.position(buffer.position() + length);
            if ((int) crc.getValue() != buffer.getInt()) {
                break;
            }
            if (type == 0x49454E44 && length == 0 && !buffer.hasRemaining()) {
                return;
            }
        }
        throw new Rejected("INVALID_IMAGE");
    }

    static BasicFileAttributes attributes(Path path) throws IOException {
        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isRegularFile() || !path.toRealPath().equals(path)) {
            throw new Rejected("INVALID_IMPORT_FILE");
        }
        return attrs;
    }

    static byte[] bounded(Path path, int limit) throws IOException {
        return bounded(path, limit, attributes(path));
    }

    static byte[] bounded(Path path, int limit, BasicFileAttributes checked) throws IOException {
        long size = checked.size();
        if (size < 1 || size > limit) {
            throw new Rejected("IMPORT_SIZE_LIMIT");
        }
        var buffer = ByteBuffer.allocate((int) size);
        try (var channel = Files.newByteChannel(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) < 0) {
                    throw new Rejected("STALE_IMPORT");
                }
            }
            if (channel.size() != size) {
                throw new Rejected("STALE_IMPORT");
            }
        }
        return buffer.array();
    }

    static boolean matches(Path path, String expected) throws IOException {
        return matches(path, expected, null);
    }

    static boolean matches(Path path, String expected, Object expectedKey) throws IOException {
        var checked = attributes(path);
        if (expectedKey != null && !expectedKey.equals(identity(checked))) {
            return false;
        }
        return matchesContent(path, expected, checked);
    }

    static boolean matchesContent(Path path, String expected, BasicFileAttributes checked) throws IOException {
        var hash = sha256();
        long size = checked.size();
        if (size > MAX_BYTES) {
            return false;
        }
        try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            // Size is only a buffer hint. The file can change after the attribute check.
            byte[] block = new byte[Math.clamp(size, 8192, 65536)];
            int total = 0;
            for (int n; (n = stream.read(block)) >= 0;) {
                total += n;
                if (total > MAX_BYTES) {
                    return false;
                }
                hash.update(block, 0, n);
            }
        }
        return HexFormat.of().formatHex(hash.digest()).equals(expected);
    }

    static String digest(byte[] bytes) {
        return HexFormat.of().formatHex(sha256().digest(bytes));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException(missing);
        }
    }
}
