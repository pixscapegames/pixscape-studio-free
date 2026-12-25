package games.pixscape.studio.service.asset;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.GdxNativesLoader;
import games.pixscape.runtime.particle.ParticleEffect;
import games.pixscape.runtime.particle.ParticleEmitter;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.service.asset.ImageImportService.Snapshot;
import games.pixscape.studio.service.asset.ImageImportSource.Rejected;
import games.pixscape.studio.service.asset.ParticleImportService.Emitter;
import games.pixscape.studio.service.asset.ParticleImportService.Life;
import games.pixscape.studio.service.asset.ParticleImportService.Point;
import games.pixscape.studio.service.asset.ParticleImportService.Range;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

public class ParticleImportServiceTest {
    @Rule
    public TemporaryFolder home = new TemporaryFolder();
    private Path project, texture, target, catalog;
    private ImageImportSource input;
    private final AssetMetaDatabase db = new AssetMetaDatabase();
    private int id;
    private static final List<Point> FADE = List.of(new Point(0, 0), new Point(.2f, 1),
            new Point(.7f, .8f), new Point(1, 0));
    private static final Emitter FIREFLIES = new Emitter(true, 3000, 8, 32, new Life(1500, 2500),
            120, 36, new Range(8, 20), new Range(65, 115), 6, "#ffdb73", FADE, true);

    @Before
    public void setup() throws Exception {
        GdxNativesLoader.load();
        project = home.newFolder("test").toPath().toRealPath();
        target = Files.createDirectories(project.resolve("orig/effects")).resolve("Fireflies.p");
        texture = Files.createDirectories(project.resolve("orig/images")).resolve("Glow__a1.png");
        input = new ImageImportSource(home.newFolder("inbox").toPath().toRealPath());
        var image = new BufferedImage(16, 8, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(8, 4, -1);
        ImageIO.write(image, "png", texture.toFile());
        id = db.registerIfAbsent(AssetType.IMAGE, "images/Glow", "orig/images/Glow__a1.png",
                AssetMeta.AssetScope.USER).id();
        catalog = Files.write(project.resolve("assets.json"), db.storageBytes());
    }

    private Snapshot snapshot() {
        return new Snapshot(project, db.toSnapshotJson());
    }

    private ParticleImportService.Approval preview() throws Exception {
        return ParticleImportService.preview(input, snapshot(), "Fireflies", id, FIREFLIES);
    }

    @Test
    public void previewLeavesFilesAndAllocatorIntactAndPublishAddsOneNativeEffect() throws Exception {
        var before = snapshot();
        var original = db.findById(id);
        var bytes = Files.readAllBytes(texture);
        var approval = preview();
        assertFalse(Files.exists(target));
        assertEquals(before, snapshot());
        assertFalse(approval.emitter().saturationLikely());
        assertEquals("#FFDB73", approval.emitter().tint());
        int next = db.nextId();
        try (var stage = ParticleImportService.stage(input, snapshot(), approval)) {
            assertEquals(next, stage.publish(db, project));
        }
        assertSame(original, db.findById(id));
        assertEquals(2, db.size());
        assertArrayEquals(bytes, Files.readAllBytes(texture));
        var loaded = AssetMetaDatabase.load(new FileHandle(catalog.toFile()));
        assertEquals(snapshot().catalog(), loaded.toSnapshotJson());
        assertEquals("effects/Fireflies", loaded.findById(next).logicalPath());
        assertEquals(AssetType.PARTICLE, loaded.findById(next).type());
        var effect = new ParticleEffect();
        effect.loadEmitters(new FileHandle(target.toFile()));
        var emitter = effect.getEmitters().first();
        assertEquals("Glow__a1.png", emitter.getImagePaths().first());
        assertTrue(((ParticleEmitter.IndependentScaledNumericValue) emitter.getLife()).isIndependent());
        assertEquals(.5f, emitter.getTransparency().getScale(.1f), .00001f);
        assertEquals(ParticleEmitter.SpawnShape.square, emitter.getSpawnShape().getShape());
        assertEquals(120, emitter.getSpawnWidth().getHighMin(), 0);
        assertEquals(36, emitter.getSpawnHeight().getHighMin(), 0);
        assertThrows(Rejected.class, this::preview);
    }

    private Emitter brief(List<Point> alpha) {
        return new Emitter(false, 200, 20, 3, new Life(400, 400), 0, 0,
                new Range(20, 20), new Range(90, 90), 6, "#ffffff", alpha, false);
    }

    private ParticleEmitter load(Emitter spec) throws Exception {
        var plan = ParticleImportService.preview(input, snapshot(), "Fireflies", id, spec);
        try (var stage = ParticleImportService.stage(input, snapshot(), plan)) {
            stage.publish(db, project);
        }
        var effect = new ParticleEffect();
        effect.loadEmitters(new FileHandle(target.toFile()));
        var emitter = effect.getEmitters().first();
        var sprite = new com.badlogic.gdx.graphics.g2d.Sprite();
        sprite.setSize(16, 8);
        sprite.setOriginCenter();
        emitter.setSprites(com.badlogic.gdx.utils.Array.with(sprite));
        emitter.setPosition(352, 157);
        emitter.start();
        return emitter;
    }

    @Test
    public void fixedStepPointEmitterMovesFadesStopsAndRestartsWithoutExceedingCapacity() throws Exception {
        var burst = brief(List.of(new Point(0, 0), new Point(.5f, 1), new Point(1, 0)));
        assertTrue(burst.saturationLikely());
        var emitter = load(burst);
        assertFalse(emitter.isAdditive());
        assertFalse(emitter.isContinuous());
        assertEquals(ParticleEmitter.SpawnShape.point, emitter.getSpawnShape().getShape());
        for (int pass = 0; pass < 2; pass++) {
            for (int tick = 1; tick <= 65; tick++) {
                emitter.update(.01f);
                int count = emitter.getActiveCount();
                assertTrue(count <= 3);
                if (tick == 1) {
                    assertEquals(1, count);
                }
                if (tick == 20) {
                    assertEquals(3, count);
                }
                if (tick <= 39) {
                    var particle = emitter.getParticles()[0];
                    assertEquals(352, particle.getX() + 8, .001f);
                    assertEquals(157 + .2f * tick, particle.getY() + 4, .001f);
                    assertEquals(6, particle.getWidth() * particle.getScaleX(), .0001f);
                    assertEquals(3, particle.getHeight() * particle.getScaleY(), .0001f);
                    assertEquals(Math.min(tick, 40 - tick) / 20f, particle.getColor().a, .0001f);
                }
                if (tick >= 55) {
                    assertEquals(0, count);
                    assertTrue(emitter.isComplete());
                }
            }
            emitter.reset();
        }
    }

    @Test
    public void independentLifetimesAndRectangleAreAppliedByRuntime() throws Exception {
        var emitter = load(FIREFLIES);
        emitter.addParticles(32);
        var particles = emitter.getParticles();
        for (var particle : particles) {
            assertTrue(Math.abs(particle.getX() + 8 - 352) <= 60);
            assertTrue(Math.abs(particle.getY() + 4 - 157) <= 18);
        }
        emitter.allowCompletion();
        for (int tick = 1; tick <= 251; tick++) {
            emitter.update(.01f);
            if (tick < 150) {
                assertEquals(32, emitter.getActiveCount());
            }
        }
        assertEquals(0, emitter.getActiveCount());
    }

    @Test
    public void budgetsAreCheckedBeforeConstruction() throws Exception {
        var points = java.util.stream.IntStream.range(0, 8).mapToObj(i -> new Point(i / 7f, 1)).toList();
        var limit = new Emitter(true, 60000, 256, 512, new Life(1, 60000), 4096, 4096, new Range(0, 4096),
                new Range(-360, 360), 4096, "#000000", points, true);
        assertEquals(512, load(limit).getCapacity());
        for (int i = 0; i < 12; i++) {
            int k = i;
            assertThrows(Rejected.class, () -> new Emitter(true, k == 0 ? 60001 : 1, k == 1 ? 257 : 1,
                    k == 2 ? 513 : 1, new Life(k == 3 ? 2 : 1, k == 4 ? 60001 : 1),
                    k == 5 ? Float.NaN : 0, k == 6 ? 4097 : 0, new Range(k == 7 ? -1 : 0, 0),
                    new Range(k == 8 ? 50 : 0, k == 9 ? 361 : 0), k == 10 ? 0 : 1,
                    k == 11 ? "#000000\n" : "#ffffff", FADE, true));
        }
    }

    @Test
    public void invalidCurvesAreRejectedIncludingTimesCollapsedToOneFloat() {
        var start = new Point(0, 0);
        var end = new Point(1, 1);
        for (var points : List.of(List.of(end), List.of(start, new Point(1, 0)), List.of(new Point(.1f, 1), end),
                List.of(start, new Point(.9f, 1)), List.of(start, new Point(.5f, 1), new Point((float) .500000001, 0), end),
                List.of(start, new Point(.5f, Float.POSITIVE_INFINITY), end), List.of(start, new Point(.5f, -1), end),
                java.util.stream.IntStream.rangeClosed(0, 8).mapToObj(i -> new Point(i / 8f, 1)).toList())) {
            assertThrows(Rejected.class, () -> brief(points));
        }
    }

    private void clean() throws Exception {
        assertEquals(1, db.size());
        assertArrayEquals(db.storageBytes(), Files.readAllBytes(catalog));
        try (var list = Files.list(project)) {
            assertFalse(list.anyMatch(path -> path.getFileName().toString().startsWith(".image-import-")));
        }
    }

    private void changeTexture() throws Exception {
        var time = Files.getLastModifiedTime(texture);
        long size = Files.size(texture);
        var alternate = new BufferedImage(16, 8, BufferedImage.TYPE_INT_ARGB);
        alternate.setRGB(7, 4, -1);
        ImageIO.write(alternate, "png", texture.toFile());
        assertEquals(size, Files.size(texture));
        Files.setLastModifiedTime(texture, time);
    }

    @Test
    public void modifiedTextureIsRejectedBeforeStagingEvenAtSameSizeAndDate() throws Exception {
        var plan = preview();
        changeTexture();
        assertNotEquals(plan, preview());
        assertThrows(Rejected.class, () -> ParticleImportService.stage(input, snapshot(), plan));
        assertFalse(Files.exists(target));
        clean();
    }

    @Test
    public void changedBytesAlsoInvalidateAnAlreadyPreparedFile() throws Exception {
        try (var staged = ParticleImportService.stage(input, snapshot(), preview())) {
            changeTexture();
            assertThrows(Rejected.class, () -> staged.publish(db, project));
        }
        assertFalse(Files.exists(target));
        clean();
    }

    @Test
    public void competingResolutionAndLateTargetRemainUntouched() throws Exception {
        for (var path : List.of(project.resolve(texture.getFileName()), target.resolveSibling(texture.getFileName()),
                target.resolveSibling("FIREFLIES.P"), target)) {
            try (var staged = ParticleImportService.stage(input, snapshot(), preview())) {
                Files.writeString(path, "external");
                assertThrows(Rejected.class, this::preview);
                assertThrows(Rejected.class, () -> staged.publish(db, project));
            }
            assertEquals("external", Files.readString(path));
            Files.delete(path);
            clean();
        }
    }

    @Test
    public void missingWrongOrAmbiguousImageCannotBecomeADependency() throws Exception {
        assertThrows(Rejected.class, () -> ParticleImportService.preview(input, snapshot(), "Fireflies", 99, FIREFLIES));
        for (String name : List.of("file.p", "a\nb", "bad__a1", "x/y", "NUL", "a\\b", "https://x")) {
            assertThrows(Rejected.class, () -> ParticleImportService.preview(input, snapshot(), name, id, FIREFLIES));
        }
        var moved = Files.move(texture, texture.resolveSibling("other.png"));
        assertThrows(java.io.IOException.class, this::preview);
        Files.move(moved, texture);
        db.registerIfAbsent(AssetType.IMAGE, "images/hidden", "orig/images/GLOW__a1.png", AssetMeta.AssetScope.INTERNAL);
        Files.write(catalog, db.storageBytes());
        assertThrows(Rejected.class, this::preview);
    }

    @Test
    public void hiddenLogicalCollisionIsNotOverwritten() throws Exception {
        db.registerIfAbsent(AssetType.PARTICLE, "effects/fireFLIES", "orig/effects/Other.p", AssetMeta.AssetScope.INTERNAL);
        Files.write(catalog, db.storageBytes());
        assertThrows(Rejected.class, this::preview);
        assertFalse(Files.exists(target));
    }

    @Test
    public void dependencyIsRecheckedAfterAcquiringTheEffect() throws Exception {
        try (var stage = ParticleImportService.stage(input, snapshot(), preview())) {
            stage.acquire();
            assertTrue(stage.owned());
            changeTexture();
            assertThrows(Rejected.class, stage::owned);
            stage.release();
            assertFalse(Files.exists(target));
        }
        clean();
    }
}
