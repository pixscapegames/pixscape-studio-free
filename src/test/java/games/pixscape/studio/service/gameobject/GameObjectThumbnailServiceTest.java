package games.pixscape.studio.service.gameobject;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.GdxNativesLoader;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.gameobject.GameObjectAssetLoader;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.event.EventFlow;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class GameObjectThumbnailServiceTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @BeforeClass
    public static void natives() {
        GdxNativesLoader.load();
    }

    @Test
    public void legacyDetectionUsesDecodedContentAndPreservesCustom128PixelImages() throws Exception {
        FileHandle root = root();
        FileHandle legacy = root.child("legacy.png");
        GameObjectPreviewWriter.writePlaceholder(legacy);
        assertEquals(GameObjectThumbnailPng.Status.LEGACY, GameObjectThumbnailPng.inspect(legacy.file().toPath(), "x").status());
        BufferedImage custom = ImageIO.read(legacy.file());
        custom.setRGB(3, 5, 0xffff0000);
        ImageIO.write(custom, "png", legacy.file());
        assertEquals(GameObjectThumbnailPng.Status.CUSTOM, GameObjectThumbnailPng.inspect(legacy.file().toPath(), "x").status());
        ImageIO.write(new BufferedImage(8193, 1, BufferedImage.TYPE_INT_ARGB), "png", legacy.file());
        assertEquals(GameObjectThumbnailPng.Status.CUSTOM, GameObjectThumbnailPng.inspect(legacy.file().toPath(), "x").status());
        legacy.writeString("broken png", false);
        assertEquals(GameObjectThumbnailPng.Status.CORRUPT, GameObjectThumbnailPng.inspect(legacy.file().toPath(), "x").status());
    }

    @Test
    public void rgbaEncodingRestoresStraightColorAndVerticalOrientationAtomically() throws Exception {
        FileHandle output = root().child("pixels.png");
        var pixels = new GameObjectPreviewCapture.Pixels(1, 2,
                new byte[]{0, (byte) 128, 0, (byte) 128, (byte) 255, 0, 0, (byte) 255});
        var candidate = GameObjectThumbnailPng.prepare(output.file().toPath(), pixels, "signature");
        assertFalse(output.exists());
        GameObjectThumbnailPng.publish(candidate, output.file().toPath());
        BufferedImage image = ImageIO.read(output.file());
        assertEquals(0xffff0000, image.getRGB(0, 0));
        assertEquals(0x8000ff00, image.getRGB(0, 1));
        assertEquals(GameObjectThumbnailPng.Status.VALID, GameObjectThumbnailPng.inspect(output.file().toPath(), "signature").status());
        assertEquals(GameObjectThumbnailPng.Status.STALE, GameObjectThumbnailPng.inspect(output.file().toPath(), "next").status());
        assertFalse(Files.exists(candidate));
    }

    @Test
    public void existingProjectRepairsOnlyNecessaryPreviewsAndReusesThemAfterReopen() throws Exception {
        FileHandle project = root();
        FileHandle missing = asset(project, "missing", 1);
        FileHandle legacy = asset(project, "legacy", 2);
        FileHandle valid = asset(project, "valid", 3);
        FileHandle stale = asset(project, "stale", 4);
        FileHandle corrupt = asset(project, "corrupt", 5);
        FileHandle empty = asset(project, "empty", 0);
        FileHandle custom = asset(project, "custom", 6);
        GameObjectPreviewWriter.writePlaceholder(preview(legacy));
        writeGenerated(project, valid, false, false);
        writeGenerated(project, stale, true, false);
        preview(corrupt).writeString("broken", false);
        ImageIO.write(new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB), "png", preview(custom).file());
        byte[] beforeCustom = preview(custom).readBytes();
        List<FileHandle> sources = List.of(missing, legacy, valid, stale, corrupt, empty, custom);
        ManualWorker worker = new ManualWorker();
        List<Integer> captures = new ArrayList<>();
        try (var service = service(worker, captures)) {
            service.bindProject(project);
            for (FileHandle source : sources) {
                service.watch(source, preview(source), source, ignored -> { });
            }
            assertEquals(0, service.metrics().captures());
            drain(service, worker);
            assertEquals(5, captures.size());
            assertArrayEquals(beforeCustom, preview(custom).readBytes());
            assertEquals(GameObjectThumbnailPng.Status.EMPTY, GameObjectThumbnailPng.inspect(preview(empty).file().toPath(),
                    new GameObjectThumbnailInputs.Reader().read(project, empty).signature).status());
            service.regenerate(custom, preview(custom));
            drain(service, worker);
            assertEquals(6, captures.size());
        }
        ManualWorker reopenedWorker = new ManualWorker();
        try (var service = service(reopenedWorker, captures)) {
            service.bindProject(project);
            for (FileHandle source : sources) {
                service.watch(source, preview(source), source, ignored -> { });
            }
            drain(service, reopenedWorker);
            assertEquals("All generated and empty thumbnails survive reopening", 6, captures.size());
        }
    }

    @Test
    public void hundredAssetsAreProgressiveDeduplicatedAndVisibleFirst() throws Exception {
        FileHandle project = root();
        List<FileHandle> sources = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            sources.add(asset(project, "asset" + i, i));
        }
        ManualWorker worker = new ManualWorker();
        List<Integer> captures = new ArrayList<>();
        AtomicInteger notifications = new AtomicInteger();
        try (var service = service(worker, captures)) {
            service.bindProject(project);
            assertTrue(service.isIdle());
            for (FileHandle source : sources) {
                service.watch(source, preview(source), source, ignored -> notifications.incrementAndGet());
                service.watch(source, preview(source), source, ignored -> notifications.incrementAndGet());
            }
            service.setVisible(sources.get(99), sources.get(99), true);
            assertTrue(captures.isEmpty());
            service.update();
            assertTrue(captures.isEmpty());
            worker.runOne();
            service.update();
            assertEquals(List.of(100), captures);
            drain(service, worker);
            assertEquals(100, captures.size());
            assertEquals(100, notifications.get());
            for (FileHandle source : sources) {
                service.watch(source, preview(source), source, ignored -> notifications.incrementAndGet());
            }
            drain(service, worker);
            assertEquals(100, captures.size());
            assertEquals(100, notifications.get());
        }
    }

    @Test
    public void deletionAfterEncodingNeverPublishesOrRecreatesAThumbnail() throws Exception {
        FileHandle project = root();
        FileHandle source = asset(project, "deleted", 1);
        ManualWorker worker = new ManualWorker();
        try (var service = service(worker, new ArrayList<>())) {
            service.bindProject(project);
            service.regenerate(source, preview(source));
            service.update();
            worker.runOne();
            service.update();
            worker.runOne();
            new GameObjectBrowserService().deleteGameObject(new GameObjectAssetItem("deleted", source, preview(source)));
            service.update();
            assertFalse(source.exists());
            assertFalse(preview(source).exists());
            assertNoTemporaryFiles(project);
        }
    }

    @Test
    public void rapidSavesSupersedeEncodedResultsAndCaptureLatestSavedVersion() throws Exception {
        FileHandle project = root();
        FileHandle source = asset(project, "saved", 1);
        ManualWorker worker = new ManualWorker();
        List<Integer> captures = new ArrayList<>();
        try (var service = service(worker, captures)) {
            service.bindProject(project);
            service.regenerate(source, preview(source));
            service.update();
            worker.runOne();
            service.update();
            worker.runOne();
            asset(project, "saved", 2);
            EventFlow.i().publish(new EventFlow.GameObjectSaved(source));
            asset(project, "saved", 3);
            EventFlow.i().publish(new EventFlow.GameObjectSaved(source));
            EventFlow.i().flush();
            drain(service, worker);
            assertEquals(List.of(1, 3), captures);
            assertEquals(1, service.metrics().published());
            assertEquals(0xff030000, ImageIO.read(preview(source).file()).getRGB(0, 0));
            assertNoTemporaryFiles(project);
        }
    }

    @Test
    public void aCustomPreviewInstalledDuringEncodingWinsPublication() throws Exception {
        FileHandle project = root();
        FileHandle source = asset(project, "customRace", 1);
        ManualWorker worker = new ManualWorker();
        try (var service = service(worker, new ArrayList<>())) {
            service.bindProject(project);
            service.regenerate(source, preview(source));
            service.update();
            worker.runOne();
            service.update();
            worker.runOne();
            ImageIO.write(new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB), "png", preview(source).file());
            byte[] custom = preview(source).readBytes();
            drain(service, worker);
            assertArrayEquals(custom, preview(source).readBytes());
            assertEquals(0, service.metrics().published());
            assertNoTemporaryFiles(project);
        }
    }

    @Test
    public void projectSwitchAndCloseDiscardLateWorkerOutputs() throws Exception {
        FileHandle project = root();
        FileHandle source = asset(project, "old", 1);
        ManualWorker worker = new ManualWorker();
        var service = service(worker, new ArrayList<>());
        service.bindProject(project);
        service.regenerate(source, preview(source));
        service.update();
        worker.runOne();
        service.update();
        service.bindProject(root());
        worker.runOne();
        assertFalse(preview(source).exists());
        service.bindProject(project);
        service.regenerate(source, preview(source));
        service.update();
        worker.runOne();
        service.update();
        service.close();
        worker.runOne();
        assertFalse(preview(source).exists());
        assertNoTemporaryFiles(project);
    }

    @Test
    public void failedCaptureIsSuppressedUntilInputsChangeOrManualRetry() throws Exception {
        FileHandle project = root();
        FileHandle source = asset(project, "failed", 1);
        ManualWorker worker = new ManualWorker();
        AtomicInteger attempts = new AtomicInteger();
        try (var service = new GameObjectThumbnailService(worker, (dir, inputs) -> {
            attempts.incrementAndGet();
            throw new IllegalStateException("Fixture failure");
        })) {
            service.bindProject(project);
            service.regenerate(source, preview(source));
            drain(service, worker);
            for (int i = 0; i < 10; i++) {
                service.watch(source, preview(source), source, ignored -> { });
                drain(service, worker);
            }
            assertEquals(1, attempts.get());
            asset(project, "failed", 2);
            service.watch(source, preview(source), source, ignored -> { });
            drain(service, worker);
            assertEquals(2, attempts.get());
            service.regenerate(source, preview(source));
            drain(service, worker);
            assertEquals(3, attempts.get());
            assertTrue(source.exists());
        }
    }

    @Test
    public void failedWriteKeepsTheAssetAndCleansTemporaryFiles() throws Exception {
        FileHandle project = root();
        FileHandle source = asset(project, "writeFailure", 1);
        preview(source).mkdirs();
        preview(source).child("cannot-replace-directory").writeString("x", false);
        ManualWorker worker = new ManualWorker();
        try (var service = service(worker, new ArrayList<>())) {
            service.bindProject(project);
            service.regenerate(source, preview(source));
            drain(service, worker);
            assertEquals(1, service.metrics().failed());
            assertTrue(source.exists());
            assertTrue(preview(source).isDirectory());
            assertNoTemporaryFiles(project);
        }
    }

    @Test
    public void visualInvalidationOnlyRegeneratesDependentsAndIgnoresParticles() throws Exception {
        FileHandle project = root();
        AssetMetaDatabase database = new AssetMetaDatabase();
        int red = database.registerIfAbsent(AssetType.IMAGE, "red", "orig/red.png", AssetMeta.AssetScope.USER).id();
        int blue = database.registerIfAbsent(AssetType.IMAGE, "blue", "orig/blue.png", AssetMeta.AssetScope.USER).id();
        int particle = database.registerIfAbsent(AssetType.PARTICLE, "fire", "orig/fire.p", AssetMeta.AssetScope.USER).id();
        database.save(project.child("assets.json"));
        project.child("orig/red.png").writeString("red", false);
        project.child("orig/blue.png").writeString("blue", false);
        project.child("orig/fire.p").writeString("fire", false);
        FileHandle first = visualAsset(project, "first", red);
        FileHandle second = visualAsset(project, "second", blue);
        FileHandle excluded = visualAsset(project, "particles", particle);
        var before = new GameObjectThumbnailInputs.Reader().read(project, excluded);
        assertTrue(before.assetIds.isEmpty());
        project.child("orig/fire.p").writeString("changed particles", false);
        assertEquals(before.signature, new GameObjectThumbnailInputs.Reader().read(project, excluded).signature);
        ManualWorker worker = new ManualWorker();
        List<Integer> captures = new ArrayList<>();
        try (var service = service(worker, captures)) {
            service.bindProject(project);
            for (FileHandle source : List.of(first, second, excluded)) {
                service.watch(source, preview(source), source, ignored -> { });
            }
            drain(service, worker);
            project.child("orig/red.png").writeString("new red pixels", false);
            service.invalidate(Set.of(red));
            drain(service, worker);
            assertEquals(4, captures.size());
            service.invalidate(Set.of(particle));
            drain(service, worker);
            assertEquals(4, captures.size());
            EventFlow.i().publish(new EventFlow.GameObjectsChanged(0));
            EventFlow.i().flush();
            drain(service, worker);
            assertEquals(4, captures.size());
        }
    }

    private FileHandle root() throws Exception {
        FileHandle root = new FileHandle(temporary.newFolder());
        root.child("gameobjects").mkdirs();
        return root;
    }

    static FileHandle asset(FileHandle project, String name, int value) {
        var asset = new GameObjectAsset();
        asset.rootSourceEntityId = 1;
        var root = new GameObjectAsset.GameObjectEntityData();
        root.sourceEntityId = 1;
        root.gameObject = new GameObjectAsset.GameObjectData();
        root.transform = new GameObjectAsset.TransformData();
        root.transform.scaleX = root.transform.scaleY = 1;
        root.identity = new GameObjectAsset.IdentityData();
        root.identity.name = Integer.toString(value);
        asset.entities.add(root);
        FileHandle source = project.child("gameobjects/" + name + ".gameobject");
        new GameObjectAssetLoader().save(source, asset);
        return source;
    }

    private static FileHandle visualAsset(FileHandle project, String name, int assetId) {
        FileHandle file = asset(project, name, assetId);
        var asset = new GameObjectAssetLoader().load(file);
        asset.entities.first().assetRef = new GameObjectAsset.AssetRefData();
        asset.entities.first().assetRef.assetId = assetId;
        new GameObjectAssetLoader().save(file, asset);
        return file;
    }

    private static FileHandle preview(FileHandle source) {
        return source.sibling(source.nameWithoutExtension() + ".preview.png");
    }

    private static GameObjectThumbnailService service(ManualWorker worker, List<Integer> captures) {
        return new GameObjectThumbnailService(worker, (project, inputs) -> {
            int value = Integer.parseInt(inputs.asset.entities.first().identity.name);
            captures.add(value);
            return new GameObjectThumbnailService.Capture(value == 0 ? null : pixels(value), 0);
        });
    }

    private static GameObjectPreviewCapture.Pixels pixels(int value) {
        return new GameObjectPreviewCapture.Pixels(1, 1, new byte[]{(byte) value, 0, 0, (byte) 255});
    }

    private static void writeGenerated(FileHandle project, FileHandle source, boolean stale, boolean empty) throws Exception {
        String signature = new GameObjectThumbnailInputs.Reader().read(project, source).signature;
        var candidate = GameObjectThumbnailPng.prepare(preview(source).file().toPath(), empty ? null : pixels(1), stale ? "old" : signature);
        GameObjectThumbnailPng.publish(candidate, preview(source).file().toPath());
    }

    static void drain(GameObjectThumbnailService service, ManualWorker worker) {
        for (int i = 0; i < 2000 && (!service.isIdle() || !worker.tasks.isEmpty()); i++) {
            long before = service.metrics().captures();
            service.update();
            assertTrue("At most one capture per frame", service.metrics().captures() - before <= 1);
            worker.runOne();
        }
        assertTrue("Queue converges", service.isIdle());
    }

    private static void assertNoTemporaryFiles(FileHandle project) {
        for (FileHandle file : project.child("gameobjects").list()) {
            assertFalse(file.name(), file.name().endsWith(".tmp"));
        }
    }

    static final class ManualWorker extends AbstractExecutorService {
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        boolean shutdown;
        void runOne() {
            if (!tasks.isEmpty()) {
                tasks.remove().run();
            }
        }
        @Override public void execute(Runnable command) { tasks.add(command); }
        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown = true; return List.copyOf(tasks); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown && tasks.isEmpty(); }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return isTerminated(); }
    }
}
