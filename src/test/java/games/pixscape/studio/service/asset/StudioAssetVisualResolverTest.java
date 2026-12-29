package games.pixscape.studio.service.asset;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import com.badlogic.gdx.utils.ObjectMap;
import games.pixscape.runtime.service.AtlasAssetBinding;
import games.pixscape.runtime.service.TextureRegistry;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import org.junit.After;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static games.pixscape.studio.service.asset.VisualResolverTestSupport.binding;
import static games.pixscape.studio.service.asset.VisualResolverTestSupport.texture;
import static org.junit.Assert.*;

public class StudioAssetVisualResolverTest {

    @After
    public void clearTextureRegistry() {
        TextureRegistry.clear();
    }

    @Test
    public void staticAssets_followAtlasFirstAndStandaloneTypeRules() {
        AssetMetaDatabase db = new AssetMetaDatabase();
        AssetMeta image = register(db, AssetType.IMAGE, "images/hero", "orig/images/hero.webp");
        AssetMeta tile = register(db, AssetType.TILE, "tiles/ground/0", "orig/tiles/ground/0.png");
        AssetMeta noSource = register(db, AssetType.IMAGE, "images/empty", null);
        AssetMeta missing = register(db, AssetType.IMAGE, "images/missing", "orig/images/missing.png");
        AssetMeta directory = register(
                db,
                AssetType.IMAGE,
                "images/directory",
                "orig/images/folder"
        );
        AssetMeta tileset = register(db, AssetType.TILESET, "tiles/ground", "orig/tiles/ground.png");
        AssetMeta particle = register(db, AssetType.PARTICLE, "effects/fire", "orig/effects/fire.p");

        Texture imageTexture = texture(20, 30);
        Texture tileTexture = texture(16, 24);
        TrackingStandaloneAccess standalone = new TrackingStandaloneAccess();
        standalone.textures.put(image.sourceRelPath(), imageTexture);
        standalone.textures.put(tile.sourceRelPath(), tileTexture);

        VisualResolverTestSupport.TrackingAtlasService atlas =
                new VisualResolverTestSupport.TrackingAtlasService("main");
        StudioAssetVisualResolver resolver =
                new StudioAssetVisualResolver(atlas, db::findById, standalone);

        StudioAssetVisual imageStandalone = resolver.resolveFirst(image.id(), null);
        assertNotNull(imageStandalone);
        assertEquals(StudioAssetVisual.Source.STANDALONE, imageStandalone.source());
        assertSame(imageTexture, imageStandalone.texture());
        assertEquals(20, imageStandalone.pixelWidth());
        assertEquals(30, imageStandalone.pixelHeight());
        assertEquals(0f, imageStandalone.u1(), 0f);
        assertEquals(1f, imageStandalone.v2(), 0f);

        StudioAssetVisual tileStandalone = resolver.resolveFirst(tile.id(), " ");
        assertNotNull(tileStandalone);
        assertEquals(StudioAssetVisual.Source.STANDALONE, tileStandalone.source());
        assertSame(tileTexture, tileStandalone.texture());

        assertNull(resolver.resolveFirst(0, "main"));
        assertNull(resolver.resolveFirst(-4, "main"));
        assertNull(resolver.resolveFirst(9999, "main"));
        assertNull(resolver.resolveFirst(noSource.id(), "main"));
        assertNull(resolver.resolveFirst(missing.id(), "main"));
        assertNull(resolver.resolveFirst(directory.id(), "main"));
        assertNull(resolver.resolveFirst(tileset.id(), "main"));
        assertNull(resolver.resolveFirst(particle.id(), "main"));

        Texture atlasTexture = texture(40, 50);
        atlas.publish(
                new TextureAtlas(),
                binding(image.id(), "hero__a" + image.id(), atlasTexture)
        );
        StudioAssetVisual packed = resolver.resolveFirst(image.id(), "main");
        assertNotNull(packed);
        assertEquals(StudioAssetVisual.Source.ATLAS, packed.source());
        assertSame(atlasTexture, packed.texture());
        assertEquals(40, packed.pixelWidth());
        assertEquals(1, atlas.resolveCalls);
    }

    @Test
    public void animationFrames_clampAndReuseOrderedLazyViews() {
        AssetMetaDatabase db = new AssetMetaDatabase();
        AnimationAssetMeta animation = (AnimationAssetMeta) register(
                db,
                AssetType.ANIMATION,
                "animations/hero",
                "orig/animations/hero"
        );
        Texture first = texture(10, 11);
        Texture second = texture(20, 21);
        TrackingStandaloneAccess standalone = new TrackingStandaloneAccess();
        standalone.frames.put(animation.sourceRelPath(), new String[]{
                "orig/animations/hero/01.png",
                "orig/animations/hero/02.png"
        });
        standalone.textures.put("orig/animations/hero/01.png", first);
        standalone.textures.put("orig/animations/hero/02.png", second);

        VisualResolverTestSupport.TrackingAtlasService atlas =
                new VisualResolverTestSupport.TrackingAtlasService("main");
        StudioAssetVisualResolver resolver =
                new StudioAssetVisualResolver(atlas, db::findById, standalone);

        StudioAssetVisual below = resolver.resolveFrame(animation.id(), null, -8);
        StudioAssetVisual above = resolver.resolveFrame(animation.id(), null, 99);
        assertSame(first, below.texture());
        assertEquals(0, below.frameIndex());
        assertSame(second, above.texture());
        assertEquals(1, above.frameIndex());
        assertSame(below, resolver.resolveFirst(animation.id(), null));
        assertSame(above, resolver.resolveFrame(animation.id(), null, 1));
        assertEquals(1, standalone.listAttempts);
        assertEquals(2, standalone.textureAttempts);

        Texture atlasFirst = texture(30, 31);
        Texture atlasSecond = texture(40, 41);
        atlas.publish(
                new TextureAtlas(),
                binding(
                        animation.id(),
                        "hero__a" + animation.id(),
                        atlasFirst,
                        atlasSecond
                )
        );
        StudioAssetVisual packed =
                resolver.resolveFrame(animation.id(), "main", 999);
        assertEquals(StudioAssetVisual.Source.ATLAS, packed.source());
        assertSame(atlasSecond, packed.texture());
        assertEquals(1, packed.frameIndex());
        assertEquals(2, standalone.textureAttempts);
    }

    @Test
    public void animationDirectories_cacheEmptyListingsAndMissingFrames() {
        AssetMetaDatabase db = new AssetMetaDatabase();
        AnimationAssetMeta empty = (AnimationAssetMeta) register(
                db,
                AssetType.ANIMATION,
                "animations/empty",
                "orig/animations/empty"
        );
        AnimationAssetMeta missingFrame = (AnimationAssetMeta) register(
                db,
                AssetType.ANIMATION,
                "animations/missing",
                "orig/animations/missing"
        );
        TrackingStandaloneAccess standalone = new TrackingStandaloneAccess();
        standalone.frames.put(
                missingFrame.sourceRelPath(),
                new String[]{"orig/animations/missing/01.png"}
        );
        StudioAssetVisualResolver resolver = new StudioAssetVisualResolver(
                new VisualResolverTestSupport.TrackingAtlasService("main"),
                db::findById,
                standalone
        );

        assertNull(resolver.resolveFrame(empty.id(), null, 0));
        assertNull(resolver.resolveFrame(empty.id(), null, 0));
        assertNull(resolver.resolveFrame(missingFrame.id(), null, 0));
        assertNull(resolver.resolveFrame(missingFrame.id(), null, 0));

        assertEquals(2, standalone.listAttempts);
        assertEquals(1, standalone.textureAttempts);
    }

    @Test
    public void atlasCache_memoizesHitsMissesAndTracksAtlasIdentity() {
        VisualResolverTestSupport.TrackingAtlasService atlas =
                new VisualResolverTestSupport.TrackingAtlasService("main");
        StudioAssetVisualResolver resolver = new StudioAssetVisualResolver(
                atlas,
                id -> null,
                new TrackingStandaloneAccess()
        );

        TextureAtlas firstAtlas = new TextureAtlas();
        Texture firstTexture = texture(8, 9);
        atlas.publish(firstAtlas, binding(7, "tile__a7", firstTexture));
        StudioAssetVisual first = resolver.resolveFirst(7, "main");
        for (int i = 0; i < 10_000; i++) {
            assertSame(first, resolver.resolveFirst(7, "main"));
        }
        assertEquals(1, resolver.atlasColdResolutions());
        assertEquals(1, atlas.resolveCalls);

        for (int i = 0; i < 10_000; i++) {
            assertNull(resolver.resolveFirst(8, "main"));
        }
        assertEquals(2, resolver.atlasColdResolutions());
        assertEquals(2, atlas.resolveCalls);

        Texture secondTexture = texture(18, 19);
        atlas.publish(
                new TextureAtlas(),
                binding(7, "tile__a7", secondTexture)
        );
        StudioAssetVisual replacement = resolver.resolveFirst(7, "main");
        assertNotSame(first, replacement);
        assertSame(secondTexture, replacement.texture());
        assertEquals(3, resolver.atlasColdResolutions());

        resolver.invalidateAtlasTag("main");
        assertNotSame(replacement, resolver.resolveFirst(7, "main"));
        resolver.invalidateAll();
        assertNotNull(resolver.resolveFirst(7, "main"));
        assertEquals(5, resolver.atlasColdResolutions());
    }

    @Test
    public void atlasCache_scalesByDistinctAssetCountInsteadOfResolutionCount() {
        int assetCount = 100;
        Texture sharedTexture = texture(8, 8);
        AtlasAssetBinding[] bindings = new AtlasAssetBinding[assetCount];
        for (int i = 0; i < assetCount; i++) {
            int assetId = i + 1;
            bindings[i] = binding(
                    assetId,
                    "asset-" + assetId + "__a" + assetId,
                    sharedTexture
            );
        }
        VisualResolverTestSupport.TrackingAtlasService atlas =
                new VisualResolverTestSupport.TrackingAtlasService("main");
        atlas.publish(new TextureAtlas(), bindings);
        StudioAssetVisualResolver resolver = new StudioAssetVisualResolver(
                atlas,
                id -> null,
                new TrackingStandaloneAccess()
        );

        for (int pass = 0; pass < 10_000; pass++) {
            for (int assetId = 1; assetId <= assetCount; assetId++) {
                assertNotNull(resolver.resolveFirst(assetId, "main"));
            }
        }

        assertEquals(assetCount, resolver.atlasColdResolutions());
        assertEquals(assetCount, atlas.resolveCalls);
    }

    @Test
    public void standaloneCache_memoizesHitsMissesAndObservesMetadataChanges() {
        AssetMetaDatabase db = new AssetMetaDatabase();
        AssetMeta image = register(db, AssetType.IMAGE, "images/a", "orig/images/a.png");
        final AssetMeta[] lookup = {image};

        TrackingStandaloneAccess standalone = new TrackingStandaloneAccess();
        Texture firstTexture = texture(12, 13);
        Texture secondTexture = texture(22, 23);
        standalone.textures.put("orig/images/a.png", firstTexture);
        standalone.textures.put("orig/images/b.png", secondTexture);

        StudioAssetVisualResolver resolver = new StudioAssetVisualResolver(
                new VisualResolverTestSupport.TrackingAtlasService("main"),
                id -> id == image.id() ? lookup[0] : null,
                standalone
        );

        StudioAssetVisual first = resolver.resolveFirst(image.id(), null);
        for (int i = 0; i < 10_000; i++) {
            assertSame(first, resolver.resolveFirst(image.id(), null));
        }
        assertEquals(1, standalone.textureAttempts);
        assertEquals(1, resolver.standaloneColdResolutions());

        AssetMeta absentSource = new games.pixscape.studio.asset.ImageAssetMeta(
                image.id(),
                "images/missing",
                "orig/images/missing.png",
                AssetMeta.AssetScope.USER
        );
        lookup[0] = absentSource;
        for (int i = 0; i < 10_000; i++) {
            assertNull(resolver.resolveFirst(image.id(), null));
        }
        assertEquals(2, standalone.textureAttempts);

        lookup[0] = image;
        db.updateSourceRelPath(image.id(), "orig/images/b.png");
        StudioAssetVisual changedSource = resolver.resolveFirst(image.id(), null);
        assertSame(secondTexture, changedSource.texture());
        assertEquals(3, standalone.textureAttempts);

        resolver.invalidateStandalone();
        assertNotSame(changedSource, resolver.resolveFirst(image.id(), null));
        resolver.invalidateMetadata();
        assertNotNull(resolver.resolveFirst(image.id(), null));
        resolver.invalidateAll();
        assertNotNull(resolver.resolveFirst(image.id(), null));
        assertEquals(6, standalone.textureAttempts);
    }

    @Test
    public void projectAnimationListing_matchesExistingCaseInsensitivePngOrder()
            throws Exception {
        Path directory = Files.createTempDirectory("visual-animation-order");
        Files.createFile(directory.resolve("frame10.PNG"));
        Files.createFile(directory.resolve("frame2.png"));
        Files.createFile(directory.resolve("frame1.png"));
        Files.createFile(directory.resolve("ignored.jpg"));
        Files.createDirectory(directory.resolve("nested.png"));

        String[] paths = StudioAssetVisualResolver.listProjectPngFramePaths(
                new FileHandle(directory.toFile()),
                "orig/animations/run"
        );

        assertArrayEquals(new String[]{
                "orig/animations/run/frame1.png",
                "orig/animations/run/frame10.PNG",
                "orig/animations/run/frame2.png"
        }, paths);
    }

    @Test
    public void animationCountAndPlaybackShareOneManifestWithoutPreloadingFrames() {
        AssetMetaDatabase db = new AssetMetaDatabase();
        var animation = register(db, AssetType.ANIMATION, "walk", "orig/animations/walk");
        var empty = register(db, AssetType.ANIMATION, "empty", "orig/animations/empty");
        var image = register(db, AssetType.IMAGE, "image", "orig/images/image.png");
        TrackingStandaloneAccess access = new TrackingStandaloneAccess();
        String[] frames = new String[128];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = animation.sourceRelPath() + "/frame" + i + ".png";
        }
        access.frames.put(animation.sourceRelPath(), frames);
        access.textures.put(frames[0], texture(32, 48));
        var resolver = new StudioAssetVisualResolver(
                new VisualResolverTestSupport.TrackingAtlasService("main"), db::findById, access);
        for (int i = 0; i < 1000; i++) {
            assertEquals(128, resolver.standaloneAnimationFrameCount(animation.id()));
            assertEquals(0, resolver.standaloneAnimationFrameCount(empty.id()));
            assertEquals(0, resolver.standaloneAnimationFrameCount(image.id()));
            assertEquals(0, resolver.standaloneAnimationFrameCount(-1));
            assertEquals(0, resolver.standaloneAnimationFrameCount(99999));
        }
        assertEquals(2, access.listAttempts);
        assertEquals("Counting never loads textures", 0, access.textureAttempts);
        var first = resolver.resolveFirst(animation.id(), null);
        for (int i = 0; i < 1000; i++) {
            assertSame(first, resolver.resolveFirst(animation.id(), "main"));
        }
        assertEquals("Creation and history rebind reuse the same manifest", 2, access.listAttempts);
        assertEquals("Only the first visible frame is loaded", 1, access.textureAttempts);
    }

    @Test
    public void placementRetriesMissingVisualAndExposesOriginalLoaderDefect() throws Exception {
        com.badlogic.gdx.utils.GdxNativesLoader.load();
        var db = new AssetMetaDatabase();
        var animation = (AnimationAssetMeta) register(db, AssetType.ANIMATION, "walk", "walk");
        animation.frameCount = 1;
        var project = Files.createTempDirectory("placement");
        var frame = Files.createDirectory(project.resolve("walk")).resolve("0.png");
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_ARGB),
                "png", frame.toFile());
        var access = new TrackingStandaloneAccess();
        access.frames.put("walk", new String[]{"walk/0.png"});
        var resolver = new StudioAssetVisualResolver(
                new VisualResolverTestSupport.TrackingAtlasService("main"), db::findById, access);
        assertNull(resolver.resolveFirst(animation.id(), null));
        access.defect = new IllegalStateException("Loader defect");
        assertSame(access.defect, assertThrows(IllegalStateException.class,
                () -> resolver.animationForPlacement(project, animation, null, 0)));
        access.defect = null;
        access.textures.put("walk/0.png", texture(2, 2));
        var visual = resolver.animationForPlacement(project, animation, null, 0);
        assertSame(visual, resolver.resolveFirst(animation.id(), null));
        assertEquals(3, access.textureAttempts);
    }

    @Test
    public void animationManifestFollowsSourceMetadataAndExplicitInvalidations() {
        AssetMetaDatabase db = new AssetMetaDatabase();
        var animation = register(db, AssetType.ANIMATION, "walk", "orig/animations/walk");
        TrackingStandaloneAccess access = new TrackingStandaloneAccess();
        var resolver = new StudioAssetVisualResolver(
                new VisualResolverTestSupport.TrackingAtlasService("main"), db::findById, access);
        assertEquals(0, resolver.standaloneAnimationFrameCount(animation.id()));
        access.frames.put(animation.sourceRelPath(), new String[]{"walk/0.png", "walk/1.png"});
        assertEquals("Negative entries stay cached until invalidation", 0,
                resolver.standaloneAnimationFrameCount(animation.id()));
        resolver.invalidateStandalone();
        assertEquals(2, resolver.standaloneAnimationFrameCount(animation.id()));
        access.frames.put("orig/animations/run", new String[]{"run/0.png"});
        db.updateSourceRelPath(animation.id(), "orig/animations/run");
        assertEquals(1, resolver.standaloneAnimationFrameCount(animation.id()));
        resolver.invalidateMetadata();
        assertEquals(1, resolver.standaloneAnimationFrameCount(animation.id()));
        resolver.invalidateImportedPixels(java.util.Set.of(animation.id()));
        assertEquals(1, resolver.standaloneAnimationFrameCount(animation.id()));
        resolver.setAssetMetaLookup(id -> null);
        assertEquals(0, resolver.standaloneAnimationFrameCount(animation.id()));
        assertEquals(5, access.listAttempts);
        assertEquals(0, access.textureAttempts);
    }

    @Test
    public void animationListingUsesDirectoryAttributesInsteadOfPerFrameFileHandleQueries() throws Exception {
        Path directory = Files.createTempDirectory("animation-directory-attributes");
        for (int i = 0; i < 128; i++) {
            Files.createFile(directory.resolve(String.format(java.util.Locale.ROOT, "frame%03d.PNG", i)));
        }
        Files.createDirectory(directory.resolve("nested.png"));
        Files.createFile(directory.resolve("nested.png/hidden.png"));
        Files.createFile(directory.resolve("ignored.txt"));
        FileHandle handle = new FileHandle(directory.toFile()) {
            @Override
            public FileHandle[] list() {
                throw new AssertionError("Use directory attributes, not per-frame FileHandle queries");
            }
        };
        String[] frames = StudioAssetVisualResolver.listProjectPngFramePaths(handle, "orig/animations/walk");
        assertEquals(128, frames.length);
        assertEquals("orig/animations/walk/frame000.PNG", frames[0]);
        assertEquals("orig/animations/walk/frame127.PNG", frames[127]);
    }

    @Test
    public void importedPixelsInvalidateOnlyChangedAssetsUntilAtlasReplacement() {
        AssetMetaDatabase db = new AssetMetaDatabase();
        AssetMeta first = register(db, AssetType.TILE, "tiles/terrain/0", "orig/tiles/terrain/0.png");
        AssetMeta second = register(db, AssetType.TILE, "tiles/terrain/1", "orig/tiles/terrain/1.png");
        Texture standaloneTexture = texture(8, 8), oldPacked = texture(16, 16), newPacked = texture(32, 32);
        TrackingStandaloneAccess standalone = new TrackingStandaloneAccess();
        standalone.textures.put(first.sourceRelPath(), standaloneTexture);
        final TextureAtlas[] current = {new TextureAtlas()};
        final AtlasAssetBinding[] firstBinding = {binding(first.id(), "first", oldPacked)};
        AtlasAssetBinding unchanged = binding(second.id(), "second", oldPacked);
        games.pixscape.runtime.service.AtlasRuntimeService atlas = new games.pixscape.runtime.service.AtlasRuntimeService() {
            @Override
            public com.badlogic.gdx.utils.Array<String> listTags() {
                return new com.badlogic.gdx.utils.Array<>(new String[]{"scene1"});
            }

            @Override
            public TextureAtlas getAtlas(String tag) {
                return current[0];
            }

            @Override
            public AtlasAssetBinding resolveBinding(int id, String tag) {
                return id == first.id() ? firstBinding[0] : unchanged;
            }
        };
        StudioAssetVisualResolver resolver = new StudioAssetVisualResolver(atlas, db::findById, standalone);
        assertSame(oldPacked, resolver.resolveFirst(first.id(), "scene1").texture());
        resolver.invalidateImportedPixels(java.util.Set.of(first.id()));
        resolver.invalidateAtlasTag("scene1"); // Cache clearing alone must not make old pixels current.
        assertSame(standaloneTexture, resolver.resolveFirst(first.id(), "scene1").texture());
        assertSame(oldPacked, resolver.resolveFirst(second.id(), "scene1").texture());
        current[0] = new TextureAtlas();
        firstBinding[0] = binding(first.id(), "first", newPacked);
        resolver.invalidateAtlasTag("scene1");
        assertSame(newPacked, resolver.resolveFirst(first.id(), "scene1").texture());
        resolver.invalidateImportedPixels(java.util.Set.of(first.id()));
        current[0] = null;
        resolver.invalidateAll();
        current[0] = new TextureAtlas();
        assertSame(newPacked, resolver.resolveFirst(first.id(), "scene1").texture());
    }

    private static AssetMeta register(AssetMetaDatabase db,
                                      AssetType type,
                                      String logicalPath,
                                      String sourcePath) {
        return db.registerIfAbsent(
                type,
                logicalPath,
                sourcePath,
                AssetMeta.AssetScope.USER
        );
    }

    private static final class TrackingStandaloneAccess
            implements StudioAssetVisualResolver.StandaloneAssetAccess {
        final ObjectMap<String, Texture> textures = new ObjectMap<>();
        final ObjectMap<String, String[]> frames = new ObjectMap<>();
        int textureAttempts;
        RuntimeException defect;
        int listAttempts;

        @Override
        public Texture resolveTexture(String projectRelativePath) {
            textureAttempts++;
            if (defect != null) {
                throw defect;
            }
            return textures.get(projectRelativePath);
        }

        @Override
        public String[] listPngFramePaths(String projectRelativeDirectory) {
            listAttempts++;
            String[] paths = frames.get(projectRelativeDirectory);
            return paths != null ? paths : new String[0];
        }
    }
}
