package games.pixscape.studio.mcp;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;

/** Small, local profile files. No persistent backups of unrelated credentials. */
final class ProfileFiles {
    private ProfileFiles() {
    }

    static String fingerprint(byte[] bytes) {
        if (bytes == null) {
            return "absent";
        }
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    static void check(Path path) throws IOException {
        if (!path.isAbsolute() || !path.equals(path.normalize()) || path.toString().startsWith("\\\\")) {
            throw new IOException("Use an absolute local profile path.");
        }
        Path current = path.getRoot();
        for (var part : path) {
            current = current.resolve(part);
            if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS)) {
                break;
            }
            var info = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (java.io.File.separatorChar == '\\' && ((int) Files.getAttribute(current,
                    "dos:attributes", LinkOption.NOFOLLOW_LINKS) & 0x400) != 0
                    || info.isSymbolicLink() || info.isOther() || !current.toRealPath().equals(current)
                    || (current.equals(path) ? !info.isRegularFile() : !info.isDirectory())) {
                throw new IOException("Redirected or invalid profile path.");
            }
        }
    }

    static byte[] read(Path file) throws IOException {
        check(file);
        if (Files.notExists(file)) {
            return null;
        }
        try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            int limit = 4 * 1024 * 1024;
            byte[] data = stream.readNBytes(limit + 1);
            if (data.length > limit) {
                throw new IOException("Profile too large for safe editing.");
            }
            return data;
        }
    }

    static void replace(Path file, byte[] before, byte[] after) throws IOException {
        if (!Arrays.equals(before, read(file))) {
            throw new IOException("Profile changed. Preview again.");
        }
        if (Arrays.equals(before, after)) {
            return;
        }
        if (after == null) {
            Files.delete(file);
            return;
        }
        Files.createDirectories(file.getParent());
        check(file);
        Path temp = Files.createTempFile(file.getParent(), ".pixscape-", ".tmp");
        try {
            if (before != null) {
                if (!Files.isWritable(file)) {
                    throw new IOException("Profile is read-only.");
                }
                var posix = Files.getFileAttributeView(file, PosixFileAttributeView.class);
                if (posix != null) {
                    Files.setPosixFilePermissions(temp, posix.readAttributes().permissions());
                }
                var acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
                if (acl != null) {
                    Files.getFileAttributeView(temp, AclFileAttributeView.class).setAcl(acl.getAcl());
                }
            }
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                var buffer = ByteBuffer.wrap(after);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            if (!Arrays.equals(before, read(file))) {
                throw new IOException("Concurrent profile change. Preview again.");
            }
            if (before == null) {
                Files.move(temp, file);
            } else {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            if (!Arrays.equals(after, read(file))) {
                throw new IOException("Could not verify the profile. Check it before retrying.");
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
