package games.pixscape.studio.service.atlas;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.headless.HeadlessFiles;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.ParticleEffect;
import com.badlogic.gdx.graphics.g2d.ParticleEmitter;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;
import com.badlogic.gdx.utils.Array;
import games.pixscape.runtime.service.AtlasAssetIndex;
import games.pixscape.runtime.service.NormalMapAtlas;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetMeta.AssetScope;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.helper.InternalAssets;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Cut;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Format;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Key;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Plan;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Source;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.*;

public class WorldAtlasPackerTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();
    private Path project;
    private Path output;
    private WorldAtlasPacker packer;
    private final AssetMetaDatabase catalog = new AssetMetaDatabase();

    @Before
    public void setup() throws IOException {
        project = temp.newFolder("author").toPath();
        output = temp.newFolder("private").toPath();
        packer = new WorldAtlasPacker(project, output, "scene5", new Format(24, 16, 8));
    }

    private Source solid(String name, int w, int h, int color) throws IOException {
        var image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                image.setRGB(x, y, color);
            }
        }
        Path path = Path.of(name + ".png");
        Files.createDirectories(project.resolve(path).getParent());
        assertTrue(ImageIO.write(image, "png", project.resolve(path).toFile()));
        return new Source(new Key(name, -1), path, null);
    }

    private static TextureAtlasData read(Plan plan) {
        FileHandle file = new FileHandle(plan.descriptor().toFile());
        return new TextureAtlasData(file, file.parent(), false);
    }

    private static void color(Plan plan, Key key, int expected) throws IOException {
        var s = plan.regions().get(key).slot();
        var page = ImageIO.read(plan.pages().get(s.page()).toFile());
        for (int y = -1; y <= s.height(); y++) {
            for (int x = -1; x <= s.width(); x++) {
                assertEquals(expected, page.getRGB(s.x() + x, s.y() + y));
            }
        }
    }

    @Test
    public void acceptsRectangularPagesAndUsesTheRuntimeReaderForIndexedAliasesAndTransparentFrames() throws Exception {
        var a = solid("step__a1/step__a1_0000", 8, 6, 0x7d235679);
        var b = solid("step__a1/step__a1_0001", 8, 6, 0x7d235679);
        var c = solid("step__a1/step__a1_0002", 8, 6, 0);
        var animation = (AnimationAssetMeta) catalog.registerIfAbsent(AssetType.ANIMATION, "animations/step", "step__a1", AssetScope.USER);
        animation.frameCount = 3;
        var paths = Set.of(c.path().toString(), a.path().toString(), b.path().toString());
        var sources = WorldAtlasPacker.sources(paths, catalog);
        Plan plan = packer.pack(sources, Set.of(), null).plan();
        var data = read(plan);
        assertEquals(1, data.getPages().size);
        assertEquals(Texture.TextureFilter.Nearest, data.getPages().first().minFilter);
        var index = AtlasAssetIndex.fromDescriptor("scene5", data);
        try {
            var binding = index.get(1);
            assertEquals(3, binding.regionCount());
            assertEquals(0, binding.frameAt(0).index);
            assertEquals(1, binding.frameAt(1).index);
            assertEquals(2, binding.frameAt(2).index);
            var first = binding.frameAt(0);
            assertEquals(24, first.page.width);
            assertEquals(16, first.page.height);
            assertEquals(first.x / 24f, first.u1(), 0.00001f);
            assertEquals(first.y / 16f, first.v1(), 0.00001f);
            assertEquals(first.x, binding.frameAt(1).x);
            assertEquals(first.y, binding.frameAt(1).y);
            assertNull(index.get(2));
        } finally {
            index.dispose();
        }
        color(plan, new Key("step__a1", 1), 0x7d235679);
        var blank = plan.regions().get(new Key("step__a1", 2)).slot();
        assertEquals(0, ImageIO.read(plan.pages().get(blank.page()).toFile()).getRGB(blank.x(), blank.y()) >>> 24);
        assertEquals((2 * 10 * 8 + 9) / (24.0 * 16), plan.occupancy(), 0);
        assertThrows(IllegalArgumentException.class,
                () -> WorldAtlasPacker.sources(Set.of(a.path().toString(), b.path().toString()), catalog));
        assertThrows(IllegalArgumentException.class,
                () -> WorldAtlasPacker.sources(Set.of(a.path().toString(), "step__a1/step__a1_0.png", c.path().toString()), catalog));
    }

    @Test
    public void oneReimportReplacesOnlyItsPageAndKeepsTheReadableOldSet() throws Exception {
        Source a = solid("a__a1", 22, 14, 0xffff0000);
        Source b = solid("b__a2", 22, 14, 0xff0000ff);
        var inputs = List.of(a, b);
        var first = packer.pack(inputs, Set.of(), null).plan();
        assertEquals(3, first.pages().size());
        var same = packer.pack(List.of(b, a), Set.of(), first);
        assertSame(first, same.plan());
        assertEquals(0, same.reads());
        assertEquals(0, same.encoded());
        assertEquals(0, same.bytesWritten());
        var original = project.resolve(a.path());
        FileTime time = Files.getLastModifiedTime(original);
        solid("a__a1", 22, 14, 0xff436fa1);
        Files.setLastModifiedTime(original, time);
        var next = packer.pack(inputs, Set.of(a.path()), first);
        assertEquals(1, next.reads());
        assertEquals(1, next.encoded());
        int page = first.regions().get(a.key()).slot().page();
        assertEquals(first.regions().get(a.key()).slot(), next.plan().regions().get(a.key()).slot());
        assertNotEquals(first.descriptor(), next.plan().descriptor());
        for (int id : first.pages().keySet()) {
            assertEquals(id != page, next.plan().pages().get(id).equals(first.pages().get(id)));
        }
        color(first, a.key(), 0xffff0000);
        color(next.plan(), a.key(), 0xff436fa1);
        assertSame(next.plan(), packer.pack(inputs, Set.of(a.path()), next.plan()).plan());
        assertFalse(Files.exists(project.resolve("atlases")));
        assertThrows(IllegalArgumentException.class, () -> new WorldAtlasPacker(project, output, "other",
                new Format(24, 16, 8)).pack(inputs, Set.of(), first));
    }

    @Test
    public void detachReleasesOnlyTheEditedAliasAndNeverCopiesUnchangedPages() throws Exception {
        var a = solid("a__a1", 22, 14, 0xffff0000);
        var b = solid("b__a2", 22, 14, 0xffff0000);
        var single = packer.pack(List.of(a), Set.of(), null).plan();
        var both = packer.pack(List.of(a, b), Set.of(), single);
        assertEquals(0, both.encoded());
        assertEquals(single.pages(), both.plan().pages());
        assertEquals(single.occupancy(), both.plan().occupancy(), 0);
        var page = single.regions().get(a.key()).slot().page();
        var noA = packer.pack(List.of(b), Set.of(), both.plan());
        assertEquals(0, noA.encoded());
        assertEquals(0, noA.reads());
        assertEquals(single.pages(), noA.plan().pages());
        solid("b__a2", 22, 14, 0xff00ff00);
        var separated = packer.pack(List.of(a, b), Set.of(b.path()), both.plan());
        assertEquals(1, separated.encoded());
        assertEquals(single.pages().get(page), separated.plan().pages().get(page));
        color(separated.plan(), a.key(), 0xffff0000);
        color(separated.plan(), b.key(), 0xff00ff00);
        var retired = packer.pack(List.of(b), Set.of(), separated.plan());
        assertFalse(retired.plan().pages().containsKey(page));
        assertEquals(0, retired.encoded());
        color(both.plan(), b.key(), 0xffff0000);
    }

    @Test
    public void catalogIdsSeparateHomonymsAndFrameOrderMatchesStandalonePlayback() throws Exception {
        solid("a/stone", 1, 1, 0xffff0000);
        solid("b/stone", 1, 1, 0xff00ff00);
        solid("actor/frame0", 1, 1, 0xff0000ff);
        solid("actor/frame1", 1, 1, 0xffff00ff);
        catalog.registerIfAbsent(AssetType.IMAGE, "first", "a/stone.png", AssetScope.USER);
        catalog.registerIfAbsent(AssetType.IMAGE, "second", "b/stone.png", AssetScope.USER);
        var animation = (AnimationAssetMeta) catalog.registerIfAbsent(AssetType.ANIMATION, "walk", "actor", AssetScope.USER);
        animation.frameCount = 2;
        var paths = Set.of("actor/frame1.png", "a/stone.png", "actor/frame0.png", "b/stone.png");
        var plan = packer.pack(WorldAtlasPacker.sources(paths, catalog), Set.of(), null).plan();
        color(plan, new Key("stone__a1", -1), 0xffff0000);
        color(plan, new Key("stone__a2", -1), 0xff00ff00);
        color(plan, new Key("actor__a3", 0), 0xff0000ff);
        color(plan, new Key("actor__a3", 1), 0xffff00ff);
    }

    @Test
    public void sharedSheetReimportInvalidatesEveryCellWithOneRead() throws Exception {
        String path = "orig/tiles/grid.png";
        var sheet = (games.pixscape.studio.asset.TilesetAssetMeta) catalog.registerIfAbsent(
                AssetType.TILESET, "grid", path, AssetScope.USER);
        sheet.tileWidth = sheet.tileHeight = 1;
        var ids = new com.badlogic.gdx.utils.IntSet();
        for (int i = 0; i < 2; i++) {
            var tile = (TileAssetMeta) catalog.registerIfAbsent(AssetType.TILE, "grid/" + i, path, AssetScope.USER);
            tile.tilesetId = sheet.id();
            tile.sheetIndex = tile.cellX = i;
            tile.cellY = 0;
            ids.add(tile.id());
        }
        var sources = WorldAtlasPacker.sources(Set.of(), catalog, ids);
        var file = solid("orig/tiles/grid", 2, 1, 0xffff0000).path();
        var first = packer.pack(sources, Set.of(), null);
        assertEquals(1, first.reads());
        var changed = new BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB);
        changed.setRGB(0, 0, 0xff00ff00);
        changed.setRGB(1, 0, 0xff0000ff);
        assertTrue(ImageIO.write(changed, "png", project.resolve(file).toFile()));
        var second = packer.pack(sources, Set.of(file), first.plan());
        assertEquals(1, second.reads());
        assertEquals(1, second.encoded());
        color(second.plan(), new Key("0__a2", -1), 0xff00ff00);
        color(second.plan(), new Key("1__a3", -1), 0xff0000ff);
    }

    @Test
    public void cutsUseTheOriginalTopLeftCoordinatesAndDecodeTheSheetOnce() throws Exception {
        var sheet = new BufferedImage(34, 24, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 24; y++) {
            for (int x = 0; x < 34; x++) {
                sheet.setRGB(x, y, 0xff0000ff | x << 16 | y << 8);
            }
        }
        var file = Path.of("sheet.png");
        ImageIO.write(sheet, "png", project.resolve(file).toFile());
        var left = new Source(new Key("left__a2", -1), file, new Cut(1, 4, 6, 5));
        var right = new Source(new Key("right__a3", -1), file, new Cut(28, 19, 6, 5));
        var result = packer.pack(List.of(right, left), Set.of(), null);
        assertEquals(1, result.reads());
        for (var entry : List.of(left, right)) {
            var s = result.plan().regions().get(entry.key()).slot();
            var img = ImageIO.read(result.plan().pages().get(s.page()).toFile());
            for (int y = -1; y <= 5; y++) {
                for (int x = -1; x <= 6; x++) {
                    int rgb = sheet.getRGB(entry.cut().x() + Math.clamp(x, 0, 5), entry.cut().y() + Math.clamp(y, 0, 4));
                    assertEquals(rgb, img.getRGB(s.x() + x, s.y() + y));
                }
            }
        }
        var invalid = new Source(right.key(), file, new Cut(29, 19, 6, 5));
        assertThrows(IllegalArgumentException.class, () -> packer.pack(List.of(invalid), Set.of(), result.plan()));
    }

    @Test
    public void embeddedNormalUsesRawOpaqueRgbEvenWhenBothAlphasAreZero() throws Exception {
        var tile = solid("tile__a1", 5, 6, 0);
        var map = solid("normal", 5, 6, 0x0013d2ee);
        var meta = (TileAssetMeta) catalog.registerIfAbsent(AssetType.TILE, "tiles/tile", "tile__a1.png", AssetScope.USER);
        meta.normalSourceRelPath = map.path().toString();
        var sources = WorldAtlasPacker.sources(Set.of(tile.path().toString()), catalog);
        var result = packer.pack(sources, Set.of(), null);
        assertEquals(2, result.reads());
        var normal = new Key(NormalMapAtlas.PREFIX + meta.id(), -1);
        color(result.plan(), normal, 0xff13d2ee);
        assertNotEquals(result.plan().regions().get(tile.key()).slot(), result.plan().regions().get(normal).slot());
        var originalFiles = files();
        solid("normal", 4, 6, 0xffaabbcc);
        var problem = assertThrows(IllegalArgumentException.class, () -> packer.pack(sources, Set.of(map.path()), result.plan()));
        assertTrue(problem.getMessage(), problem.getMessage().contains("dimensions"));
        assertEquals(originalFiles, files());
        color(result.plan(), normal, 0xff13d2ee);
        Files.delete(project.resolve(map.path()));
        var missing = assertThrows(NoSuchFileException.class, () -> packer.pack(sources, Set.of(map.path()), result.plan()));
        assertTrue(missing.getFile().endsWith("normal.png"));
    }

    private List<Path> files() throws IOException {
        try (var stream = Files.list(output)) {
            return stream.sorted().toList();
        }
    }

    @Test
    public void failedReadAndLateDescriptorRejectionPreserveTheEntirePreviousPlan() throws Exception {
        var a = solid("sprite__a7", 9, 4, 0xff61af56);
        var plan = packer.pack(List.of(a), Set.of(), null).plan();
        var originalFiles = files();
        byte[] text = Files.readAllBytes(plan.descriptor());
        var png = plan.pages().get(0);
        byte[] page = Files.readAllBytes(png);
        Files.write(project.resolve(a.path()), new byte[]{1, 2, 3});
        var error = assertThrows(IOException.class, () -> packer.pack(List.of(a), Set.of(a.path()), plan));
        assertTrue(error.getMessage().contains("sprite__a7.png"));
        solid("sprite__a7", 9, 4, 0xff61af56);
        var other = solid("collision__a7", 20, 10, 0xffc12468);
        assertThrows(IllegalStateException.class, () -> packer.pack(List.of(a, other), Set.of(a.path()), plan));
        assertEquals(originalFiles, files());
        assertArrayEquals(text, Files.readAllBytes(plan.descriptor()));
        assertArrayEquals(page, Files.readAllBytes(png));
        AtlasAssetIndex.fromDescriptor("scene5", read(plan)).dispose();
        color(plan, a.key(), 0xff61af56);
        assertSame(plan, packer.pack(List.of(a), Set.of(a.path()), plan).plan());
        assertThrows(IllegalArgumentException.class, () -> packer.pack(List.of(a, a), Set.of(), plan));
    }

    @Test
    public void runtimeAvailableAnimationRequiresTheProjectedDirectoryOwner() throws Exception {
        String dir = "orig/animations/walk__a1";
        var animation = (AnimationAssetMeta) catalog.registerIfAbsent(AssetType.ANIMATION, "walk", dir, AssetScope.USER);
        animation.frameCount = 2;
        var scene = new SceneMeta("Main", "scene5.json");
        scene.runtimeAvailability.animationAssetIds.add(animation.id());
        solid(dir + "/run__a8_0000", 3, 2, 0xffff0000);
        solid(dir + "/run__a8_0001", 3, 2, 0xff00ff00);
        var required = projection(scene);
        assertEquals(Set.of(dir + "/run__a8_0000.png", dir + "/run__a8_0001.png"), required);
        var error = assertThrows(IllegalArgumentException.class, () -> WorldAtlasPacker.sources(required, catalog));
        assertTrue(error.getMessage().contains(dir));
        assertThrows(IllegalArgumentException.class, () -> WorldAtlasPacker.sources(Set.of(dir + "/01.png"), catalog));
        catalog.registerIfAbsent(AssetType.IMAGE, "tile", "orig/wrong__a8.png", AssetScope.USER);
        assertThrows(IllegalArgumentException.class, () -> WorldAtlasPacker.sources(Set.of("orig/wrong__a8.png"), catalog));
    }

    @Test
    public void projectedAnimationCannotBecomeAStaticImageWhenItsSourceIsAFile() throws Exception {
        String path = "orig/animations/walk__a1.png";
        solid("orig/animations/walk__a1", 3, 2, 0xffff0000);
        var animation = (AnimationAssetMeta) catalog.registerIfAbsent(AssetType.ANIMATION, "walk", path, AssetScope.USER);
        animation.frameCount = 2;
        var scene = new SceneMeta("Main", "scene5.json");
        scene.runtimeAvailability.animationAssetIds.add(animation.id());
        var error = assertThrows(IllegalArgumentException.class, () -> projection(scene));
        assertTrue(error.getMessage(), error.getMessage().contains(path));
        assertTrue(error.getMessage(), error.getMessage().contains("animation ID " + animation.id()));
    }

    private Set<String> projection(SceneMeta scene) {
        var cfg = new ProjectConfig();
        cfg.projectDirectoryPath = project.toString();
        var world = new World(new WorldConfiguration());
        var files = Gdx.files;
        try {
            Gdx.files = new HeadlessFiles();
            return new SceneAtlasInputService().collectRequiredAtlasInputPathsForScene(cfg, world, scene, catalog, null);
        } finally {
            Gdx.files = files;
            world.dispose();
        }
    }

    @Test
    public void particleImagesKeepTheirExactNamesIncludingNumericSuffixes() throws Exception {
        solid("orig/images/spark", 3, 2, 0xffaa1111);
        solid("orig/images/spark_01", 3, 2, 0xff11aa11);
        var effect = new ParticleEffect();
        var emitter = new ParticleEmitter();
        emitter.setName("fire");
        emitter.setImagePaths(Array.with("spark.png", "spark_01.png"));
        effect.getEmitters().add(emitter);
        var file = Files.createDirectories(project.resolve("orig/effects")).resolve("fire.p");
        try (var writer = Files.newBufferedWriter(file)) {
            effect.save(writer);
        }
        var scene = new SceneMeta("Main", "scene5.json");
        scene.runtimeAvailability.particleEffectPaths.add("fire.p");
        var paths = projection(scene);
        assertEquals(Set.of("orig/images/spark.png", "orig/images/spark_01.png"), paths);
        catalog.registerIfAbsent(AssetType.IMAGE, "spark", "orig/images/spark.png", AssetScope.INTERNAL);
        var result = packer.pack(WorldAtlasPacker.sources(paths, catalog), Set.of(), null);
        var data = read(result.plan());
        AtlasAssetIndex.fromDescriptor("scene5", data).dispose();
        color(result.plan(), new Key("spark", -1), 0xffaa1111);
        color(result.plan(), new Key("spark_01", -1), 0xff11aa11);
    }

    @Test
    public void recomposingAnAliasMustUseItsProvenPixelsOrRejectUntilReimport() throws Exception {
        var tiny = new WorldAtlasPacker(project, output, "scene5", new Format(8, 3, 2));
        var a = solid("a__a1", 2, 1, 0xffff0000);
        var b = solid("b__a2", 2, 1, 0xffff0000);
        var c = solid("c__a3", 2, 1, 0xff0000ff);
        var inputs = List.of(a, b, c);
        var first = tiny.pack(inputs, Set.of(), null).plan();
        assertEquals(first.regions().get(a.key()).slot(), first.regions().get(b.key()).slot());
        var previousFiles = files();
        solid("a__a1", 2, 1, 0xff00ff00);
        assertSame(first, tiny.pack(inputs, Set.of(), first).plan());
        solid("c__a3", 2, 1, 0xffffff00);
        var error = assertThrows(IOException.class, () -> tiny.pack(inputs, Set.of(c.path()), first));
        assertTrue(error.getMessage(), error.getMessage().contains(a.path().toString()));
        assertEquals(previousFiles, files());
        color(first, b.key(), 0xffff0000);
        var next = tiny.pack(inputs, Set.of(a.path(), c.path()), first).plan();
        color(next, a.key(), 0xff00ff00);
        color(next, b.key(), 0xffff0000);
        color(next, c.key(), 0xffffff00);
    }

    @Test
    public void emptyProjectionStillPublishesTheInternalPixel() throws Exception {
        var result = packer.pack(List.of(), Set.of(), null);
        assertEquals(0, result.reads());
        assertEquals(1, result.plan().regions().size());
        color(result.plan(), new Key(InternalAssets.WHITE_PIXEL_REGION, -1), 0xffffffff);
        assertEquals(9.0 / (24 * 16), result.plan().occupancy(), 0);
    }
}
