package games.pixscape.studio.service.asset;

import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.gameobject.GameObjectCatalog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static games.pixscape.studio.service.asset.ImageImportSource.*;

/** Detached validation and staging on the requesting worker, short publication on Studio. */
public final class ImageImportService {
    private static final int CATALOG_LIMIT = 32 * 1024 * 1024;

    private ImageImportService() {
    }

    public record Snapshot(Path project, String catalog) {}

    public record Approval(Path project, Object projectKey, String catalogHash, String diskHash, Image image) {
        public String name() {
            return image.name();
        }

        public int width() {
            return image.width();
        }

        public int height() {
            return image.height();
        }

        public String format() {
            return image.format();
        }

        public int bytes() {
            return image.bytes();
        }
    }

    static byte[] catalog(Path file) throws IOException {
        return Files.notExists(file, LinkOption.NOFOLLOW_LINKS) ? null : bounded(file, CATALOG_LIMIT);
    }

    static String hash(String snapshot) {
        return digest(snapshot.getBytes(StandardCharsets.UTF_8));
    }

    static void validateDisk(byte[] disk, String snapshot) {
        var live = AssetMetaDatabase.fromSnapshotJson(snapshot);
        if (disk == null) {
            if (!live.isEmpty()) {
                throw new Rejected("CATALOG_CHANGED");
            }
            return;
        }
        // A compensated append may leave the live allocator ahead of the persisted one.
        var stored = AssetMetaDatabase.fromSnapshotJson(new String(disk, StandardCharsets.UTF_8));
        if (stored == null || !Arrays.equals(stored.storageBytes(), disk)) {
            throw new Rejected("CATALOG_CHANGED");
        }
        live.restoreAfterFailedImport(stored);
        if (!snapshot.equals(live.toSnapshotJson())) {
            throw new Rejected("CATALOG_CHANGED");
        }
    }

    private static Path imagePath(Path project, AssetMetaDatabase database, Image image) throws IOException {
        String logical = StudioFs.PREFIX_IMAGES + image.name();
        String file = StudioFs.importedImageFileName(image.name(), database.nextId(), image.extension());
        String source = StudioFs.DIR_ORIG_IMAGES + "/" + file;
        // Cold global collision check includes hidden assets and case aliases.
        for (int i = 0; i < database.size(); i++) {
            var asset = database.assetAt(i);
            if (logical.equalsIgnoreCase(asset.logicalPath()) || source.equalsIgnoreCase(asset.sourceRelPath())) {
                throw new Rejected("ASSET_EXISTS");
            }
        }
        var images = project.resolve(StudioFs.DIR_ORIG_IMAGES);
        directoryKey(images);
        var target = images.resolve(file);
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new Rejected("ASSET_EXISTS");
        }
        return target;
    }

    public static Approval preview(ImageImportSource source, Snapshot snapshot, String file, String name)
            throws IOException {
        var project = snapshot.project;
        var key = directoryKey(project);
        source.checkProject(project);
        var image = source.read(file, name).image();
        var disk = catalog(project.resolve(StudioFs.FILE_ASSETS_JSON));
        validateDisk(disk, snapshot.catalog);
        imagePath(project, AssetMetaDatabase.fromSnapshotJson(snapshot.catalog), image);
        return new Approval(project, key, hash(snapshot.catalog), disk == null ? "" : digest(disk), image);
    }

    public static Staged stage(ImageImportSource source, Snapshot snapshot, Approval approval) throws IOException {
        Path project = snapshot.project;
        source.checkProject(project);
        if (!project.equals(approval.project) || !directoryKey(project).equals(approval.projectKey)
                || !approval.catalogHash.equals(hash(snapshot.catalog))) {
            throw new Rejected("STALE_IMPORT");
        }
        Image image = approval.image;
        var input = source.read(image.file(), image.name());
        if (!image.equals(input.image())) {
            throw new Rejected("STALE_IMPORT");
        }
        var disk = catalog(project.resolve(StudioFs.FILE_ASSETS_JSON));
        if (!approval.diskHash.equals(disk == null ? "" : digest(disk))) {
            throw new Rejected("CATALOG_CHANGED");
        }
        var candidate = AssetMetaDatabase.fromSnapshotJson(snapshot.catalog);
        var target = imagePath(project, candidate, image);
        var meta = candidate.registerIfAbsent(AssetType.IMAGE, StudioFs.PREFIX_IMAGES + image.name(),
                StudioFs.DIR_ORIG_IMAGES + "/" + target.getFileName(), AssetMeta.AssetScope.USER);
        return stageFile(new Staged(snapshot, approval.projectKey, image.hash(), target, candidate, meta, disk,
                catalogBytes(candidate)), input.bytes());
    }

    static byte[] catalogBytes(AssetMetaDatabase candidate) {
        byte[] replacement = candidate.storageBytes();
        if (replacement.length > CATALOG_LIMIT) {
            throw new Rejected("IMPORT_SIZE_LIMIT");
        }
        return replacement;
    }

    static Staged stageFile(Staged staged, byte[] bytes) throws IOException {
        try {
            staged.prepareFile(staged.payload, bytes, staged.payloadHash);
            staged.prepareFile(staged.json, staged.replacement, digest(staged.replacement));
            return staged;
        } catch (IOException | RuntimeException failure) {
            staged.close();
            throw failure;
        }
    }

    /** The worker can release an unclaimed request, but cannot tear down an in-flight Studio commit. */
    public static class Staged implements AutoCloseable {
        private final Snapshot snapshot;
        private final Object projectKey;
        private final String payloadHash;
        private boolean linkedPayload;
        boolean recovery;
        private final AssetMetaDatabase candidate;
        private final AssetMeta meta;
        final Path target, folder, json;
        private final Path file, payload, previous;
        private final byte[] disk, replacement;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final Object folderKey;
        private final LinkedHashMap<Path, Prepared> prepared = new LinkedHashMap<>();

        private static Object publicationKey(Path path, BasicFileAttributes stat) throws IOException {
            // NTFS can preserve creation time when a different file takes over the same name.
            if (stat.fileKey() == null && java.io.File.separatorChar != '\\') {
                throw new IOException("No stable import file identity");
            }
            return GameObjectCatalog.publicationKey(path, identity(stat));
        }

        private record Prepared(Path path, Object key, String hash) {
            boolean sameFile(Path current) throws IOException {
                return key.equals(publicationKey(current, attributes(current)));
            }

            boolean owns(Path current) throws IOException {
                var checked = attributes(current);
                return key.equals(publicationKey(current, checked)) && matchesContent(current, hash, checked);
            }

            void verify() throws IOException {
                if (!owns(path)) {
                    throw new IOException("Import file ownership changed");
                }
            }
        }

        final void prepareFile(Path path, byte[] bytes, String hash) throws IOException {
            try (var stream = Files.newOutputStream(path, StandardOpenOption.CREATE_NEW)) {
                Object key = publicationKey(path, attributes(path));
                stream.write(bytes);
                prepared.put(path, new Prepared(path, key, hash));
            }
        }

        Staged(Snapshot snapshot, Object projectKey, String payloadHash, Path target, AssetMetaDatabase candidate,
               AssetMeta meta, byte[] disk, byte[] replacement) throws IOException {
            this.snapshot = snapshot;
            this.projectKey = projectKey;
            this.payloadHash = payloadHash;
            this.target = target;
            this.candidate = candidate;
            this.meta = meta;
            this.disk = disk;
            this.replacement = replacement;
            file = snapshot.project.resolve(StudioFs.FILE_ASSETS_JSON);
            folder = Files.createTempDirectory(snapshot.project, ".image-import-");
            folderKey = directoryKey(folder);
            payload = folder.resolve("payload");
            json = folder.resolve("candidate");
            previous = folder.resolve("previous");
        }

        @Override
        public void close() {
            if (claimed.compareAndSet(false, true)) {
                cleanup();
            }
        }

        private void cleanup() {
            try {
                checkFolder();
                // A private filename alone does not prove that the file still belongs to this attempt.
                for (var entry : prepared.values()) {
                    entry.verify();
                    Files.delete(entry.path);
                }
                Files.delete(folder);
            } catch (IOException | RuntimeException uncertain) {
                throw new Rejected("OUTCOME_UNKNOWN");
            }
        }

        final void checkFolder() throws IOException {
            if (!folderKey.equals(directoryKey(folder))) {
                throw new IOException("Staging directory changed");
            }
        }

        public int publish(AssetMetaDatabase live, Path project) throws IOException {
            if (!claimed.compareAndSet(false, true)) {
                throw new Rejected("STALE_IMPORT");
            }
            synchronized (AssetMetaDatabase.class) {
                try {
                    if (!snapshot.project.equals(project) || !directoryKey(project).equals(projectKey)
                            || !snapshot.catalog.equals(live.toSnapshotJson())
                            || !Arrays.equals(disk, catalog(file))) {
                        throw new Rejected("CATALOG_CHANGED");
                    }
                    checkFolder();
                    directoryKey(target.getParent());
                    Prepared original = disk == null ? null
                            : new Prepared(previous, publicationKey(file, attributes(file)), digest(disk));
                    checkSource();
                    if (!prepared.get(json).sameFile(json) || !Arrays.equals(replacement, catalog(json))) {
                        throw new Rejected("STALE_IMPORT");
                    }
                    commit(live, original);
                    return meta.id();
                } finally {
                    if (!recovery && Files.notExists(previous, LinkOption.NOFOLLOW_LINKS)) {
                        cleanup();
                    }
                }
            }
        }

        private void commit(AssetMetaDatabase live, Prepared original) throws IOException {
            int count = live.size();
            Prepared backup = null;
            boolean linkedCatalog = false;
            try {
                acquire();
                if (original != null) {
                    // The catalog can change while sources are checked and the links acquired.
                    // Moving an unverified file could strand it under the backup name.
                    if (!original.owns(file)) {
                        throw new Rejected("CATALOG_CHANGED");
                    }
                    Files.move(file, previous);
                    backup = original;
                    backup.verify();
                }
                linkPrepared(file, json);
                linkedCatalog = true;
                live.appendImportedAssets(candidate);
                if (live.findById(meta.id()) != meta || live.size() != count + 1
                        || live.findUniqueBySourceRelPath(meta.sourceRelPath(), meta.type()) != meta) {
                    throw new IOException("Publication not verified");
                }
                if (!ownedLink(file, json) || !owned()) {
                    throw new IOException("Published files not verified");
                }
            } catch (IOException | RuntimeException failure) {
                if (linkedCatalog && recovery) {
                    // A changed or unreadable link makes destructive compensation unsafe.
                    throw new Rejected("OUTCOME_UNKNOWN");
                }
                try {
                    if (live.size() == count + 1 && live.assetAt(count) == meta) {
                        live.rollbackAppendedAssets(count);
                    }
                    checkFolder();
                    try {
                        if (linkedCatalog) {
                            removeOwned(file, json);
                        }
                        if (backup != null) {
                            backup.verify();
                            Files.createLink(file, previous);
                            if (!Files.isSameFile(previous, file)) {
                                throw new IOException("Restored catalog identity changed");
                            }
                            backup.verify();
                            Files.delete(previous);
                        }
                    } finally {
                        release();
                    }
                    if (live.size() != count || !Arrays.equals(disk, catalog(file))) {
                        throw new IOException("Rollback not verified");
                    }
                } catch (IOException | RuntimeException uncertain) {
                    recovery |= payloadHash == null;
                    throw new Rejected("OUTCOME_UNKNOWN");
                }
                throw failure;
            }
            if (backup != null) {
                try {
                    checkFolder();
                    backup.verify();
                    Files.delete(previous);
                } catch (IOException | RuntimeException failure) {
                    throw new Rejected("OUTCOME_UNKNOWN");
                }
            }
        }

        void checkSource() throws IOException {
            checkPrepared(payload);
        }

        final void checkPrepared(Path path) throws IOException {
            if (!prepared.get(path).sameFile(path)) {
                throw new Rejected("STALE_IMPORT");
            }
        }

        void acquire() throws IOException {
            linkPrepared(target, payload);
            linkedPayload = true;
        }

        final void linkPrepared(Path destination, Path witness) throws IOException {
            // Earlier links may have taken time since validation. Bind only the file we prepared.
            if (!prepared.get(witness).owns(witness)) {
                throw new Rejected("STALE_IMPORT");
            }
            Files.createLink(destination, witness);
        }

        boolean owned() throws IOException {
            return ownedLink(target, payload);
        }

        void release() throws IOException {
            if (linkedPayload) {
                removeOwned(target, payload);
            }
        }

        final boolean ownedLink(Path destination, Path witness) throws IOException {
            // Once linked, ownership of the destination no longer depends on the temporary name.
            var entry = prepared.get(witness);
            boolean verified = false;
            try {
                verified = witness.equals(json)
                        ? entry.sameFile(destination) && Arrays.equals(replacement, catalog(destination))
                        : entry.owns(destination);
                return verified;
            } finally {
                // A failed read is just as inconclusive as a mismatch, even with an intact file.
                if (!verified) {
                    recovery = true;
                }
            }
        }

        final void removeOwned(Path destination, Path witness) throws IOException {
            if (!ownedLink(destination, witness)) {
                throw new IOException("Ownership changed");
            }
            Files.delete(destination);
        }
    }
}
