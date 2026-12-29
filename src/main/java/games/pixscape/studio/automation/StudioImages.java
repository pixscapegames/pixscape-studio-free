package games.pixscape.studio.automation;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetDisplayInfo;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.asset.ParticleAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.asset.PlacementSource;
import games.pixscape.studio.service.asset.StudioAnimationAssets;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/** One session namespace for the image list, inspection and all three native drop sources. */
final class StudioImages {
    // A restore can install another owner with the same ID and paths. Keep the owner and
    // snapshot its mutable paths. Physical file attributes are not part of this identity.
    record Item(AssetMeta owner, String logical, String source, String relative, String name) {
        int id() {
            return owner.id();
        }

        AssetType type() {
            return owner.type();
        }
    }

    private record Order(List<Item> items, List<Item> images, List<Item> placeable) {}

    private final Supplier<AssetMetaDatabase> registry;
    private final Map<String, Item> issued = new HashMap<>();
    private final Map<Integer, String> refs = new HashMap<>();
    private Order order;

    StudioImages(Supplier<AssetMetaDatabase> registry) {
        this.registry = registry;
    }

    private AssetMetaDatabase activeRegistry() {
        var db = registry.get();
        StudioAutomation.require(db != null, "BUSY");
        return db;
    }

    void clear() {
        issued.clear();
        refs.clear();
        order = null;
    }

    StudioAutomation.Assets assets(StudioAutomation.Page page) {
        var images = listing().images;
        var entries = new ArrayList<StudioAutomation.Asset>();
        for (int i = page.offset(); i < images.size() && entries.size() < page.limit(); i++) {
            var item = images.get(i);
            entries.add(new StudioAutomation.Asset(issue(item), item.name));
        }
        return new StudioAutomation.Assets(List.copyOf(entries), page.offset(), page.limit(), images.size());
    }

    StudioAutomation.Catalogue placeableAssets(String filter, StudioAutomation.Page page) {
        var entries = new ArrayList<StudioAutomation.Placeable>();
        int total = 0;
        for (var item : listing().placeable) {
            if (filter != null && !item.type().name().equals(filter)) {
                continue;
            }
            if (page.includes(total)) {
                entries.add(new StudioAutomation.Placeable(issue(item), item.type().name(), DisplayLabel.label(item.name)));
            }
            total++;
        }
        return new StudioAutomation.Catalogue(List.copyOf(entries), page.offset(), page.limit(), total);
    }

    /** Only explicit catalogue requests scan the registry. Mutable fields have no common version. */
    private Order listing() {
        var db = activeRegistry();
        var current = new ArrayList<Item>();
        for (int i = 0; i < db.size(); i++) {
            var meta = db.assetAt(i);
            var old = order != null && current.size() < order.items.size() ? order.items.get(current.size()) : null;
            var item = item(db, meta, old);
            if (item != null) {
                current.add(item);
            }
        }
        if (order == null || !current.equals(order.items)) {
            var images = new ArrayList<Item>();
            for (var item : current) {
                if (item.type() == AssetType.IMAGE) {
                    images.add(item);
                }
            }
            images.sort(Comparator.comparing(Item::name, String.CASE_INSENSITIVE_ORDER).thenComparingInt(Item::id));
            var placeable = new ArrayList<>(current);
            placeable.sort(Comparator.comparing(Item::type).thenComparing(Item::name).thenComparingInt(Item::id));
            order = new Order(List.copyOf(current), List.copyOf(images), List.copyOf(placeable));
        }
        return order;
    }

    private String issue(Item item) {
        String ref = refs.get(item.id());
        if (!item.equals(issued.get(ref))) {
            issued.remove(ref);
            ref = StudioAutomation.reference();
            issued.put(ref, item);
            refs.put(item.id(), ref);
        }
        return ref;
    }

    String published(int id, AssetType type, Path project) throws IOException {
        var db = activeRegistry();
        var item = item(db, db.findById(id), null);
        StudioAutomation.require(item != null && item.type() == type, "OUTCOME_UNKNOWN");
        checked(project.toRealPath().resolve(item.source), type == AssetType.ANIMATION);
        return issue(item);
    }

    void describe(int assetId, Map<String, Object> out) {
        var db = registry.get();
        var meta = db == null ? null : db.findById(assetId);
        if (meta != null && meta.isUserVisible()) {
            out.put("assetType", meta.type().name());
            out.put("assetName", DisplayLabel.label(AssetDisplayInfo.from(meta).displayName()));
            if (meta.type() == AssetType.IMAGE) {
                var item = item(db, meta, null);
                if (item != null) {
                    out.put("assetRef", issue(item));
                }
            }
        }
    }

    Item identify(String ref, boolean imagesOnly) {
        return identify(ref, imagesOnly, "INVALID_REFERENCE");
    }

    // A restore can change the owner without changing the serialized registry.
    void requireImages(List<String> imageRefs, String failure) {
        for (String ref : imageRefs) {
            identify(ref, true, failure);
        }
    }

    private Item identify(String ref, boolean imagesOnly, String failure) {
        var expected = issued.get(ref);
        StudioAutomation.require(expected != null && (!imagesOnly || expected.type() == AssetType.IMAGE), failure);
        var db = activeRegistry();
        if (item(db, db.findById(expected.id()), expected) != expected) {
            issued.remove(ref);
            refs.remove(expected.id());
            throw new StudioAutomation.Failure(failure);
        }
        return expected;
    }

    Item resolve(String ref, boolean imagesOnly, String sceneTag) {
        var item = identify(ref, imagesOnly);
        try {
            var project = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()).file().toPath().toRealPath();
            var path = project.resolve(item.source);
            checkSource(project, path, item.type() == AssetType.ANIMATION);
            if (sceneTag == null || !safe(sceneTag) || sceneTag.contains("/")) {
                throw new IOException("Invalid scene");
            }
            var atlases = project.resolve(StudioFs.DIR_ATLASES);
            var input = atlases.resolve(StudioFs.DIR_INPUT).resolve(sceneTag);
            checkDestination(project, input);
            checkDestination(project, atlases.resolve(sceneTag + ".atlas"));
            checkDestination(project, atlases.resolve(sceneTag + ".png"));
            switch (item.type()) {
                case ANIMATION -> validateFrames(project, path, (AnimationAssetMeta) item.owner, input);
                case PARTICLE -> validateEffect(path, activeRegistry(), project, input);
                case IMAGE -> checkDestination(project, input.resolve(path.getFileName()));
                default -> throw new IllegalStateException("Unsupported placement type");
            }
        } catch (AccessDeniedException | SecurityException denied) {
            throw PlacementSource.unavailable(item.source, denied);
        } catch (IOException failure) {
            var refusal = new StudioAutomation.Failure("CREATION_FAILED");
            refusal.initCause(failure);
            throw refusal;
        }
        return item;
    }

    private static void checkSource(Path project, Path file, boolean directory) {
        try {
            checked(file, directory);
        } catch (IOException | SecurityException failure) {
            throw PlacementSource.unavailable(StudioFs.normalizePath(project.relativize(file).toString()), failure);
        }
    }

    private static Item item(AssetMetaDatabase db, AssetMeta meta, Item old) {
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
        if (db.sourceOwnerCount(source) != 1 || db.findById(meta.id()) != meta
                || db.findUniqueBySourceRelPath(source, meta.type()) != meta) {
            return null;
        }
        if (old != null && old.owner == meta && old.logical.equals(meta.logicalPath()) && old.source.equals(source)) {
            return old;
        }
        return new Item(meta, meta.logicalPath(), source, source.substring(base.length() + 1),
                AssetDisplayInfo.from(meta).displayName());
    }

    private static boolean safe(String path) {
        return !path.isBlank() && !path.contains("\\") && !path.contains(":") && !path.startsWith("/")
                && !path.contains("//") && !path.endsWith("/") && !path.contains("\0")
                && !("/" + path + "/").contains("/../") && !("/" + path + "/").contains("/./");
    }

    private static boolean imageFile(String name) {
        return StudioFs.isImageFile(name) && !name.toLowerCase(Locale.ROOT).endsWith(StudioFs.EXT_WEBP);
    }

    private static void checked(Path file, boolean directory) throws IOException {
        var attrs = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!(directory ? attrs.isDirectory() : attrs.isRegularFile())
                || !file.toRealPath().equals(file)) {
            throw new IOException("Unavailable source");
        }
        if (!Files.isReadable(file)) {
            throw new AccessDeniedException(file.toString());
        }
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

    private static void validateFrames(Path project, Path directory, AnimationAssetMeta meta, Path input)
            throws IOException {
        try {
            StudioAnimationAssets.validate(meta);
        } catch (IllegalArgumentException invalid) {
            throw PlacementSource.invalid(meta.sourceRelPath(), "The animation definition is invalid.", invalid);
        }
        var names = new HashSet<String>();
        try (var frames = Files.newDirectoryStream(directory)) {
            for (var frame : frames) {
                String name = frame.getFileName().toString().toLowerCase(Locale.ROOT);
                if (name.endsWith(".png") && !Files.isDirectory(frame, LinkOption.NOFOLLOW_LINKS)) {
                    checkSource(project, frame, false);
                    checkDestination(input, input.resolve(frame.getFileName()));
                    if (!names.add(name)) {
                        throw new IOException("Ambiguous frame");
                    }
                }
            }
        }
        int count = names.size();
        if (count == 0 || meta.frameCount != count || !Float.isFinite(meta.fps) || meta.fps <= 0
                || meta.clips == null || meta.clips.size == 0
                || meta.currentClip != null && !meta.currentClip.isBlank() && !meta.clips.containsKey(meta.currentClip)) {
            throw PlacementSource.invalid(meta.sourceRelPath(), "The frame count or animation settings are invalid.", null);
        }
        for (var entry : meta.clips) {
            var clip = entry.value;
            if (entry.key.isBlank() || clip == null || clip.start < 0 || clip.end < 0
                    || clip.start >= count || clip.end >= count || (clip.anchorX == null) != (clip.anchorY == null)
                    || clip.anchorX != null && (!Float.isFinite(clip.anchorX) || !Float.isFinite(clip.anchorY))) {
                throw PlacementSource.invalid(meta.sourceRelPath(), "The animation clip is invalid.", null);
            }
        }
    }

    private static void validateEffect(Path file, AssetMetaDatabase db, Path project, Path input) throws IOException {
        var handle = new FileHandle(file.toFile());
        var effect = PlacementSource.effect(handle, StudioFs.normalizePath(project.relativize(file).toString()));
        var standard = new com.badlogic.gdx.graphics.g2d.ParticleEffect();
        standard.loadEmitters(handle);
        var emitters = effect.getEmitters();
        if (emitters.size == 0 || standard.getEmitters().size != emitters.size) {
            throw new IOException("Invalid effect");
        }
        var seen = new HashSet<Path>();
        var images = new FileHandle(project.resolve(StudioFs.DIR_ORIG_IMAGES).toFile());
        var sources = PlacementSource.registeredParticleImages(db, effect);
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
                String requested = StudioFs.DIR_ORIG_IMAGES + "/" + Path.of(path).getFileName();
                if (path.contains("/") && !path.equals(requested)) {
                    throw new IOException("Invalid particle image");
                }
                String source = sources.get(raw);
                if (source == null || db.sourceOwnerCount(source) != 1
                        || db.findUniqueBySourceRelPath(source, AssetType.IMAGE) == null) {
                    throw new IOException("Missing or ambiguous particle image");
                }
                var image = project.resolve(source);
                boolean first = seen.add(image);
                if (first) {
                    checkSource(project, image, false);
                }
                if (!source.equals(requested) || !StudioFs.particleImageSource(handle, images, path).file().toPath().equals(image)
                        || !source.equals(path) && Files.exists(project.resolve(path), LinkOption.NOFOLLOW_LINKS)) {
                    // Report an unreadable registered texture even when the drop is also ambiguous.
                    PlacementSource.image(project, image);
                    throw new IOException("Ambiguous particle image");
                }
                if (first) {
                    checkDestination(input, input.resolve(image.getFileName()));
                }
            }
        }
    }
}
