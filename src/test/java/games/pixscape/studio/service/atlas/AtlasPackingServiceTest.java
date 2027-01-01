package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;
import games.pixscape.runtime.hud.HudTextureProfile;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;

import static org.junit.Assert.*;

public class AtlasPackingServiceTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void pageStartsBeforeEncodingAndReportsOnlyCompleteWrites() throws Exception {
        FileHandle input = new FileHandle(temporaryFolder.newFolder("images"));
        FileHandle output = new FileHandle(temporaryFolder.newFolder("pages"));
        for (int i = 0; i < 3; i++) {
            BufferedImage image = new BufferedImage(1100, 1100, BufferedImage.TYPE_INT_ARGB);
            image.setRGB(0, 0, 0xff000001 + i);
            ImageIO.write(image, "png", input.child("image" + i + ".png").file());
        }
        var events = new java.util.ArrayList<AtlasPackProgress.Sample>();
        var progress = new AtlasPackProgress() {
            @Override
            void reading(int done, int total) {
                super.reading(done, total);
                if (done == total) {
                    events.add(latest());
                }
            }

            @Override
            void page(int number, int total) {
                super.page(number, total);
                var sample = latest();
                events.add(sample);
                if (sample.phase() == Phase.PAGE) {
                    assertEquals(3, sample.total());
                    assertEquals(sample.current() - 1, output.list(".png").length);
                }
            }
        };
        AtlasPackingService.packScene(input, sources(input), output, "scene", progress, null, java.util.Set.of());
        assertEquals(3, output.list(".png").length);
        assertEquals(java.util.List.of(1, 2, 3), events.stream()
                .filter(s -> s.phase() == AtlasPackProgress.Phase.PAGE)
                .map(AtlasPackProgress.Sample::current).distinct().toList());
        assertEquals(AtlasPackProgress.Phase.VERIFYING, progress.latest().phase());
        assertEquals(3, events.getFirst().current());
        assertEquals(3, events.getFirst().total());
        var next = new AtlasPackProgress();
        progress.publishing();
        assertEquals(AtlasPackProgress.Phase.WAITING, next.latest().phase());
        assertTrue(Float.isNaN(next.latest().fraction()));
    }

    @Test
    public void newlyAddedCarMustBePackedBeforeAtlasCanBeReused() throws Exception {
        FileHandle input = new FileHandle(temporaryFolder.newFolder("input"));
        FileHandle stale = new FileHandle(temporaryFolder.newFolder("stale"));
        FileHandle fresh = new FileHandle(temporaryFolder.newFolder("fresh"));
        writeSolidPng(input.child("driver__a1698.png"), 0xff00ff00);
        writeSolidPng(input.child("wheel__a1699.png"), 0xffff0000);
        writeSolidPng(input.child("idle__a1302_0000.png"), 0xff00ffff);
        writeSolidPng(input.child("idle__a1302_0001.png"), 0xffffff00);
        writeSolidPng(input.child("transparent__a1700.png"), 0x00000000);
        AtlasPackingService.packScene(input, sources(input), stale, "scene1", null, null, java.util.Set.of());
        var original = new TextureAtlasData(stale.child("scene1.atlas"), stale, false);
        assertTrue(SceneAtlasCoverage.matches(original, sources(input)));

        writeSolidPng(input.child("car__a1697.png"), 0xff267bd9);
        assertFalse(SceneAtlasCoverage.matches(original, sources(input)));
        AtlasPackingService.packScene(input, sources(input), fresh, "scene1", null, null, java.util.Set.of());
        FileHandle descriptor = fresh.child("scene1.atlas");
        assertTrue(SceneAtlasCoverage.matches(new TextureAtlasData(descriptor, fresh, false), sources(input)));

        TextureAtlasData data = new TextureAtlasData(descriptor, fresh, false);
        TextureAtlasData.Region car = null;
        for (TextureAtlasData.Region region : data.getRegions()) {
            if ("car__a1697".equals(region.name)) car = region;
        }
        assertNotNull(car);
        BufferedImage page = ImageIO.read(car.page.textureFile.file());
        assertEquals(0xff267bd9, page.getRGB(car.left + 4, car.top + 4));
    }

    @Test
    public void mutationInsidePackBoundaryRejectsObsoleteOutput() throws Exception {
        var project = new FileHandle(temporaryFolder.newFolder("changing"));
        var inputs = new SceneAtlasInputService();
        var db = new games.pixscape.studio.asset.AssetMetaDatabase();
        writeSolidPng(project.child("one.png"), 0xff00ff00);
        inputs.select(project, "scene", java.util.Set.of("one.png"), db);
        var captured = inputs.capture(project, "scene");
        var result = SceneAtlasLoaderService.pack(captured, project.child("old"), new AtlasPackProgress() {
            @Override
            void placing() {
                inputs.select(project, "scene", java.util.Set.of(), db);
            }
        });
        assertTrue(result.plan().covers(captured.sources()));
        assertFalse(inputs.isCurrent(captured));
        var current = inputs.capture(project, "scene");
        assertTrue(SceneAtlasLoaderService.pack(current, project.child("next"), null).plan().covers(current.sources()));
    }

    private static java.util.List<WorldAtlasPacker.Source> sources(FileHandle root) {
        return java.util.Arrays.stream(root.list("png")).map(file -> new WorldAtlasPacker.Source(
                WorldAtlasPacker.colorKey(file.name()), java.nio.file.Path.of(file.name()), null)).toList();
    }

    private static void writeSolidPng(FileHandle output, int argb) throws Exception {
        output.parent().mkdirs();
        BufferedImage image = new BufferedImage(16, 12, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) image.setRGB(x, y, argb);
        }
        ImageIO.write(image, "png", output.file());
    }

    @Test
    public void effectiveHudSettingsKeepExistingPackerDefaults() {
        var settings = AtlasPackingService.hudSettings(HudTextureProfile.forId(HudTextureProfile.DEFAULT_ID));
        assertEquals(2048, settings.maxWidth);
        assertEquals(2048, settings.maxHeight);
        assertEquals(2048, settings.minWidth);
        assertEquals(2048, settings.minHeight);
        assertEquals(2, settings.paddingX);
        assertEquals(2, settings.paddingY);
        assertTrue(settings.duplicatePadding);
        assertTrue(settings.edgePadding);
        assertFalse(settings.rotation);
        assertFalse(settings.stripWhitespaceX);
        assertFalse(settings.stripWhitespaceY);
        assertTrue(settings.useIndexes);
        assertTrue(settings.alias);
        assertTrue(settings.combineSubdirectories);
        assertFalse(settings.premultiplyAlpha);
        assertTrue(settings.bleed);
        assertTrue(settings.ignoreBlankImages);
    }
}
