package games.pixscape.studio.service.asset;

import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AnimationClipMeta;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.asset.ImageImportService.Snapshot;
import games.pixscape.studio.service.asset.ImageImportService.Staged;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static games.pixscape.studio.service.asset.ImageImportSource.*;

/** A receipt retains only the ordered source identities, digests and normalized authoring parameters. */
public final class AnimationImportService {
    private static final long BYTE_LIMIT = 64L << 20;
    private static final long PIXEL_LIMIT = 16L << 20;

    private AnimationImportService() {
    }

    public record Sheet(String sourceFile, int frameWidth, int frameHeight) {}

    public record Clip(String name, int start, int end, boolean flipX, Float anchorX, Float anchorY) {}

    public record Spec(String name, Sheet sheet, List<Integer> images, float fps, String currentClip, List<Clip> clips) {}

    public record Size(int width, int height) {}

    private record Source(Path path, Object parentKey, Image image) {}

    public record Approval(Path project, Object projectKey, Object animationsKey, String catalogHash, String diskHash,
                           Spec spec, List<Source> sources, List<Size> frames) {}

    static void require(boolean valid) {
        if (!valid) {
            throw new Rejected("INVALID_ANIMATION");
        }
    }

    public static void validateName(String value) {
        ImageImportSource.name(value);
    }

    private static String clipName(String value) {
        String normalized = StudioAnimationAssets.normalizeClipName(value);
        require(normalized != null && normalized.length() <= 120 && normalized.matches("[\\p{L}\\p{N}_-]+"));
        return normalized;
    }

    private static Spec normalized(Spec spec, int count) {
        require(Float.isFinite(spec.fps) && spec.fps >= 0.1f && Float.isFinite(1f / spec.fps));
        List<Clip> clips = spec.clips == null
                ? List.of(new Clip("default", 0, count - 1, false, null, null)) : spec.clips;
        require(!clips.isEmpty() && clips.size() <= 64);
        var names = new HashSet<String>();
        var result = new ArrayList<Clip>();
        for (var c : clips) {
            String name = clipName(c.name);
            require(names.add(name) && c.start >= 0 && c.start < count && c.end >= 0 && c.end < count);
            require(c.anchorX == null && c.anchorY == null || c.anchorX != null && c.anchorY != null
                    && Float.isFinite(c.anchorX) && Float.isFinite(c.anchorY));
            result.add(new Clip(name, c.start, c.end, c.flipX, c.anchorX, c.anchorY));
        }
        String current = spec.currentClip == null ? result.getFirst().name : clipName(spec.currentClip);
        require(names.contains(current));
        return new Spec(spec.name, spec.sheet, spec.images == null ? null : List.copyOf(spec.images),
                spec.fps, current, List.copyOf(result));
    }

    static void budget(long bytes, long pixels) {
        if (bytes > BYTE_LIMIT || pixels > PIXEL_LIMIT) {
            throw new Rejected("IMPORT_SIZE_LIMIT");
        }
    }

    private static void running() {
        if (Thread.currentThread().isInterrupted()) {
            throw new Rejected("BUSY");
        }
    }

    private static Source catalogFrame(Path project, AssetMetaDatabase db, int id, long bytes) throws IOException {
        var asset = db.findById(id);
        require(asset != null && asset.isUserVisible() && asset.type() == AssetType.IMAGE);
        String relative = asset.sourceRelPath();
        require(relative != null && relative.startsWith(StudioFs.DIR_ORIG_IMAGES + "/")
                && relative.toLowerCase(Locale.ROOT).endsWith(".png") && !relative.contains("\\")
                && !relative.contains(":") && db.sourceOwnerCount(relative) == 1
                && db.findUniqueBySourceRelPath(relative, AssetType.IMAGE) == asset);
        Path path = project.resolve(relative);
        require(path.equals(path.normalize()) && path.startsWith(project.resolve(StudioFs.DIR_ORIG_IMAGES)));
        Object key = directoryKey(path.getParent());
        budget(bytes + attributes(path).size(), 0);
        var image = decode(path, path.getFileName().toString(), relative).image();
        return new Source(path, key, image);
    }

    public static Approval preview(ImageImportSource input, Snapshot snapshot, Spec request) throws IOException {
        validateName(request.name);
        require((request.sheet == null) != (request.images == null));
        Path project = snapshot.project();
        input.checkProject(project);
        Object projectKey = directoryKey(project);
        Path animations = project.resolve(StudioFs.DIR_ORIG_ANIMATIONS);
        Object animationsKey = directoryKey(animations);
        var disk = ImageImportService.catalog(project.resolve(StudioFs.FILE_ASSETS_JSON));
        ImageImportService.validateDisk(disk, snapshot.catalog());
        var db = AssetMetaDatabase.fromSnapshotJson(snapshot.catalog());
        var sources = new ArrayList<Source>();
        var frames = new ArrayList<Size>();
        if (request.sheet != null) {
            Sheet sheet = request.sheet;
            require(sheet.sourceFile != null && sheet.sourceFile.toLowerCase(Locale.ROOT).endsWith(".png"));
            Image image = input.read(sheet.sourceFile, null).image();
            int w = sheet.frameWidth;
            int h = sheet.frameHeight;
            require(w > 0 && h > 0 && image.width() % w == 0 && image.height() % h == 0);
            long count = (long) (image.width() / w) * (image.height() / h);
            require(count >= 1 && count <= 256);
            Path path = input.inputFile(sheet.sourceFile);
            sources.add(new Source(path, directoryKey(path.getParent()), image));
            for (int i = 0; i < count; i++) {
                frames.add(new Size(w, h));
            }
        } else {
            require(!request.images.isEmpty() && request.images.size() <= 256);
            long bytes = 0;
            long pixels = 0;
            for (int id : request.images) {
                running();
                var source = catalogFrame(project, db, id, bytes);
                var image = source.image;
                bytes += image.bytes();
                pixels += (long) image.width() * image.height();
                budget(bytes, pixels);
                sources.add(source);
                frames.add(new Size(image.width(), image.height()));
            }
        }
        Spec spec = normalized(request, frames.size());
        var approval = new Approval(project, projectKey, animationsKey, ImageImportService.hash(snapshot.catalog()),
                disk == null ? "" : digest(disk), spec, List.copyOf(sources), List.copyOf(frames));
        candidate(db, approval);
        return approval;
    }

    private static void vacant(Path root, String physical, Set<String> names) throws IOException {
        try (var entries = Files.newDirectoryStream(root)) {
            for (var entry : entries) {
                String name = entry.getFileName().toString();
                if (name.equalsIgnoreCase(physical) || names.contains(name.toLowerCase(Locale.ROOT))) {
                    throw new Rejected("ASSET_EXISTS");
                }
            }
        }
    }

    private static AnimationAssetMeta candidate(AssetMetaDatabase db, Approval approval) throws IOException {
        Spec spec = approval.spec;
        String logical = StudioFs.PREFIX_ANIMATIONS + spec.name;
        String physical = StudioFs.importedAssetName(spec.name, db.nextId());
        String relative = StudioFs.DIR_ORIG_ANIMATIONS + "/" + physical;
        Set<String> names = new HashSet<>();
        for (int i = 0; i < approval.frames.size(); i++) {
            names.add(StudioAnimationAssets.frameFileName(physical, i).toLowerCase(Locale.ROOT));
        }
        // Cold check includes hidden entries and the flattened names used by atlas input.
        for (int i = 0; i < db.size(); i++) {
            var asset = db.assetAt(i);
            String path = asset.sourceRelPath();
            if (logical.equalsIgnoreCase(asset.logicalPath()) || relative.equalsIgnoreCase(path)
                    || path != null && (path.regionMatches(true, 0, relative + "/", 0, relative.length() + 1)
                    || names.contains(path.substring(path.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT)))
                    || asset instanceof AnimationAssetMeta animation
                    && spec.name.equalsIgnoreCase(StudioAnimationAssets.toRuntimeData(animation).name)) {
                throw new Rejected("ASSET_EXISTS");
            }
        }
        var animations = approval.project.resolve(StudioFs.DIR_ORIG_ANIMATIONS);
        vacant(animations, physical, names);
        var images = approval.project.resolve(StudioFs.DIR_ORIG_IMAGES);
        if (!Files.notExists(images, LinkOption.NOFOLLOW_LINKS)) {
            directoryKey(images);
            vacant(images, physical, names);
        }
        var asset = (AnimationAssetMeta) db.registerIfAbsent(AssetType.ANIMATION, logical, relative, AssetMeta.AssetScope.USER);
        asset.frameCount = approval.frames.size();
        asset.fps = spec.fps;
        asset.currentClip = spec.currentClip;
        for (Clip c : spec.clips) {
            var clip = new AnimationClipMeta(c.start, c.end);
            clip.flipX = c.flipX;
            clip.anchorX = c.anchorX;
            clip.anchorY = c.anchorY;
            asset.clips.put(c.name, clip);
        }
        StudioAnimationAssets.validate(asset);
        StudioAnimationAssets.buildRegistry(db);
        return asset;
    }

    public static Staged stage(ImageImportSource input, Snapshot snapshot, Approval approval) throws IOException {
        input.checkProject(snapshot.project());
        if (!snapshot.project().equals(approval.project) || !directoryKey(approval.project).equals(approval.projectKey)
                || !directoryKey(approval.project.resolve(StudioFs.DIR_ORIG_ANIMATIONS)).equals(approval.animationsKey)
                || !ImageImportService.hash(snapshot.catalog()).equals(approval.catalogHash)) {
            throw new Rejected("STALE_IMPORT");
        }
        byte[] disk = ImageImportService.catalog(approval.project.resolve(StudioFs.FILE_ASSETS_JSON));
        if (!approval.diskHash.equals(disk == null ? "" : digest(disk))) {
            throw new Rejected("CATALOG_CHANGED");
        }
        var db = AssetMetaDatabase.fromSnapshotJson(snapshot.catalog());
        var asset = candidate(db, approval);
        var replacement = db.storageBytes();
        if (replacement.length > ImageImportService.CATALOG_LIMIT) {
            throw new Rejected("IMPORT_SIZE_LIMIT");
        }
        var staged = new Frames(input, snapshot, approval, db, asset, disk, replacement);
        try {
            staged.prepare();
            Files.write(staged.json, replacement, StandardOpenOption.CREATE_NEW);
            return staged;
        } catch (IOException | RuntimeException failure) {
            staged.close();
            throw failure;
        }
    }

    private record Frame(Path prepared, Path destination, String hash) {}

    private static final class Frames extends Staged {
        private final ImageImportSource input;
        private final Approval approval;
        private final List<Frame> manifest = new ArrayList<>();
        private long encoded;
        private Object directory;
        private int linked;

        Frames(ImageImportSource input, Snapshot snapshot, Approval approval, AssetMetaDatabase candidate,
               AnimationAssetMeta asset, byte[] disk, byte[] replacement) throws IOException {
            super(snapshot, approval.projectKey, null, approval.project.resolve(asset.sourceRelPath()),
                    candidate, asset, disk, replacement);
            this.input = input;
            this.approval = approval;
        }

        private byte[] verified(Source source) throws IOException {
            running();
            if (!directoryKey(source.path.getParent()).equals(source.parentKey)
                    || !identity(attributes(source.path)).equals(source.image.fileKey())) {
                throw new Rejected("STALE_IMPORT");
            }
            byte[] data = bounded(source.path, MAX_BYTES);
            if (!digest(data).equals(source.image.hash())) {
                throw new Rejected("STALE_IMPORT");
            }
            return data;
        }

        void prepare() throws IOException {
            Sheet sheet = approval.spec.sheet;
            if (sheet == null) {
                for (Source source : approval.sources) {
                    write(verified(source));
                }
                return;
            }
            byte[] data = verified(approval.sources.getFirst());
            var source = new Pixmap(data, 0, data.length);
            try {
                for (int i = 0; i < approval.frames.size(); i++) {
                    running();
                    var tile = StudioAnimationAssets.gridFrame(source, sheet.frameWidth, sheet.frameHeight, i);
                    try {
                        var bytes = new ByteArrayOutputStream();
                        var png = new PixmapIO.PNG();
                        try {
                            png.setFlipY(false);
                            png.write(bytes, tile);
                        } finally {
                            png.dispose();
                        }
                        write(bytes.toByteArray());
                    } finally {
                        tile.dispose();
                    }
                }
            } finally {
                source.dispose();
            }
        }

        private void write(byte[] bytes) throws IOException {
            encoded += bytes.length;
            budget(encoded, 0);
            int index = manifest.size();
            String file = StudioAnimationAssets.frameFileName(target.getFileName().toString(), index);
            Path prepared = folder.resolve(file);
            Frame frame = new Frame(prepared, target.resolve(file), digest(bytes));
            try (var out = Files.newOutputStream(prepared, StandardOpenOption.CREATE_NEW)) {
                manifest.add(frame);
                out.write(bytes);
            }
            var image = decode(prepared, file, approval.spec.name).image();
            require(approval.frames.get(index).equals(new Size(image.width(), image.height()))
                    && image.hash().equals(frame.hash));
        }

        @Override
        void checkSource() throws IOException {
            input.checkProject(approval.project);
            if (!directoryKey(target.getParent()).equals(approval.animationsKey)) {
                throw new Rejected("STALE_IMPORT");
            }
            for (Source source : approval.sources) {
                if (!directoryKey(source.path.getParent()).equals(source.parentKey)
                        || !identity(attributes(source.path)).equals(source.image.fileKey())
                        || !matches(source.path, source.image.hash())) {
                    throw new Rejected("STALE_IMPORT");
                }
            }
            require(manifest.size() == approval.frames.size());
            for (Frame frame : manifest) {
                if (!matches(frame.prepared, frame.hash)) {
                    throw new Rejected("STALE_IMPORT");
                }
            }
        }

        @Override
        void acquire() throws IOException {
            // CREATE_DIRECTORY and each hard link acquire an absent name. No replace-capable move.
            Files.createDirectory(target);
            try {
                directory = directoryKey(target);
            } catch (IOException | RuntimeException unknown) {
                recovery = true;
                throw new Rejected("OUTCOME_UNKNOWN");
            }
            for (Frame frame : manifest) {
                Files.createLink(frame.destination, frame.prepared);
                linked++;
            }
        }

        @Override
        boolean owned() throws IOException {
            if (!directory.equals(directoryKey(target))) {
                return false;
            }
            try (var entries = Files.list(target)) {
                if (entries.limit(manifest.size() + 1L).count() != manifest.size()) {
                    return false;
                }
            }
            for (Frame frame : manifest) {
                if (!Files.isSameFile(frame.destination, frame.prepared) || !matches(frame.destination, frame.hash)) {
                    return false;
                }
            }
            return true;
        }

        @Override
        void release() throws IOException {
            if (directory == null) {
                return;
            }
            if (!directory.equals(directoryKey(target))) {
                throw new IOException("Directory ownership changed");
            }
            while (linked > 0) {
                var frame = manifest.get(--linked);
                removeOwned(frame.destination, frame.prepared, frame.hash);
            }
            Files.delete(target);
            if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Directory rollback not verified");
            }
        }

        @Override
        void cleanupSource() throws IOException {
            for (Frame frame : manifest) {
                Files.delete(frame.prepared);
            }
        }
    }
}
