package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;
import games.pixscape.runtime.service.NormalMapAtlas;
import games.pixscape.studio.asset.AssetMeta.AssetScope;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.helper.InternalAssets;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.util.HashSet;
import java.util.Set;

public class NormalAtlasPackingServiceTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void reopeningColorOnlySceneNeedsNoNormalManifest() throws Exception {
        FileHandle root = new FileHandle(temp.newFolder());
        var db = new AssetMetaDatabase();
        var inputs = new SceneAtlasInputService();
        Assert.assertTrue(inputs.select(root, "scene1", Set.of(), db));
        SceneAtlasLoaderService.packSceneAtlas(null, "scene1", root, inputs);
        Assert.assertFalse(inputs.select(root, "scene1", Set.of(), db));
        Assert.assertFalse(root.child("atlases/input").exists());
    }

    @Test
    public void trimsUseColorAlphaPreserveRgbAndPadEachIdentity() throws Exception {
        FileHandle root = new FileHandle(temp.newFolder()), out = root.child("output");
        AssetMetaDatabase db = new AssetMetaDatabase();
        for (int i = 0; i < 2; i++) {
            String source = "tile" + i + ".png", normal = "normal" + i + ".png";
            TileAssetMeta tile = (TileAssetMeta) db.registerIfAbsent(AssetType.TILE, "tiles/tile" + i, source, AssetScope.USER);
            tile.normalSourceRelPath = normal;
            BufferedImage c = new BufferedImage(16, 24, BufferedImage.TYPE_INT_ARGB), n = new BufferedImage(16, 24, BufferedImage.TYPE_INT_ARGB);
            for (int y = 8; y < 20; y++) for (int x = 4; x < 11; x++) c.setRGB(x, y, 0xff909090);
            for (int y = 0; y < 24; y++) for (int x = 0; x < 16; x++) n.setRGB(x, y, i == 0 ? 0x0012abef : 0xffed3412);
            ImageIO.write(c, "png", root.child(source).file());
            ImageIO.write(n, "png", root.child(normal).file());
        }
        NormalAtlasPackingService.pack(root, db, Set.of("tile0.png", "tile1.png"), out, "scene");
        TextureAtlasData data = new TextureAtlasData(out.child("scene.normals.atlas"), out, false);
        Assert.assertEquals(2, data.getRegions().size);
        for (var r : data.getRegions()) {
            Assert.assertEquals(7, r.width);
            Assert.assertEquals(12, r.height);
            Assert.assertEquals(4, r.offsetX, 0);
            Assert.assertEquals(4, r.offsetY, 0);
            Assert.assertEquals(16, r.originalWidth);
            Assert.assertEquals(24, r.originalHeight);
            BufferedImage page = ImageIO.read(r.page.textureFile.file());
            int expected = r.name.equals("normal__a1") ? 0x12abef : 0xed3412;
            Assert.assertEquals(expected, page.getRGB(r.left + 3, r.top + 3) & 0xffffff);
            Assert.assertEquals(expected, page.getRGB(r.left - 1, r.top + 3) & 0xffffff);
            Assert.assertEquals(expected, page.getRGB(r.left + r.width, r.top + 3) & 0xffffff);
        }
    }

    @Test
    public void mixedWorldPageRetainsNormalRgbColorCoverageAndDistinctAliases() throws Exception {
        FileHandle root = new FileHandle(temp.newFolder()), colors = root.child("input"), out = root.child("output");
        colors.mkdirs();
        out.mkdirs();
        var db = new AssetMetaDatabase();
        for (int id = 1; id <= 2; id++) {
            BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
            image.setRGB(8, 8, 0x80ff0000);
            ImageIO.write(image, "png", colors.child("tile__a" + id + ".png").file());
            BufferedImage normal = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < 16; y++)
                for (int x = 0; x < 16; x++) normal.setRGB(x, y, id == 1 ? 0x0012abef : 0x00ed3412);
            var tile = (TileAssetMeta) db.registerIfAbsent(AssetType.TILE, "tile" + id, "tile__a" + id + ".png", AssetScope.USER);
            tile.normalSourceRelPath = "normal__a" + id + ".png";
            ImageIO.write(normal, "png", colors.child(tile.normalSourceRelPath).file());
        }
        var sources = WorldAtlasPacker.sources(Set.of("tile__a1.png", "tile__a2.png"), db);
        AtlasPackingService.packScene(colors, sources, out, "scene", null, null, Set.of());
        FileHandle descriptor = out.child("scene.atlas");
        TextureAtlasData data = new TextureAtlasData(descriptor, out, false);
        Assert.assertEquals(1, data.getPages().size);
        var names = new HashSet<>(Set.of("tile__a1", "tile__a2", NormalMapAtlas.PREFIX + "1",
                NormalMapAtlas.PREFIX + "2", InternalAssets.WHITE_PIXEL_REGION));
        Assert.assertEquals(names.size(), data.getRegions().size);
        BufferedImage page = ImageIO.read(data.getPages().first().textureFile.file());
        Assert.assertEquals(2048, page.getWidth());
        for (var r : data.getRegions()) {
            Assert.assertTrue(r.name, names.remove(r.name));
            if (InternalAssets.WHITE_PIXEL_REGION.equals(r.name)) {
                Assert.assertEquals(1, r.width);
                Assert.assertEquals(1, r.height);
                Assert.assertEquals(0xffffffff, page.getRGB(r.left, r.top));
            } else if (NormalMapAtlas.isEmbedded(r.name)) {
                int expected = r.name.endsWith("/1") ? 0xff12abef : 0xffed3412;
                Assert.assertEquals(expected, page.getRGB(r.left + 5, r.top));
                Assert.assertEquals(expected, page.getRGB(r.left - 1, r.top));
                Assert.assertEquals(expected, page.getRGB(r.left + 16, r.top));
            } else {
                Assert.assertEquals(128, page.getRGB(r.left + 8, r.top + 8) >>> 24);
                Assert.assertEquals(0, page.getRGB(r.left, r.top) >>> 24);
            }
        }
    }

    @Test
    public void worldRejectsUnpairedNormal() throws Exception {
        var root = new FileHandle(temp.newFolder());
        var image = new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB);
        ImageIO.write(image, "png", root.child("normal.png").file());
        var normal = new WorldAtlasPacker.Source(new WorldAtlasPacker.Key(NormalMapAtlas.PREFIX + 1, -1),
                java.nio.file.Path.of("normal.png"), null);
        var failure = Assert.assertThrows(IllegalStateException.class, () -> AtlasPackingService.packScene(
                root, Set.of(normal), root.child("out"), "scene", null, null, Set.of()));
        Assert.assertTrue(failure.getMessage(), failure.getMessage().contains("Unpaired"));
    }

    @Test
    public void declaredMissingNormalFailsButAbsentAssociationDoesNot() throws Exception {
        FileHandle root = new FileHandle(temp.newFolder()), colors = root.child("scene");
        colors.mkdirs();
        AssetMetaDatabase db = new AssetMetaDatabase();
        var tile = (TileAssetMeta) db.registerIfAbsent(AssetType.TILE, "tiles/a", "a__a1.png", AssetScope.USER);
        ImageIO.write(new BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB), "png", root.child(tile.sourceRelPath()).file());
        var paths = Set.of(tile.sourceRelPath());
        AtlasPackingService.packScene(root, WorldAtlasPacker.sources(paths, db), colors, "scene", null, null, Set.of());
        tile.normalSourceRelPath = "missing.png";
        var failure = Assert.assertThrows(IllegalStateException.class, () -> AtlasPackingService.packScene(
                root, WorldAtlasPacker.sources(paths, db), root.child("next"), "scene", null, null, Set.of()));
        Assert.assertTrue(failure.getMessage(), failure.getMessage().contains("missing.png"));
    }
}
