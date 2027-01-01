package games.pixscape.studio.service.asset;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import com.badlogic.gdx.utils.IntMap;
import com.badlogic.gdx.utils.ObjectMap;
import games.pixscape.runtime.service.AtlasAssetBinding;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.runtime.service.TextureRegistry;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.StandaloneTextureCache;

import java.util.Locale;
import java.util.Objects;
import java.util.function.IntFunction;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.FileVisitOption;

/**
 * Resolves a Studio {@code assetId + atlasTag} to an immutable visual view.
 *
 * <p>An indexed atlas binding always wins. A null or blank atlas tag only
 * disables that atlas attempt; it does not disable standalone resolution.
 * Invalid asset IDs are rejected locally and are never passed to the strict
 * Runtime APIs.</p>
 *
 * <p>Standalone IMAGE and TILE assets use their metadata {@code sourceRelPath}
 * as an image file (PNG, JPG, JPEG or WEBP). TILE sources produced from a
 * spritesheet are the individual split images, never the preserved tileset
 * sheet. Directory tilesets likewise give each TILE its individual image while
 * the TILESET source remains null. TILESET is metadata/profile ownership and is
 * not standalone-drawable. PARTICLE keeps its separate
 * {@code effectPath + atlasTag} pipeline and is not resolved standalone here.</p>
 *
 * <p>An ANIMATION asset ID identifies the whole animation. Its atlas binding is
 * the ordered frame group. Standalone animation metadata points to a directory;
 * its PNG paths are compiled and sorted once, and textures are loaded lazily by
 * frame. Frame indexes clamp to the first frame below zero and the last frame
 * past the end. No path is inferred from logical paths, display names or atlas
 * region names.</p>
 *
 * <p>Positive and negative results are cached. Atlas cache validity is tied to
 * the exact {@link TextureAtlas} instance published under a tag. Standalone
 * entries observe the metadata instance, type and source path. Resolution is
 * allocation-free after warm-up for an unchanged publication and metadata
 * state.</p>
 */
public final class StudioAssetVisualResolver {

    public interface StandaloneAssetAccess {
        Texture resolveTexture(String projectRelativePath);

        String[] listPngFramePaths(String projectRelativeDirectory);
    }

    private static final String[] NO_FRAME_PATHS = new String[0];

    private final AtlasRuntimeService atlasRuntimeService;
    private final StandaloneAssetAccess standaloneAccess;
    private final ObjectMap<String, AtlasVisualBucket> atlasBuckets = new ObjectMap<>();
    private final ObjectMap<String, StaleImportedAtlas> staleImportAtlases = new ObjectMap<>();

    private static final class StaleImportedAtlas {
        final TextureAtlas atlas;
        final com.badlogic.gdx.utils.IntSet assetIds = new com.badlogic.gdx.utils.IntSet();

        StaleImportedAtlas(TextureAtlas atlas) {
            this.atlas = atlas;
        }
    }

    /**
     * Existing atlas pixels remain stale until that tag receives a new atlas instance.
     */
    public void invalidateImportedPixels(java.util.Set<Integer> changedIds) {
        for (String tag : atlasRuntimeService.listTags()) {
            TextureAtlas atlas = atlasRuntimeService.getAtlas(tag);
            StaleImportedAtlas stale = staleImportAtlases.get(tag);
            if (stale == null || stale.atlas != atlas) {
                stale = new StaleImportedAtlas(atlas);
                staleImportAtlases.put(tag, stale);
            }
            AtlasVisualBucket bucket = atlasBuckets.get(tag);
            for (int id : changedIds) {
                stale.assetIds.add(id);
                if (bucket != null) bucket.byAssetId.remove(id);
            }
        }
        standaloneByAssetId.clear();
    }

    private final IntMap<StandaloneVisualEntry> standaloneByAssetId = new IntMap<>();

    private IntFunction<AssetMeta> assetMetaLookup;
    private int atlasColdResolutions;
    private int standaloneColdResolutions;
    private int standaloneLoadAttempts;

    public StudioAssetVisualResolver(AtlasRuntimeService atlasRuntimeService,
                                     IntFunction<AssetMeta> assetMetaLookup,
                                     StandaloneAssetAccess standaloneAccess) {
        this.atlasRuntimeService =
                Objects.requireNonNull(atlasRuntimeService, "atlasRuntimeService");
        this.assetMetaLookup = assetMetaLookup != null ? assetMetaLookup : id -> null;
        this.standaloneAccess =
                Objects.requireNonNull(standaloneAccess, "standaloneAccess");
    }

    public static StandaloneAssetAccess projectStandaloneAccess() {
        return new StandaloneAssetAccess() {
            @Override
            public Texture resolveTexture(String projectRelativePath) {
                return StandaloneTextureCache.getOrLoadProjectRelative(
                        projectRelativePath
                );
            }

            @Override
            public String[] listPngFramePaths(String projectRelativeDirectory) {
                ProjectConfig cfg = ProjectConfig.getInstance();
                if (cfg == null
                        || cfg.projectFileName == null
                        || cfg.projectFileName.isBlank()
                        || projectRelativeDirectory == null
                        || projectRelativeDirectory.isBlank()) {
                    return NO_FRAME_PATHS;
                }

                FileHandle directory = StudioFs.requireStudioProjectDir(cfg)
                        .child(projectRelativeDirectory);
                return listProjectPngFramePaths(
                        directory,
                        projectRelativeDirectory
                );
            }
        };
    }

    static String[] listProjectPngFramePaths(FileHandle directory,
                                             String projectRelativeDirectory) {
        if (directory == null
                || !directory.exists()
                || !directory.isDirectory()
                || isBlank(projectRelativeDirectory)) {
            return NO_FRAME_PATHS;
        }

        try {
            return scanFrames(directory.file().toPath(), projectRelativeDirectory);
        } catch (IOException | UncheckedIOException failure) {
            // Optional previews cache a missing or unreadable directory as an empty result.
            return NO_FRAME_PATHS;
        }
    }

    public static String[] scanFrames(Path directory, String projectRelativeDirectory) throws IOException {
        // Files.find reuses attributes supplied by directory enumeration (notably on Windows).
        // FileHandle.list + child.isDirectory performs another filesystem query for every frame.
        // Depth one and FOLLOW_LINKS retain the existing flat directory/file-link semantics.
        try (var frames = Files.find(directory, 1,
                (path, attributes) -> attributes.isRegularFile()
                        && path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".png"),
                FileVisitOption.FOLLOW_LINKS)) {
            return frames.map(path -> path.getFileName().toString())
                    .sorted(String.CASE_INSENSITIVE_ORDER)
                    .map(name -> projectRelativeDirectory + "/" + name)
                    .toArray(String[]::new);
        }
    }

    /** Explicit placement must retry negative previews and share the validated manifest with playback. */
    public StudioAssetVisual animationForPlacement(Path project, AnimationAssetMeta meta, String atlasTag, int frame) {
        String relative = meta.sourceRelPath();
        String[] paths;
        try {
            paths = scanFrames(project.resolve(relative), relative);
        } catch (UncheckedIOException failure) {
            throw PlacementSource.unavailable(relative, failure.getCause());
        } catch (IOException | SecurityException failure) {
            throw PlacementSource.unavailable(relative, failure);
        }
        if (paths.length != meta.frameCount) {
            throw PlacementSource.invalid(relative,
                    "Expected " + meta.frameCount + " animation frames and found " + paths.length + ".", null);
        }
        for (String path : paths) {
            PlacementSource.image(project, project.resolve(path));
        }

        var entry = new StandaloneVisualEntry(meta, AssetType.ANIMATION, relative, paths);
        var visual = resolveAtlasFrame(meta.id(), atlasTag, frame);
        if (visual == null) {
            // A required texture load must preserve the original exception, unlike a preview miss.
            standaloneLoadAttempts++;
            var texture = standaloneAccess.resolveTexture(paths[frame]);
            if (texture == null) {
                throw new IllegalStateException("Validated animation has no initial visual");
            }
            visual = standaloneVisual(texture, frame);
            entry.frameVisuals[frame] = visual;
            entry.frameLoadAttempted[frame] = true;
        }
        standaloneByAssetId.put(meta.id(), entry);
        return visual;
    }

    /**
     * Shares the complete standalone frame manifest with creation, history rebind and playback.
     * Enumerates once on a cold animation; subsequent counts are O(1), without loading textures.
     * Metadata/source changes and the existing import/project invalidation boundaries rebuild it.
     */
    public int standaloneAnimationFrameCount(int assetId) {
        if (assetId <= 0) {
            return 0;
        }
        AssetMeta meta = assetMetaLookup.apply(assetId);
        if (meta == null || meta.type() != AssetType.ANIMATION) {
            return 0;
        }
        return standaloneEntry(assetId, meta).framePaths.length;
    }

    public StudioAssetVisual resolveFirst(int assetId, String atlasTag) {
        return resolveFrame(assetId, atlasTag, 0);
    }

    public StudioAssetVisual resolveFrame(int assetId,
                                          String atlasTag,
                                          int frameIndex) {
        if (assetId <= 0) return null;

        StudioAssetVisual atlasVisual =
                resolveAtlasFrame(assetId, atlasTag, frameIndex);
        if (atlasVisual != null) return atlasVisual;

        return resolveStandaloneFrame(assetId, frameIndex);
    }

    public void setAssetMetaLookup(IntFunction<AssetMeta> assetMetaLookup) {
        this.assetMetaLookup =
                Objects.requireNonNull(assetMetaLookup, "assetMetaLookup");
        invalidateMetadata();
    }

    public void invalidateAtlasTag(String atlasTag) {
        if (!isBlank(atlasTag)) {
            atlasBuckets.remove(atlasTag);
            StaleImportedAtlas stale = staleImportAtlases.get(atlasTag);
            if (stale != null && stale.atlas != atlasRuntimeService.getAtlas(atlasTag))
                staleImportAtlases.remove(atlasTag);
        }
    }

    public void invalidateMetadata() {
        standaloneByAssetId.clear();
    }

    public void invalidateStandalone() {
        standaloneByAssetId.clear();
    }

    public void invalidateAll() {
        atlasBuckets.clear();
        staleImportAtlases.clear();
        standaloneByAssetId.clear();
    }

    private StudioAssetVisual resolveAtlasFrame(int assetId,
                                                String atlasTag,
                                                int frameIndex) {
        if (isBlank(atlasTag)) return null;

        TextureAtlas atlas = atlasRuntimeService.getAtlas(atlasTag);
        if (atlas == null) return null;
        StaleImportedAtlas stale = staleImportAtlases.get(atlasTag);
        if (stale != null && stale.atlas == atlas && stale.assetIds.contains(assetId)) return null;
        if (stale != null && stale.atlas != atlas) staleImportAtlases.remove(atlasTag);

        AtlasVisualBucket bucket = atlasBuckets.get(atlasTag);
        if (bucket == null || bucket.atlas != atlas) {
            bucket = new AtlasVisualBucket(atlas);
            atlasBuckets.put(atlasTag, bucket);
        }

        AtlasVisualEntry entry = bucket.byAssetId.get(assetId);
        if (entry == null) {
            atlasColdResolutions++;
            AtlasAssetBinding binding =
                    atlasRuntimeService.resolveBinding(assetId, atlasTag);
            entry = new AtlasVisualEntry(binding);
            bucket.byAssetId.put(assetId, entry);
        }
        if (entry.binding == null) return null;

        int clamped = clampFrame(frameIndex, entry.binding.regionCount());
        StudioAssetVisual visual = entry.frames[clamped];
        if (visual != null) return visual;

        TextureAtlas.AtlasRegion region = entry.binding.regionAt(clamped);
        visual = new StudioAssetVisual(region.getTexture(), entry.binding.frameAt(clamped), clamped);
        entry.frames[clamped] = visual;
        return visual;
    }

    private StudioAssetVisual resolveStandaloneFrame(int assetId, int frameIndex) {
        AssetMeta meta = assetMetaLookup.apply(assetId);
        StandaloneVisualEntry entry = standaloneEntry(assetId, meta);

        if (entry.type == AssetType.ANIMATION) {
            if (entry.framePaths.length == 0) return null;
            int clamped = clampFrame(frameIndex, entry.framePaths.length);
            if (entry.frameLoadAttempted[clamped]) {
                return entry.frameVisuals[clamped];
            }
            entry.frameLoadAttempted[clamped] = true;
            entry.frameVisuals[clamped] =
                    loadStandaloneTexture(entry.framePaths[clamped], clamped);
            return entry.frameVisuals[clamped];
        }
        return entry.staticVisual;
    }

    public java.util.Set<String> placementFrames(AnimationAssetMeta animation) {
        return java.util.Set.of(standaloneEntry(animation.id(), animation).framePaths);
    }

    private StandaloneVisualEntry standaloneEntry(int assetId, AssetMeta meta) {
        StandaloneVisualEntry entry = standaloneByAssetId.get(assetId);
        if (entry == null || !entry.matches(meta)) {
            standaloneColdResolutions++;
            entry = buildStandaloneEntry(meta);
            standaloneByAssetId.put(assetId, entry);
        }

        return entry;
    }

    private StandaloneVisualEntry buildStandaloneEntry(AssetMeta meta) {
        if (meta == null) {
            return new StandaloneVisualEntry(
                    null,
                    null,
                    null,
                    (StudioAssetVisual) null
            );
        }

        AssetType type = meta.type();
        String sourcePath = meta.sourceRelPath();
        if (type == AssetType.ANIMATION) {
            String[] paths = !isBlank(sourcePath)
                    ? standaloneAccess.listPngFramePaths(sourcePath)
                    : NO_FRAME_PATHS;
            if (paths == null) paths = NO_FRAME_PATHS;
            return new StandaloneVisualEntry(meta, type, sourcePath, paths);
        }

        StudioAssetVisual visual = null;
        if ((type == AssetType.IMAGE || type == AssetType.TILE)
                && isSupportedImagePath(sourcePath)) {
            visual = loadStandaloneTexture(sourcePath, 0);
        }
        return new StandaloneVisualEntry(meta, type, sourcePath, visual);
    }

    private StudioAssetVisual loadStandaloneTexture(String sourcePath,
                                                    int frameIndex) {
        standaloneLoadAttempts++;
        Texture texture;
        try {
            texture = standaloneAccess.resolveTexture(sourcePath);
        } catch (RuntimeException ignored) {
            return null;
        }
        return texture == null ? null : standaloneVisual(texture, frameIndex);
    }

    private static StudioAssetVisual standaloneVisual(Texture texture, int frameIndex) {
        return new StudioAssetVisual(
                StudioAssetVisual.Source.STANDALONE,
                texture,
                TextureRegistry.handleOf(texture),
                0f,
                0f,
                1f,
                1f,
                texture.getWidth(),
                texture.getHeight(),
                frameIndex
        );
    }

    private static int clampFrame(int frameIndex, int frameCount) {
        if (frameIndex < 0) return 0;
        if (frameIndex >= frameCount) return frameCount - 1;
        return frameIndex;
    }

    private static boolean isSupportedImagePath(String sourcePath) {
        if (isBlank(sourcePath)) return false;
        String lower = sourcePath.toLowerCase(Locale.ROOT);
        return lower.endsWith(".png")
                || lower.endsWith(".jpg")
                || lower.endsWith(".jpeg")
                || lower.endsWith(".webp");
    }

    private static boolean isBlank(String value) {
        if (value == null || value.length() == 0) return true;
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isWhitespace(value.charAt(i))) return false;
        }
        return true;
    }

    int atlasColdResolutions() {
        return atlasColdResolutions;
    }

    int standaloneColdResolutions() {
        return standaloneColdResolutions;
    }

    int standaloneLoadAttempts() {
        return standaloneLoadAttempts;
    }

    private static final class AtlasVisualBucket {
        final TextureAtlas atlas;
        final IntMap<AtlasVisualEntry> byAssetId = new IntMap<>();

        AtlasVisualBucket(TextureAtlas atlas) {
            this.atlas = atlas;
        }
    }

    private static final class AtlasVisualEntry {
        final AtlasAssetBinding binding;
        final StudioAssetVisual[] frames;

        AtlasVisualEntry(AtlasAssetBinding binding) {
            this.binding = binding;
            this.frames = binding != null
                    ? new StudioAssetVisual[binding.regionCount()]
                    : null;
        }
    }

    private static final class StandaloneVisualEntry {
        final AssetMeta observedMeta;
        final AssetType type;
        final String sourcePath;
        final StudioAssetVisual staticVisual;
        final String[] framePaths;
        final StudioAssetVisual[] frameVisuals;
        final boolean[] frameLoadAttempted;

        StandaloneVisualEntry(AssetMeta observedMeta,
                              AssetType type,
                              String sourcePath,
                              StudioAssetVisual staticVisual) {
            this.observedMeta = observedMeta;
            this.type = type;
            this.sourcePath = sourcePath;
            this.staticVisual = staticVisual;
            this.framePaths = NO_FRAME_PATHS;
            this.frameVisuals = null;
            this.frameLoadAttempted = null;
        }

        StandaloneVisualEntry(AssetMeta observedMeta,
                              AssetType type,
                              String sourcePath,
                              String[] framePaths) {
            this.observedMeta = observedMeta;
            this.type = type;
            this.sourcePath = sourcePath;
            this.staticVisual = null;
            this.framePaths = framePaths;
            this.frameVisuals = new StudioAssetVisual[framePaths.length];
            this.frameLoadAttempted = new boolean[framePaths.length];
        }

        boolean matches(AssetMeta meta) {
            return observedMeta == meta
                    && (meta == null
                    || (type == meta.type()
                    && Objects.equals(sourcePath, meta.sourceRelPath())));
        }
    }
}
