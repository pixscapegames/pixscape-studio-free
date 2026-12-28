package games.pixscape.studio.automation;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Pixmap;
import games.pixscape.runtime.particle.ParticleEffect;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetDisplayInfo;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.asset.ParticleAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.service.asset.StudioAnimationAssets;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** One session namespace for the image list, inspection and all three native drop sources. */
final class StudioImages {
    record Source(int id, AssetType type, String logical, String relative, String name,
                  Path path, Object fileKey, FileTime modified, long size) {}

    private final SceneService scenes;
    private final Map<String, Source> issued = new HashMap<>();
    private final Map<Integer, String> refs = new HashMap<>();

    StudioImages(SceneService scenes) {
        this.scenes = scenes;
    }

    void clear() {
        issued.clear();
        refs.clear();
        order = null;
    }

    // Only the ordering and detached metadata survive an invocation. File availability is never cached.
    record Item(int id, AssetType type, String logical, String source, String relative, String name) {
        // Unavailable sources throw. A null result still counts toward the total.
        Source check(Path project, boolean include) throws IOException {
            var file = project.resolve(source);
            var stat = checked(file, type == AssetType.ANIMATION);
            var key = stat.fileKey();
            var modified = stat.lastModifiedTime();
            long size = stat.size();
            if (!include) {
                return null;
            }
            return new Source(id, type, logical, relative, name, file, key, modified, size);
        }
    }

    private record Order(List<Item> items, List<Item> images, List<Item> placeable) {}

    private Order order;

    record Listing(String project, String filter, boolean imagesOnly, StudioAutomation.Page page, List<Item> items) {
        Result load() {
            if (items.isEmpty()) {
                return new Result(List.of(), 0);
            }
            Path root;
            try {
                root = Path.of(project).toRealPath();
            } catch (IOException | RuntimeException unavailable) {
                return new Result(List.of(), 0);
            }
            var sources = new ArrayList<Source>();
            int total = 0;
            for (var item : items) {
                if (filter != null && !item.type.name().equals(filter)) {
                    continue;
                }
                try {
                    var source = item.check(root, page.includes(total));
                    total++;
                    if (source != null) {
                        sources.add(source);
                    }
                } catch (IOException | RuntimeException unavailable) {
                    // A broken source does not hide unrelated assets.
                }
            }
            return new Result(List.copyOf(sources), total);
        }
    }

    record Result(List<Source> sources, int total) {}

    /** Full metadata validation on explicit list requests only. Mutable asset fields have no common version. */
    Listing listing(String filter, boolean imagesOnly, StudioAutomation.Page page) {
        var db = scenes.getAssetMetaDatabase();
        var current = new ArrayList<Item>();
        for (int i = 0; i < db.size(); i++) {
            var meta = db.assetAt(i);
            var old = order != null && current.size() < order.items.size() ? order.items.get(current.size()) : null;
            var item = item(meta, old);
            if (item != null) {
                current.add(item);
            }
        }
        if (order == null || !current.equals(order.items)) {
            var images = new ArrayList<Item>();
            for (var item : current) {
                if (item.type == AssetType.IMAGE) {
                    images.add(item);
                }
            }
            images.sort(Comparator.comparing(Item::name, String.CASE_INSENSITIVE_ORDER).thenComparingInt(Item::id));
            var placeable = new ArrayList<>(current);
            placeable.sort(Comparator.comparing(Item::type).thenComparing(Item::name).thenComparingInt(Item::id));
            order = new Order(List.copyOf(current), List.copyOf(images), List.copyOf(placeable));
        }
        String project = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()).file().getPath();
        return new Listing(project, filter, imagesOnly, page,
                imagesOnly ? order.images : order.placeable);
    }

    Object page(Listing listing, Result result) {
        var page = listing.page;
        if (listing.imagesOnly) {
            var images = result.sources.stream().map(source -> new StudioAutomation.Asset(issue(source), source.name)).toList();
            return new StudioAutomation.Assets(images, page.offset(), page.limit(), result.total);
        }
        var entries = result.sources.stream().map(source -> new StudioAutomation.Placeable(
                issue(source), source.type.name(), DisplayLabel.label(source.name))).toList();
        return new StudioAutomation.Catalogue(entries, page.offset(), page.limit(), result.total);
    }

    private String issue(Source source) {
        String ref = refs.get(source.id);
        if (!source.equals(issued.get(ref))) {
            issued.remove(ref);
            ref = StudioAutomation.reference();
            issued.put(ref, source);
            refs.put(source.id, ref);
        }
        return ref;
    }

    String published(int id, AssetType type) {
        var source = candidate(scenes.getAssetMeta(id));
        StudioAutomation.require(source != null && source.type == type, "OUTCOME_UNKNOWN");
        return issue(source);
    }

    void describe(int assetId, Map<String, Object> out) {
        var meta = scenes == null ? null : scenes.getAssetMeta(assetId);
        if (meta != null && meta.isUserVisible()) {
            out.put("assetType", meta.type().name());
            out.put("assetName", DisplayLabel.label(AssetDisplayInfo.from(meta).displayName()));
            if (meta.type() == AssetType.IMAGE) {
                var source = candidate(meta);
                if (source != null) {
                    out.put("assetRef", issue(source));
                }
            }
        }
    }

    Source identify(String ref, boolean imagesOnly) {
        var expected = issued.get(ref);
        StudioAutomation.require(expected != null && (!imagesOnly || expected.type == AssetType.IMAGE),
                "INVALID_REFERENCE");
        var meta = scenes.getAssetMeta(expected.id);
        if (!expected.equals(candidate(meta))) {
            issued.remove(ref);
            refs.remove(expected.id);
            throw new StudioAutomation.Failure("INVALID_REFERENCE");
        }
        return expected;
    }

    Source resolve(String ref, boolean imagesOnly, String sceneTag) {
        var expected = identify(ref, imagesOnly);
        var meta = scenes.getAssetMeta(expected.id);
        try {
            var project = root();
            if (sceneTag == null || !safe(sceneTag) || sceneTag.contains("/")) {
                throw new IOException("Invalid scene");
            }
            var atlases = project.resolve(StudioFs.DIR_ATLASES);
            var input = atlases.resolve(StudioFs.DIR_INPUT).resolve(sceneTag);
            checkDestination(project, input);
            checkDestination(project, atlases.resolve(sceneTag + ".atlas"));
            checkDestination(project, atlases.resolve(sceneTag + ".png"));
            switch (expected.type) {
                case ANIMATION -> validateFrames(expected.path, (AnimationAssetMeta) meta, input);
                case PARTICLE -> validateEffect(expected.path, scenes.getAssetMetaDatabase(), project, input);
                case IMAGE -> {
                    checkDestination(project, input.resolve(expected.path.getFileName()));
                    validateImage(expected.path);
                }
                default -> throw new IllegalArgumentException();
            }
        } catch (IOException | RuntimeException invalid) {
            throw new StudioAutomation.Failure("CREATION_FAILED");
        }
        return expected;
    }

    private static Path root() throws IOException {
        return StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()).file().toPath().toRealPath();
    }

    private Source candidate(AssetMeta meta) {
        var item = item(meta, null);
        try {
            return item == null ? null : item.check(root(), true);
        } catch (IOException | RuntimeException unavailable) {
            return null;
        }
    }

    private Item item(AssetMeta meta, Item old) {
        if (meta == null || !meta.isUserVisible() || meta.id() <= 0) {
            return null;
        }
        String base = switch (meta.type()) {
            case IMAGE -> StudioFs.DIR_ORIG_IMAGES;
            case ANIMATION -> meta instanceof AnimationAssetMeta ? StudioFs.DIR_ORIG_ANIMATIONS : null;
            case PARTICLE -> meta instanceof ParticleAssetMeta ? StudioFs.DIR_ORIG_EFFECTS : null;
            default -> null;
        };
        String source = meta.sourceRelPath();
        if (base == null || source == null || !source.startsWith(base + "/") || !safe(source)
                || meta.type() == AssetType.IMAGE && !imageFile(source)
                || meta.type() == AssetType.PARTICLE && !StudioFs.isParticleFile(source)) {
            return null;
        }
        try {
            var db = scenes.getAssetMetaDatabase();
            if (db.sourceOwnerCount(source) != 1 || db.findById(meta.id()) != meta
                    || db.findUniqueBySourceRelPath(source, meta.type()) != meta) {
                return null;
            }
            if (old != null && meta.id() == old.id && meta.type() == old.type
                    && java.util.Objects.equals(old.logical, meta.logicalPath()) && old.source.equals(source)) {
                return old;
            }
            return new Item(meta.id(), meta.type(), meta.logicalPath(), source,
                    source.substring(base.length() + 1), AssetDisplayInfo.from(meta).displayName());
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static boolean safe(String path) {
        return !path.isBlank() && !path.contains("\\") && !path.contains(":") && !path.startsWith("/")
                && !path.contains("//") && !path.endsWith("/") && !path.contains("\0")
                && !("/" + path + "/").contains("/../") && !("/" + path + "/").contains("/./");
    }

    private static boolean imageFile(String name) {
        return StudioFs.isImageFile(name) && !name.toLowerCase(Locale.ROOT).endsWith(StudioFs.EXT_WEBP);
    }

    private static BasicFileAttributes checked(Path file, boolean directory) throws IOException {
        var attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!(directory ? attrs.isDirectory() : attrs.isRegularFile())
                || !file.toRealPath().equals(file) || !Files.isReadable(file)) {
            throw new IOException("Unavailable source");
        }
        return attrs;
    }

    private static void validateImage(Path file) {
        new Pixmap(new FileHandle(file.toFile())).dispose();
    }

    private static void checkDestination(Path project, Path target) throws IOException {
        if (!target.startsWith(project)) {
            throw new IOException("Invalid atlas path");
        }
        for (Path path = target; !path.equals(project); path = path.getParent()) {
            if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (Files.isSymbolicLink(path) || !path.toRealPath().equals(path)) {
                throw new IOException("Invalid atlas destination");
            }
        }
    }

    private static void validateFrames(Path directory, AnimationAssetMeta meta, Path input)
            throws IOException {
        StudioAnimationAssets.validate(meta);
        var names = new HashSet<String>();
        try (var frames = Files.newDirectoryStream(directory)) {
            for (var frame : frames) {
                String name = frame.getFileName().toString().toLowerCase(Locale.ROOT);
                if (name.endsWith(".png")) {
                    checked(frame, false);
                    checkDestination(input, input.resolve(frame.getFileName()));
                    if (!names.add(name)) {
                        throw new IOException("Ambiguous frame");
                    }
                    validateImage(frame);
                }
            }
        }
        int count = names.size();
        if (count == 0 || meta.frameCount != count || !Float.isFinite(meta.fps) || meta.fps <= 0
                || meta.clips == null || meta.clips.size == 0
                || meta.currentClip != null && !meta.currentClip.isBlank() && !meta.clips.containsKey(meta.currentClip)) {
            throw new IOException("Invalid animation");
        }
        for (var entry : meta.clips) {
            var clip = entry.value;
            if (entry.key.isBlank() || clip == null || clip.start < 0 || clip.end < 0
                    || clip.start >= count || clip.end >= count || (clip.anchorX == null) != (clip.anchorY == null)
                    || clip.anchorX != null && (!Float.isFinite(clip.anchorX) || !Float.isFinite(clip.anchorY))) {
                throw new IOException("Invalid clip");
            }
        }
    }

    private static void validateEffect(Path file, AssetMetaDatabase db, Path project, Path input) throws IOException {
        var handle = new FileHandle(file.toFile());
        var effect = new ParticleEffect();
        effect.loadEmitters(handle);
        var standard = new com.badlogic.gdx.graphics.g2d.ParticleEffect();
        standard.loadEmitters(handle);
        var emitters = effect.getEmitters();
        if (emitters.size == 0 || standard.getEmitters().size != emitters.size) {
            throw new IOException("Invalid effect");
        }
        var seen = new HashSet<Path>();
        var images = new FileHandle(project.resolve(StudioFs.DIR_ORIG_IMAGES).toFile());
        for (int i = 0; i < emitters.size; i++) {
            var emitter = emitters.get(i);
            var paths = emitter.getImagePaths();
            if (emitter.getMaxParticleCount() <= 0 || paths == null || paths.size == 0
                    || !paths.equals(standard.getEmitters().get(i).getImagePaths())) {
                throw new IOException("Invalid emitter");
            }
            for (String raw : paths) {
                String path = raw.replace('\\', '/');
                if (!safe(path) || !imageFile(path)) {
                    throw new IOException("Invalid particle image");
                }
                String source = StudioFs.DIR_ORIG_IMAGES + "/" + Path.of(path).getFileName();
                if (path.contains("/") && !path.equals(source)) {
                    throw new IOException("Invalid particle image");
                }
                var image = project.resolve(source);
                // Native placement otherwise imports a missing image or picks a different file by basename.
                if (db.sourceOwnerCount(source) != 1 || db.findUniqueBySourceRelPath(source, AssetType.IMAGE) == null
                        || !StudioFs.particleImageSource(handle, images, path).file().toPath().equals(image)
                        || !source.equals(path) && Files.exists(project.resolve(path), LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Missing or ambiguous particle image");
                }
                if (seen.add(image)) {
                    checked(image, false);
                    checkDestination(input, input.resolve(image.getFileName()));
                    validateImage(image);
                }
            }
        }
    }
}
