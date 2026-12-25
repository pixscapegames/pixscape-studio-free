package games.pixscape.studio.service.asset;

import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.io.StudioFs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import static games.pixscape.studio.service.asset.ImageImportSource.*;

/** Detached validation and staging on the requesting worker, short publication on Studio. */
public final class ImageImportService {
    static final int CATALOG_LIMIT = 32 * 1024 * 1024;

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
        byte[] replacement = candidate.storageBytes();
        if (replacement.length > CATALOG_LIMIT) {
            throw new Rejected("IMPORT_SIZE_LIMIT");
        }
        var staged = new Staged(snapshot, approval.projectKey, image.hash(), target, candidate, meta, disk, replacement);
        try {
            Files.write(staged.image, input.bytes(), StandardOpenOption.CREATE_NEW);
            Files.write(staged.json, replacement, StandardOpenOption.CREATE_NEW);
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
        private final String imageHash;
        private boolean linkedImage;
        boolean recovery;
        private final AssetMetaDatabase candidate;
        private final AssetMeta meta;
        final Path target, folder, json;
        private final Path file, image, previous;
        private final byte[] disk, replacement;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final Object folderKey;

        Staged(Snapshot snapshot, Object projectKey, String imageHash, Path target, AssetMetaDatabase candidate,
               AssetMeta meta, byte[] disk, byte[] replacement) throws IOException {
            this.snapshot = snapshot;
            this.projectKey = projectKey;
            this.imageHash = imageHash;
            this.target = target;
            this.candidate = candidate;
            this.meta = meta;
            this.disk = disk;
            this.replacement = replacement;
            file = snapshot.project.resolve(StudioFs.FILE_ASSETS_JSON);
            folder = Files.createTempDirectory(snapshot.project, ".image-import-");
            folderKey = directoryKey(folder);
            image = folder.resolve("image");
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
                Files.deleteIfExists(json);
                cleanupSource();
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
                    checkSource();
                    if (!Arrays.equals(replacement, catalog(json))) {
                        throw new Rejected("STALE_IMPORT");
                    }
                    commit(live);
                    return meta.id();
                } finally {
                    if (!recovery && Files.notExists(previous, LinkOption.NOFOLLOW_LINKS)) {
                        cleanup();
                    }
                }
            }
        }

        private void commit(AssetMetaDatabase live) throws IOException {
            int count = live.size();
            boolean moved = false;
            boolean linkedCatalog = false;
            try {
                acquire();
                if (disk != null) {
                    Files.move(file, previous);
                    moved = true;
                    if (!Arrays.equals(disk, catalog(previous))) {
                        throw new Rejected("CATALOG_CHANGED");
                    }
                }
                Files.createLink(file, json);
                linkedCatalog = true;
                live.appendImportedAssets(candidate);
                if (live.findById(meta.id()) != meta || live.size() != count + 1
                        || live.findUniqueBySourceRelPath(meta.sourceRelPath(), meta.type()) != meta
                        || !Files.isSameFile(file, json) || !owned()
                        || !Arrays.equals(replacement, catalog(file))) {
                    throw new IOException("Publication not verified");
                }
            } catch (IOException | RuntimeException failure) {
                try {
                    if (live.size() == count + 1 && live.assetAt(count) == meta) {
                        live.rollbackAppendedAssets(count);
                    }
                    checkFolder();
                    try {
                        if (linkedCatalog) {
                            removeOwned(file, json, digest(replacement));
                        }
                        if (moved) {
                            Files.createLink(file, previous);
                            Files.delete(previous);
                        }
                    } finally {
                        release();
                    }
                    if (live.size() != count || !Arrays.equals(disk, catalog(file))) {
                        throw new IOException("Rollback not verified");
                    }
                } catch (IOException | RuntimeException uncertain) {
                    recovery = imageHash == null;
                    throw new Rejected("OUTCOME_UNKNOWN");
                }
                throw failure;
            }
            if (moved) {
                try {
                    Files.delete(previous);
                } catch (IOException | RuntimeException failure) {
                    throw new Rejected("OUTCOME_UNKNOWN");
                }
            }
        }

        void cleanupSource() throws IOException {
            Files.deleteIfExists(image);
        }

        void checkSource() throws IOException {
            if (!matches(image, imageHash)) {
                throw new Rejected("STALE_IMPORT");
            }
        }

        void acquire() throws IOException {
            Files.createLink(target, image);
            linkedImage = true;
        }

        boolean owned() throws IOException {
            return Files.isSameFile(target, image);
        }

        void release() throws IOException {
            if (linkedImage) {
                removeOwned(target, image, imageHash);
            }
        }

        static void removeOwned(Path destination, Path witness, String expected) throws IOException {
            if (!Files.isSameFile(destination, witness) || !matches(destination, expected)) {
                throw new IOException("Ownership changed");
            }
            Files.delete(destination);
        }
    }
}
