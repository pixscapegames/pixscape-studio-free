package games.pixscape.studio.service.asset;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.GdxNativesLoader;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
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
import java.util.Arrays;

import static org.junit.Assert.*;

public class ImageImportServiceTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();
    private final AssetMetaDatabase database = new AssetMetaDatabase();
    private Path inbox, project, png, catalog, images;
    private ImageImportSource source;

    @Before
    public void setup() throws Exception {
        GdxNativesLoader.load();
        inbox = temporary.newFolder("inbox").toPath();
        project = temporary.newFolder("project").toPath();
        images = Files.createDirectories(project.resolve("orig/images"));
        catalog = project.resolve("assets.json");
        source = new ImageImportSource(inbox);
        png = inbox.resolve("stone.png");
        image(png, "PNG", 41, 32);
    }

    private void image(Path file, String format, int width, int height) throws IOException {
        boolean transparent = format.equals("PNG");
        var data = new BufferedImage(width, height, transparent ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        data.setRGB(1, 1, 0x80808591);
        assertTrue(ImageIO.write(data, format, file.toFile()));
    }

    private ImageImportService.Snapshot snapshot() {
        return new ImageImportService.Snapshot(project, database.toSnapshotJson());
    }

    private ImageImportService.Approval preview(String file, String name) throws IOException {
        return ImageImportService.preview(source, snapshot(), file, name);
    }

    private ImageImportService.Staged prepare() throws IOException {
        return ImageImportService.stage(source, snapshot(), preview("stone.png", "rock"));
    }

    private void noStage() throws IOException {
        try (var files = Files.list(project)) {
            assertFalse(files.anyMatch(p -> p.getFileName().toString().startsWith(".image-import-")));
        }
    }

    @Test
    public void fileVerificationChecksTheEntireContentAcrossReadBoundaries() throws IOException {
        for (int length : new int[]{0, 1, 8191, 8192, 8193, 65535, 65536, 65537, 131073}) {
            var bytes = new byte[length];
            Arrays.fill(bytes, (byte) 42);
            Files.write(png, bytes);
            var expected = ImageImportSource.digest(bytes);
            assertTrue(ImageImportSource.matches(png, expected));

            if (length > 0) {
                bytes[length - 1]++;
                Files.write(png, bytes);
                assertFalse(ImageImportSource.matches(png, expected));
                bytes[length - 1]--;
            }
            Files.write(png, Arrays.copyOf(bytes, length + 1));
            assertFalse(ImageImportSource.matches(png, expected));
        }
    }

    @Test
    public void transparentPreviewIsReadOnlyAndFirstPublicationWorksWithoutCatalogFile() throws Exception {
        String before = database.toSnapshotJson();
        var original = Files.readAllBytes(png);
        var check = preview("stone.png", null);
        assertEquals("stone", check.name());
        assertEquals(41, check.width());
        assertEquals(32, check.height());
        assertEquals(original.length, check.bytes());
        assertEquals(before, database.toSnapshotJson());
        assertFalse(Files.exists(catalog));
        noStage();
        try (var staged = ImageImportService.stage(source, snapshot(), check)) {
            int id = staged.publish(database, project);
            var asset = database.findById(id);
            assertEquals(AssetMeta.AssetScope.USER, asset.scope);
            assertEquals("images/stone", asset.logicalPath());
            var target = project.resolve(asset.sourceRelPath());
            assertArrayEquals(original, Files.readAllBytes(target));
            assertEquals(0x80808591, ImageIO.read(target.toFile()).getRGB(1, 1));
            assertSame(asset, database.findUniqueBySourceRelPath(asset.sourceRelPath(), AssetType.IMAGE));
            assertThrows(Rejected.class, () -> staged.publish(database, project));
        }
        noStage();
        assertArrayEquals(original, Files.readAllBytes(png));
        assertEquals(database.toSnapshotJson(), AssetMetaDatabase.load(new FileHandle(catalog.toFile())).toSnapshotJson());
    }

    @Test
    public void jpegAppendRetainsExistingIdentitiesAndNeverReimports() throws Exception {
        var existing = database.registerIfAbsent(AssetType.IMAGE, "images/hidden", null, AssetMeta.AssetScope.INTERNAL);
        database.save(new FileHandle(catalog.toFile()));
        assertThrows(Rejected.class, () -> preview("stone.png", "Hidden"));
        for (String extension : new String[]{"jpg", "JPEG"}) {
            var file = inbox.resolve("test." + extension);
            image(file, "JPEG", 19, 21);
            var check = preview(file.getFileName().toString(), "new_" + extension);
            assertEquals("JPEG", check.format());
            try (var staged = ImageImportService.stage(source, snapshot(), check)) {
                int id = staged.publish(database, project);
                assertEquals(-1L, Files.mismatch(file, project.resolve(database.findById(id).sourceRelPath())));
            }
            assertSame(existing, database.findById(existing.id()));
            assertThrows(Rejected.class, () -> preview(file.getFileName().toString(), "new_" + extension));
            assertThrows(Rejected.class, () -> preview("stone.png", "NEW_" + extension));
        }
        noStage();
    }

    @Test
    public void localDedicatedRootsAndSimpleNamesOnly() throws Exception {
        assertThrows(IOException.class, () -> new ImageImportSource(Path.of(".")));
        assertThrows(IOException.class, () -> new ImageImportSource(project.getRoot()));
        assertThrows(IOException.class, () -> new ImageImportSource(png));
        assertThrows(Rejected.class, () -> source.checkProject(inbox));
        assertThrows(Rejected.class, () -> source.checkProject(inbox.getParent()));
        assertThrows(Rejected.class, () -> new ImageImportSource(images).checkProject(project));
        for (var bad : new String[]{"../stone", "sub/file", "file:stream", "NUL", "a.b", "LPT1", "x ", "a__a4", "a\\b"}) {
            assertThrows(Rejected.class, () -> preview(bad + ".png", null));
            assertThrows(Rejected.class, () -> preview("stone.png", bad));
        }
    }

    @Test
    public void malformedAndTruncatedFilesNeverPublish() throws Exception {
        Files.copy(png, inbox.resolve("other.jpg"));
        assertThrows(Rejected.class, () -> preview("other.jpg", null));
        assertThrows(Rejected.class, () -> preview("other.webp", null));
        byte[] bytes = Files.readAllBytes(png);
        Files.write(png, Arrays.copyOf(bytes, bytes.length - 1));
        assertThrows(Rejected.class, () -> preview("stone.png", null));
        Files.write(png, new byte[0]);
        assertThrows(Rejected.class, () -> preview("stone.png", null));
        var jpeg = inbox.resolve("other.jpg");
        image(jpeg, "JPEG", 25, 30);
        Files.write(jpeg, Arrays.copyOf(Files.readAllBytes(jpeg), (int) Files.size(jpeg) - 2));
        assertThrows(Rejected.class, () -> preview("other.jpg", null));
        assertTrue(database.isEmpty());
        noStage();
    }

    @Test
    public void dimensionsAndReadBudgetAreInclusive() throws Exception {
        image(png, "PNG", 2048, 2);
        assertEquals(2048, preview("stone.png", null).width());
        image(png, "PNG", 2, 2049);
        assertEquals("IMAGE_SIZE_LIMIT", assertThrows(Rejected.class, () -> preview("stone.png", null)).getMessage());
        try (var file = new java.io.RandomAccessFile(png.toFile(), "rw")) {
            file.setLength(ImageImportSource.MAX_BYTES);
            assertEquals(ImageImportSource.MAX_BYTES, ImageImportSource.bounded(png, ImageImportSource.MAX_BYTES).length);
            file.setLength(ImageImportSource.MAX_BYTES + 1);
        }
        assertEquals("IMPORT_SIZE_LIMIT", assertThrows(Rejected.class, () -> preview("stone.png", null)).getMessage());
    }

    @Test
    public void equalLengthAndTimestampCannotHideSourceOrCatalogChanges() throws Exception {
        database.save(new FileHandle(catalog.toFile()));
        var approved = preview("stone.png", null);
        var time = Files.getLastModifiedTime(png);
        var bytes = Files.readAllBytes(png);
        bytes[bytes.length / 2] ^= 1;
        Files.write(png, bytes);
        Files.setLastModifiedTime(png, time);
        assertThrows(Rejected.class, () -> ImageImportService.stage(source, snapshot(), approved));
        bytes[bytes.length / 2] ^= 1;
        Files.write(png, bytes);
        var modified = Files.getLastModifiedTime(catalog);
        var json = Files.readAllBytes(catalog);
        try (var staged = prepare()) {
            json[0] = ' ';
            Files.write(catalog, json);
            Files.setLastModifiedTime(catalog, modified);
            assertThrows(Rejected.class, () -> staged.publish(database, project));
        }
        assertArrayEquals(json, Files.readAllBytes(catalog));
        assertTrue(database.isEmpty());
        noStage();
    }

    @Test
    public void newLiveStateAndDifferentProjectRejectPreparedAppend() throws Exception {
        try (var staged = prepare()) {
            assertThrows(Rejected.class, () -> staged.publish(database, inbox));
        }
        try (var staged = prepare()) {
            var other = database.registerIfAbsent(AssetType.IMAGE, "images/other", null, AssetMeta.AssetScope.USER);
            assertThrows(Rejected.class, () -> staged.publish(database, project));
            assertSame(other, database.findById(other.id()));
        }
        assertFalse(Files.exists(catalog));
        noStage();
    }

    @Test
    public void exclusiveImageAcquisitionPreservesCompetingFile() throws Exception {
        var target = images.resolve("rock__a" + database.nextId() + ".png");
        try (var staged = prepare()) {
            Files.writeString(target, "other");
            assertThrows(IOException.class, () -> staged.publish(database, project));
        }
        assertEquals("other", Files.readString(target));
        assertThrows(Rejected.class, () -> preview("stone.png", "rock"));
        assertTrue(database.isEmpty());
        assertFalse(Files.exists(catalog));
        noStage();
    }

    @Test
    public void onlyOneOfTwoStagedCandidatesCanCommit() throws Exception {
        try (var first = prepare(); var second = prepare()) {
            int id = first.publish(database, project);
            byte[] written = Files.readAllBytes(catalog);
            assertThrows(Rejected.class, () -> second.publish(database, project));
            assertArrayEquals(written, Files.readAllBytes(catalog));
            assertSame(database.findById(id), database.findByLogicalPath("images/rock"));
        }
        assertEquals(1, database.size());
        noStage();
    }

    @Test
    public void preparedExternalImageIsACopyButChangedPublicationCannotReportSuccess() throws Exception {
        byte[] approved = Files.readAllBytes(png);
        try (var stage = prepare()) {
            Files.writeString(png, "external change");
            stage.acquire();
            assertArrayEquals(approved, Files.readAllBytes(stage.target));
            assertTrue(stage.owned());
            Files.writeString(stage.target, "changed through hard link");
            assertFalse(stage.owned());
            assertThrows(IOException.class, stage::release);
            assertEquals("changed through hard link", Files.readString(stage.target));
            assertEquals("OUTCOME_UNKNOWN", assertThrows(Rejected.class, stage::close).getMessage());
        }
    }

    @Test
    public void cleanupPreservesAReplacedCatalogCandidate() throws Exception {
        try (var stage = prepare()) {
            Files.delete(stage.json);
            Files.writeString(stage.json, "external");
            assertEquals("OUTCOME_UNKNOWN", assertThrows(Rejected.class, stage::close).getMessage());
            assertEquals("external", Files.readString(stage.json));
            assertFalse(Files.exists(catalog));
        }
    }

    @Test
    public void changedBackupIsNeitherInstalledOnRollbackNorDiscardedOnSuccess() throws Exception {
        var original = database.registerIfAbsent(AssetType.IMAGE, "images/first", null, AssetMeta.AssetScope.USER);
        for (boolean commit : new boolean[]{false, true}) {
            byte[] disk = database.storageBytes();
            Files.write(catalog, disk);
            String live = database.toSnapshotJson();
            var candidate = AssetMetaDatabase.fromSnapshotJson(live);
            var meta = candidate.registerIfAbsent(AssetType.IMAGE, "images/rock", "orig/images/rock.png",
                    AssetMeta.AssetScope.USER);
            byte[] image = Files.readAllBytes(png);
            Path target = images.resolve("rock.png");
            var stage = new ImageImportService.Staged(new ImageImportService.Snapshot(project, live),
                    ImageImportSource.directoryKey(project), ImageImportSource.digest(image), target, candidate,
                    meta, disk, candidate.storageBytes()) {
                @Override
                boolean owned() throws IOException {
                    Files.writeString(folder.resolve("previous"), "external");
                    return commit && super.owned();
                }
            };
            try (stage) {
                ImageImportService.stageFile(stage, image);
                assertEquals("OUTCOME_UNKNOWN",
                        assertThrows(Rejected.class, () -> stage.publish(database, project)).getMessage());
                assertEquals("external", Files.readString(stage.folder.resolve("previous")));
                assertEquals(commit, Files.exists(catalog));
                assertEquals(commit, Files.exists(target));
                assertSame(original, database.findById(original.id()));
                assertEquals(commit ? 2 : 1, database.size());
                assertTrue(database.nextId() > meta.id());
                if (commit) {
                    assertArrayEquals(database.storageBytes(), Files.readAllBytes(catalog));
                }
            }
        }
    }
}
