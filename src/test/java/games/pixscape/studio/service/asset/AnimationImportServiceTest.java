package games.pixscape.studio.service.asset;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.GdxNativesLoader;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.service.asset.AnimationImportService.Approval;
import games.pixscape.studio.service.asset.AnimationImportService.Clip;
import games.pixscape.studio.service.asset.AnimationImportService.Sheet;
import games.pixscape.studio.service.asset.AnimationImportService.Spec;
import games.pixscape.studio.service.asset.ImageImportService.Snapshot;
import games.pixscape.studio.service.asset.ImageImportSource.Rejected;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.Assert.*;

public class AnimationImportServiceTest {
    @Rule
    public TemporaryFolder home = new TemporaryFolder();
    private Path project, file, animations, catalog;
    private ImageImportSource input;
    private final AssetMetaDatabase db = new AssetMetaDatabase();
    private static final Sheet GRID = new Sheet("mage.png", 64, 96);

    @Before
    public void setup() throws Exception {
        GdxNativesLoader.load();
        project = home.newFolder("test").toPath().toRealPath();
        animations = Files.createDirectories(project.resolve("orig/animations"));
        Files.createDirectory(project.resolve("orig/images"));
        catalog = project.resolve("assets.json");
        var root = home.newFolder("inbox").toPath().toRealPath();
        file = root.resolve("mage.png");
        input = new ImageImportSource(root);
        var image = new BufferedImage(256, 384, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < 16; i++) {
            image.setRGB(i % 4 * 64 + 2, i / 4 * 96 + 5, 0x80ff3300 | i);
        }
        ImageIO.write(image, "png", file.toFile());
    }

    private Snapshot snapshot() {
        return new Snapshot(project, db.toSnapshotJson());
    }

    private Approval preview(Spec spec) throws Exception {
        return AnimationImportService.preview(input, snapshot(), spec);
    }

    private Spec spec(List<Clip> clips) {
        return new Spec("MageCast", GRID, null, 12, null, clips);
    }

    private AnimationAssetMeta create(Approval a) throws Exception {
        try (var stage = AnimationImportService.stage(input, snapshot(), a)) {
            return (AnimationAssetMeta) db.findById(stage.publish(db, project));
        }
    }

    private void clean() throws Exception {
        try (var list = Files.list(project)) {
            assertFalse(list.anyMatch(path -> path.getFileName().toString().startsWith(".image-import-")));
        }
    }

    @Test
    public void sheetIsReadOnlyUntilCommitAndPreservesRowMajorAlphaAndClips() throws Exception {
        var before = snapshot();
        var a = preview(spec(List.of(new Clip(" z rest ", 0, 0, false, null, null),
                new Clip("left", 15, 4, true, 24f, 8f))));
        assertEquals(before, snapshot());
        assertFalse(Files.exists(catalog));
        clean();
        var meta = create(a);
        assertEquals("zrest", meta.currentClip);
        assertEquals(2, meta.clips.size);
        assertEquals(16, meta.frameCount);
        assertEquals(1, db.size());
        var disk = AssetMetaDatabase.load(new FileHandle(catalog.toFile()));
        assertEquals(snapshot().catalog(), disk.toSnapshotJson());
        var clip = StudioAnimationAssets.buildRegistry(disk).getByAssetId(meta.id()).clip("left");
        assertEquals(Float.valueOf(24), clip.anchorX());
        assertTrue(clip.flipX());
        for (int i = 0; i < 16; i++) {
            var path = project.resolve(meta.sourceRelPath()).resolve(StudioAnimationAssets.frameFileName("MageCast__a1", i));
            var image = ImageIO.read(path.toFile());
            assertEquals(0x80ff3300 | i, image.getRGB(2, 5));
            assertEquals(0, image.getRGB(0, 0));
        }
        assertThrows(Rejected.class, () -> preview(spec(null)));
        clean();
    }

    private int image(String name, int width) throws IOException {
        var path = "orig/images/" + name + ".png";
        var image = new BufferedImage(width, 96, BufferedImage.TYPE_INT_ARGB);
        ImageIO.write(image, "png", project.resolve(path).toFile());
        return db.registerIfAbsent(AssetType.IMAGE, "images/" + name, path, AssetMeta.AssetScope.USER).id();
    }

    @Test
    public void orderedIndependentPngCopiesIncludeRepeatedFramesAndMixedDimensions() throws Exception {
        int small = image("small__a1", 64);
        int large = image("large", 160);
        var old = db.findById(small);
        db.save(new FileHandle(catalog.toFile()));
        var a = preview(new Spec("Hero", null, List.of(large, small, large), 10, "run",
                List.of(new Clip("wide", 0, 0, false, null, null), new Clip("run", 1, 1, false, null, null))));
        var meta = create(a);
        assertSame(old, db.findById(small));
        for (int i = 0; i < 3; i++) {
            var src = project.resolve(db.findById(i == 1 ? small : large).sourceRelPath());
            var dest = project.resolve(meta.sourceRelPath()).resolve(StudioAnimationAssets.frameFileName("Hero__a3", i));
            assertEquals(-1L, Files.mismatch(src, dest));
            assertFalse(Files.isSameFile(src, dest));
            assertEquals(i == 1 ? 64 : 160, a.frames().get(i).width());
        }
        clean();
    }

    @Test
    public void repeatedFramesStillConsumeThePixelBudget() throws Exception {
        int id = image("wide", 1024);
        db.save(new FileHandle(catalog.toFile()));
        var spec = new Spec("Hero", null, java.util.Collections.nCopies(171, id), 12, null, null);
        assertEquals("IMPORT_SIZE_LIMIT", assertThrows(Rejected.class, () -> preview(spec)).getMessage());
        clean();
    }

    @Test
    public void repeatedSourceIsRecheckedAfterEachHandoffEvenWithTheSameSizeAndTimestamp() throws Exception {
        int first = image("first", 64);
        int second = image("second", 64);
        db.save(new FileHandle(catalog.toFile()));
        var before = Files.readAllBytes(catalog);
        var approval = preview(new Spec("Hero", null, List.of(first, second, first), 12, null, null));
        Path source = project.resolve(db.findById(first).sourceRelPath());
        var timestamp = Files.getLastModifiedTime(source);
        byte[] bytes = Files.readAllBytes(source);
        try (var stage = AnimationImportService.stage(input, snapshot(), approval)) {
            bytes[bytes.length / 2] ^= 1;
            Files.write(source, bytes);
            Files.setLastModifiedTime(source, timestamp);
            assertEquals("STALE_IMPORT", assertThrows(Rejected.class, () -> stage.publish(db, project)).getMessage());
            assertEquals("STALE_IMPORT", assertThrows(Rejected.class,
                    () -> AnimationImportService.stage(input, snapshot(), approval)).getMessage());
            assertFalse(Files.exists(stage.target));
            assertArrayEquals(bytes, Files.readAllBytes(source));
        }
        assertEquals(2, db.size());
        assertArrayEquals(before, Files.readAllBytes(catalog));
        clean();
    }

    @Test
    public void sameFileEditedAfterValidationIsNotLinked() throws Exception {
        int id = image("icon", 64);
        db.save(new FileHandle(catalog.toFile()));
        var stage = AnimationImportService.stage(input, snapshot(),
                preview(new Spec("Hero", null, List.of(id, id), 12, null, null)));
        stage.checkSource();
        Path frame = stage.folder.resolve(StudioAnimationAssets.frameFileName("Hero__a2", 1));
        var timestamp = Files.getLastModifiedTime(frame);
        var bytes = Files.readAllBytes(frame);
        bytes[bytes.length / 2] ^= 1;
        Files.write(frame, bytes);
        Files.setLastModifiedTime(frame, timestamp);
        assertEquals("STALE_IMPORT", assertThrows(Rejected.class, stage::acquire).getMessage());
        assertFalse(Files.exists(stage.target.resolve(frame.getFileName())));
        stage.release();
        assertFalse(Files.exists(stage.target));
        assertEquals("OUTCOME_UNKNOWN", assertThrows(Rejected.class, stage::close).getMessage());
        assertArrayEquals(bytes, Files.readAllBytes(frame));
    }

    @Test
    public void frameSubstitutedAfterValidationIsNotLinked() throws Exception {
        int id = image("icon", 64);
        db.save(new FileHandle(catalog.toFile()));
        var approval = preview(new Spec("Hero", null, List.of(id, id), 12, null, null));
        var stage = AnimationImportService.stage(input, snapshot(), approval);
        stage.checkSource();
        Path frame = stage.folder.resolve(StudioAnimationAssets.frameFileName("Hero__a2", 1));
        Path other = Files.copy(frame, project.resolve("other.png"));
        Files.move(other, frame, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertEquals("STALE_IMPORT", assertThrows(Rejected.class, stage::acquire).getMessage());
        assertFalse(Files.exists(stage.target.resolve(frame.getFileName())));
        stage.release();
        assertFalse(Files.exists(stage.target));
        assertEquals("OUTCOME_UNKNOWN", assertThrows(Rejected.class, stage::close).getMessage());
        assertTrue(Files.exists(frame));
    }

    @Test
    public void acquiredFramesRemainOwnedWhenTheirTemporaryNameChangesHands() throws Exception {
        int id = image("icon", 64);
        db.save(new FileHandle(catalog.toFile()));
        var approval = preview(new Spec("Hero", null, List.of(id, id, id), 12, null, null));
        var stage = AnimationImportService.stage(input, snapshot(), approval);
        stage.acquire();
        Path frame = stage.folder.resolve(StudioAnimationAssets.frameFileName("Hero__a2", 1));
        Path other = Files.copy(frame, project.resolve("other.png"));
        Files.move(other, frame, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertTrue(stage.owned());
        stage.release();
        assertFalse(Files.exists(stage.target));
        assertEquals("OUTCOME_UNKNOWN", assertThrows(Rejected.class, stage::close).getMessage());
        assertTrue(Files.exists(frame));
    }

    @Test
    public void equalBytesAndTimestampsDoNotTransferPreparedFrameOwnership() throws Exception {
        int id = image("icon", 64);
        db.save(new FileHandle(catalog.toFile()));
        byte[] before = Files.readAllBytes(catalog);
        var approval = preview(new Spec("Hero", null, List.of(id, id), 12, null, null));
        try (var stage = AnimationImportService.stage(input, snapshot(), approval)) {
            Path frame = stage.folder.resolve(StudioAnimationAssets.frameFileName("Hero__a2", 1));
            Path other = Files.copy(frame, project.resolve("other.png"));
            assertFalse(Files.isSameFile(frame, other));
            var created = Files.getAttribute(frame, "basic:creationTime");
            Files.setLastModifiedTime(other, Files.getLastModifiedTime(frame));
            Files.move(other, frame, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            if (java.io.File.separatorChar == '\\') {
                Files.setAttribute(frame, "basic:creationTime", created);
            }
            assertEquals("OUTCOME_UNKNOWN", assertThrows(Rejected.class,
                    () -> stage.publish(db, project)).getMessage());
            assertFalse(Files.exists(stage.target));
            assertTrue(Files.exists(frame));
        }
        assertEquals(1, db.size());
        assertArrayEquals(before, Files.readAllBytes(catalog));
    }

    @Test
    public void replacementOfOneRepeatedFrameIsNeverPublishedOrDeleted() throws Exception {
        int id = image("icon", 64);
        db.save(new FileHandle(catalog.toFile()));
        var before = Files.readAllBytes(catalog);
        var approval = preview(new Spec("Hero", null, List.of(id, id), 12, null, null));
        try (var stage = AnimationImportService.stage(input, snapshot(), approval)) {
            Path first = stage.folder.resolve(StudioAnimationAssets.frameFileName("Hero__a2", 0));
            Path second = stage.folder.resolve(StudioAnimationAssets.frameFileName("Hero__a2", 1));
            assertFalse(Files.isSameFile(first, second));
            byte[] replacement = Files.readAllBytes(second);
            var timestamp = Files.getLastModifiedTime(second);
            replacement[replacement.length / 2] ^= 1;
            Files.write(second, replacement);
            Files.setLastModifiedTime(second, timestamp);
            // Cleanup cannot claim the changed file, even after the publication was refused.
            assertEquals("OUTCOME_UNKNOWN", assertThrows(Rejected.class,
                    () -> stage.publish(db, project)).getMessage());
            assertFalse(Files.exists(stage.target));
            assertArrayEquals(replacement, Files.readAllBytes(second));
        }
        assertEquals(1, db.size());
        assertArrayEquals(before, Files.readAllBytes(catalog));
    }

    @Test
    public void rejectsAmbiguousSourceNamesGridRemainderAndWrongFormats() throws Exception {
        for (String name : List.of("NUL", "a__a2", "x/y", "x.", "a:b")) {
            assertThrows(Rejected.class, () -> preview(new Spec(name, GRID, null, 12, null, null)));
        }
        for (var sheet : List.of(new Sheet("mage.jpg", 64, 96), new Sheet("../mage.png", 64, 96),
                new Sheet("mage.png", 63, 96), new Sheet("mage.png", 64, 0))) {
            assertThrows(Rejected.class, () -> preview(new Spec("x", sheet, null, 12, null, null)));
        }
        assertThrows(Rejected.class, () -> preview(new Spec("x", GRID, List.of(1), 12, null, null)));
        assertThrows(Rejected.class, () -> preview(new Spec("x", null, null, 12, null, null)));
        assertThrows(Rejected.class, () -> preview(new Spec("x", null, List.of(42), 12, null, null)));
        Files.write(file, new byte[]{1, 2});
        assertThrows(Rejected.class, () -> preview(spec(null)));
    }

    @Test
    public void strictClipsNeverClampOrSilentlyDropEntries() throws Exception {
        var one = new Clip("ab", 0, 3, false, null, null);
        assertThrows(Rejected.class, () -> preview(spec(List.of())));
        for (var bad : List.of(new Clip(" a b ", 4, 5, false, null, null),
                new Clip("  ", 0, 1, false, null, null), new Clip("b", 0, 16, false, null, null),
                new Clip("b", -1, 2, true, null, null), new Clip("b", 0, 1, false, 1f, null),
                new Clip("b", 0, 1, false, Float.NaN, 0f))) {
            assertThrows(Rejected.class, () -> preview(spec(List.of(one, bad))));
        }
        for (float fps : new float[]{0, -1, 0.01f, Float.POSITIVE_INFINITY, Float.NaN}) {
            assertThrows(Rejected.class, () -> preview(new Spec("x", GRID, null, fps, null, null)));
        }
        assertThrows(Rejected.class, () -> preview(new Spec("x", GRID, null, 12, "missing", null)));
    }

    @Test
    public void inclusiveBudgetsAndDefaultClip() throws Exception {
        AnimationImportService.budget(64L << 20, 16L << 20);
        assertThrows(Rejected.class, () -> AnimationImportService.budget((64L << 20) + 1, 1));
        assertThrows(Rejected.class, () -> AnimationImportService.budget(1, (16L << 20) + 1));
        var sheet = new Sheet("mage.png", 16, 24);
        var a = preview(new Spec("x", sheet, null, 0.1f, null, null));
        assertEquals(List.of(new Clip("default", 0, 255, false, null, null)), a.spec().clips());
        assertThrows(Rejected.class, () -> preview(new Spec("x", new Sheet("mage.png", 8, 24), null, 12, null, null)));
        var clips = IntStream.range(0, 65).mapToObj(i -> new Clip("c" + i, 0, 1, false, null, null)).toList();
        assertEquals(64, preview(spec(clips.subList(0, 64))).spec().clips().size());
        assertThrows(Rejected.class, () -> preview(spec(clips)));
    }

    @Test
    public void sourceSwapAtEitherBoundaryAndLateTargetNeverPublish() throws Exception {
        var a = preview(spec(null));
        var time = Files.getLastModifiedTime(file);
        byte[] bytes = Files.readAllBytes(file);
        try (var stage = AnimationImportService.stage(input, snapshot(), a)) {
            bytes[100] ^= 1;
            Files.write(file, bytes);
            Files.setLastModifiedTime(file, time);
            assertThrows(Rejected.class, () -> stage.publish(db, project));
            assertThrows(Rejected.class, () -> AnimationImportService.stage(input, snapshot(), a));
        }
        bytes[100] ^= 1;
        Files.write(file, bytes);
        try (var stage = AnimationImportService.stage(input, snapshot(), preview(spec(null)))) {
            var other = Files.createDirectory(animations.resolve("MageCast__a1"));
            assertThrows(IOException.class, () -> stage.publish(db, project));
            assertTrue(Files.exists(other));
        }
        assertTrue(db.isEmpty());
        assertFalse(Files.exists(catalog));
        clean();
    }

    @Test
    public void competingImageAndAnimationCannotCommitStaleSnapshots() throws Exception {
        var spec = spec(null);
        var check = ImageImportService.preview(input, snapshot(), "mage.png", "still");
        try (var b = ImageImportService.stage(input, snapshot(), check);
             var c = AnimationImportService.stage(input, snapshot(), preview(spec));
             var other = AnimationImportService.stage(input, snapshot(), preview(spec))) {
            var id = c.publish(db, project);
            assertThrows(Rejected.class, () -> b.publish(db, project));
            assertThrows(Rejected.class, () -> other.publish(db, project));
            assertEquals(1, db.size());
            assertNotNull(db.findById(id));
        }
        clean();
    }

    @Test
    public void hiddenRuntimeNameAndOrphanedAtlasFilenameAreReserved() throws Exception {
        var hidden = (AnimationAssetMeta) db.registerIfAbsent(AssetType.ANIMATION, "animations/other/magecast",
                "orig/animations/private", AssetMeta.AssetScope.INTERNAL);
        StudioAnimationAssets.initializeImportedFrames(hidden, 2);
        db.save(new FileHandle(catalog.toFile()));
        assertThrows(Rejected.class, () -> preview(spec(null)));
        Files.createFile(project.resolve("orig/images/Hero__a2_0000.png"));
        assertThrows(Rejected.class, () -> preview(new Spec("Hero", GRID, null, 12, null, null)));
    }

    @Test
    public void changedPreparedFrameSurvivesAbandonment() throws Exception {
        var approval = preview(spec(null));
        try (var stage = AnimationImportService.stage(input, snapshot(), approval)) {
            Path frame;
            try (var entries = Files.list(stage.folder)) {
                frame = entries.filter(path -> path.toString().endsWith(".png")).findFirst().orElseThrow();
            }
            Files.writeString(frame, "external");
            assertEquals("OUTCOME_UNKNOWN", assertThrows(Rejected.class, stage::close).getMessage());
            assertEquals("external", Files.readString(frame));
            assertFalse(Files.exists(stage.target));
        }
    }
}
