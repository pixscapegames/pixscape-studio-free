package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.headless.HeadlessApplication;
import com.badlogic.gdx.backends.headless.HeadlessApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;
import games.pixscape.studio.asset.AssetMeta.AssetScope;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.io.StudioIO;
import games.pixscape.studio.service.ProjectFileCleanupService;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class AtlasRepackRecoveryIntegrationTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @BeforeClass
    public static void app() {
        if (Gdx.app == null) new HeadlessApplication(new ApplicationAdapter() {
        },
                new HeadlessApplicationConfiguration());
    }

    @Test
    public void eitherMarkerSurvivesRefusalAndOnlyItsOwnPublicationClearsBoth() throws Exception {
        var project = new FileHandle(temporaryFolder.newFolder());
        var cfg = new ProjectConfig();
        cfg.projectDirectoryPath = project.path();
        var input = project.child("atlases/input/scene");
        writePng(input.child("a.png"), 0xffff0000);
        var legacy = input.child(".repack-required");
        var foreign = project.child("atlases/scene.repack-required.bak");
        foreign.writeString("keep", false);
        AtlasStudioService.requireRepack(project, "other");
        for (int version = 1; version <= 3; version++) {
            if ((version & 1) != 0) {
                legacy.writeString("", false);
            }
            if ((version & 2) != 0) {
                AtlasStudioService.requireRepack(project, "scene");
            }
            assertTrue(AtlasStudioService.isRepackRequired(project, "scene"));
            var fresh = new SceneAtlasInputService();
            assertNull(fresh.capture(project, "scene").accepted());
            assertThrows(IllegalStateException.class, () -> AtlasStudioService.repackImportedScenes(
                    cfg, project, Set.of("scene"), () -> {}, () -> {
                        throw new IllegalStateException("publication refused");
                    }, fresh, ignored -> {}));
            assertTrue(AtlasStudioService.isRepackRequired(project, "scene"));
            SceneAtlasLoaderService.packSceneAtlas(cfg, "scene", project, fresh);
            assertFalse(legacy.exists());
            assertFalse(marker(project).exists());
            assertTrue(AtlasStudioService.isRepackRequired(project, "other"));
            assertNotNull(fresh.publishedPlan(project, "scene"));
            assertEquals("keep", foreign.readString());
        }
    }

    @Test
    public void markerWriteFailurePrecedesColorReplacement() throws Exception {
        var project = new FileHandle(temporaryFolder.newFolder());
        var cfg = new ProjectConfig();
        cfg.projectDirectoryPath = project.path();
        var source = project.child("orig/a.png");
        var input = project.child("atlases/input/scene/a.png");
        writePng(source, 0xffff0000);
        writePng(input, 0xff0000ff);
        var before = input.readBytes();
        marker(project).writeString("foreign", false);
        var inputs = new SceneAtlasInputService();
        assertThrows(IllegalStateException.class, () -> inputs.ensureImageInInput(cfg, "scene", "orig/a.png"));
        assertArrayEquals(before, input.readBytes());
        assertEquals("foreign", marker(project).readString());
        assertTrue(marker(project).delete());
        var foreign = input.parent().child(".repack-required/keep");
        foreign.writeString("untouched", false);
        assertThrows(IllegalStateException.class, () -> inputs.syncSceneAtlasInput(cfg, "scene", project, Set.of("orig/a.png")));
        assertEquals("untouched", foreign.readString());
        assertArrayEquals(before, input.readBytes());
    }

    @Test
    public void failedSameNamePixelChangeRepacksAfterRestartThenSkips() throws Exception {
        ProjectConfig previous = ProjectConfig.getInstance();
        FileHandle project = new FileHandle(temporaryFolder.newFolder("project"));
        FileHandle source = project.child("images/A.png");
        FileHandle input = project.child("atlases/input/scene/A.png");
        FileHandle atlases = project.child("atlases");
        FileHandle atlas = atlases.child("scene.atlas");
        AtomicInteger packs = new AtomicInteger();
        AtomicBoolean failNextPack = new AtomicBoolean(true);
        ProjectConfig config = new ProjectConfig();
        config.projectDirectoryPath = project.path();
        ProjectConfig.setInstance(config);
        try {
            writePng(source, 0xffff0000);
            assertTrue(StudioIO.copyIfDifferent(source, input));
            SceneAtlasLoaderService.packSceneAtlasToDirectory(config, "scene", project, atlases);
            assertEquals(0xffff0000, regionPixel(atlas, "A"));

            Harness first = new Harness(project, packs, failNextPack);
            try {
                assertFalse(save(first, source, input, project, atlas));
                assertEquals(0, packs.get());

                writePng(source, 0xff267bd9);
                assertTrue(source.file().setLastModified(input.lastModified() + 2000L));
                try {
                    save(first, source, input, project, atlas);
                    fail("The failed pack must fail the save");
                } catch (IllegalStateException expected) {
                    assertTrue(expected.getMessage().contains("pack failed"));
                }
                assertEquals(1, packs.get());
                assertEquals(0xffff0000, regionPixel(atlas, "A"));
                assertTrue(marker(project).exists());
            } finally {
                first.service.disposeAsyncPack();
            }

            Harness restarted = new Harness(project, packs, failNextPack);
            try {
                assertTrue(save(restarted, source, input, project, atlas));
                assertEquals(2, packs.get());
                assertEquals(0xff267bd9, regionPixel(atlas, "A"));
                assertFalse(marker(project).exists());
                assertFalse(save(restarted, source, input, project, atlas));
                assertEquals(2, packs.get());
            } finally {
                restarted.service.disposeAsyncPack();
            }
            Harness cleanStartup = new Harness(project, packs, failNextPack);
            try {
                assertFalse(save(cleanStartup, source, input, project, atlas));
                assertEquals(2, packs.get());
            } finally {
                cleanStartup.service.disposeAsyncPack();
            }
        } finally {
            ProjectConfig.setInstance(previous);
        }
    }

    @Test
    public void publishedSceneReusesOnePlanAcrossSyncAsyncAndRejectedImports() throws Exception {
        var project = new FileHandle(temporaryFolder.newFolder("two-pages"));
        var atlas = project.child("atlases/scene.atlas");
        var first = project.child("orig/a__a1.png");
        var second = project.child("orig/b__a2.png");
        var old = ProjectConfig.getInstance();
        var config = new ProjectConfig();
        config.projectDirectoryPath = project.path();
        var executor = new ControlledAtlasExecutor();
        var request = new AtomicReference<SceneAtlasInputService.InputRequest>();
        var rejectAfterMove = new AtomicBoolean();
        var service = new AtlasStudioService(null, (tag, generation, reason) ->
                AtlasStudioService.packAsyncToTemp(request.get(), generation, false,
                        new AtlasPackProgress()), executor, () -> 0L, (artifact, root) -> {
            ProjectFileCleanupService.deleteSceneAtlasFiles(project, "scene");
            assertTrue(artifact.outputDir().child("scene.png").exists());
            assertTrue(artifact.outputDir().child("scene-2.png").exists());
            AtlasStudioService.moveAtlasArtifactToFinalDir(artifact, root);
            assertFalse(artifact.outputDir().child("scene.png").exists());
            assertFalse(artifact.outputDir().child("scene-2.png").exists());
            if (rejectAfterMove.get()) {
                throw new IllegalStateException("Rejected after file replacement");
            }
        });
        var inputs = service.inputService();
        Runnable sync = () -> inputs.syncSceneAtlasInput(config, "scene", project, Set.of("orig/a__a1.png", "orig/b__a2.png"));
        ProjectConfig.setInstance(config);
        try {
            largeTile(first, 0xffff0000);
            largeTile(second, 0xff00ff00);
            service.repackImportedScenes(config, project, Set.of("scene"), sync, () -> {});
            var initial = inputs.capture(project, "scene").accepted();
            assertEquals(2, initial.encoded());
            assertEquals(2, initial.reads());
            assertEquals(0xffff0000, regionPixel(atlas, "a__a1"));
            assertEquals(0xff00ff00, regionPixel(atlas, "b__a2"));
            var other = new WorldAtlasPacker.Key("b__a2", -1);
            var position = initial.plan().regions().get(other).slot();
            assertEquals(1, position.page());
            var unchanged = atlas.sibling("scene-2.png").readBytes();

            SceneAtlasLoaderService.packSceneAtlas(config, "scene", project, inputs);
            var same = inputs.capture(project, "scene").accepted();
            assertEquals(0, same.reads());
            assertEquals(0, same.encoded());
            assertArrayEquals(unchanged, atlas.sibling("scene-2.png").readBytes());
            assertEquals(0xff00ff00, regionPixel(atlas, "b__a2"));

            long timestamp = first.lastModified();
            largeTile(first, 0xff0000ff);
            assertTrue(first.file().setLastModified(timestamp));
            AtlasStudioService.validateTilesetImportCandidate(first.parent(), java.util.List.of(first.name()));
            assertSame(same, inputs.capture(project, "scene").accepted());
            sync.run();
            request.set(inputs.capture(project, "scene"));
            service.requestAsyncPack("scene");
            service.updateAsyncPack();
            executor.runNext();
            assertSame(same, inputs.capture(project, "scene").accepted());
            service.applyIfPackReady();
            assertNull(service.lastPackCompletion().failure());
            var updated = inputs.capture(project, "scene").accepted();
            assertEquals(1, updated.encoded());
            assertEquals(1, updated.reads());
            assertEquals(position, updated.plan().regions().get(other).slot());
            assertArrayEquals(unchanged, atlas.sibling("scene-2.png").readBytes());
            assertEquals(0xff0000ff, regionPixel(atlas, "a__a1"));
            assertEquals(0xff00ff00, regionPixel(atlas, "b__a2"));

            largeTile(first, 0xffffff00);
            sync.run();
            assertThrows(IllegalStateException.class, () -> service.repackImportedScenes(config, project,
                    Set.of("scene"), () -> {}, () -> {
                        throw new IllegalStateException("Rejected resources");
                    }));
            assertSame(updated, inputs.capture(project, "scene").accepted());
            assertEquals(0xff0000ff, regionPixel(atlas, "a__a1"));
            SceneAtlasLoaderService.packSceneAtlas(config, "scene", project, inputs);
            assertEquals(1, inputs.capture(project, "scene").accepted().encoded());
            assertEquals(0xffffff00, regionPixel(atlas, "a__a1"));
            assertEquals(0xff00ff00, regionPixel(atlas, "b__a2"));

            // A late refusal can leave the rejected pixels behind the accepted page names.
            rejectAfterMove.set(true);
            largeTile(first, 0xffff0000);
            sync.run();
            request.set(inputs.capture(project, "scene"));
            service.requestAsyncPack("scene");
            service.updateAsyncPack();
            executor.runNext();
            service.applyIfPackReady();
            assertEquals("Rejected after file replacement", service.lastPackCompletion().failure().getMessage());
            assertTrue(marker(project).exists());
            assertEquals(0xffff0000, regionPixel(atlas, "a__a1"));
            largeTile(first, 0xffffff00);
            sync.run();
            SceneAtlasLoaderService.packSceneAtlas(config, "scene", project, inputs);
            assertEquals(0xffffff00, regionPixel(atlas, "a__a1"));
            assertEquals(position, inputs.capture(project, "scene").accepted().plan().regions().get(other).slot());

            // A second new sprite arrives after capture but before the worker starts.
            rejectAfterMove.set(false);
            writePng(project.child("orig/c.png"), 0xff123456);
            writePng(project.child("orig/d.png"), 0xff654321);
            assertTrue(inputs.ensureImageInInput(config, "scene", "orig/c.png"));
            request.set(inputs.capture(project, "scene"));
            service.requestAsyncPack("scene");
            long generation = service.currentPackGeneration();
            assertTrue(inputs.ensureImageInInput(config, "scene", "orig/d.png"));
            service.updateAsyncPack();
            executor.runNext();
            service.applyIfPackReady();
            assertEquals(generation, service.currentPackGeneration());
            assertEquals(generation, service.lastPackCompletion().generation());
            assertNull(service.lastPackCompletion().failure());
            assertEquals(0xff123456, regionPixel(atlas, "c"));
            assertEquals(0xff654321, regionPixel(atlas, "d"));
        } finally {
            service.disposeAsyncPack();
            ProjectConfig.setInstance(old);
        }
    }

    @Test
    public void replacingEvenTheSameNormalAfterCaptureInvalidatesTheWaitingWorker() throws Exception {
        var root = new FileHandle(temporaryFolder.newFolder());
        var db = new AssetMetaDatabase();
        var tile = (TileAssetMeta) db.registerIfAbsent(AssetType.TILE, "tiles/a", "a__a1.png", AssetScope.USER);
        tile.normalSourceRelPath = "normal.png";
        var inputs = new SceneAtlasInputService();
        var cold = inputs.capture(root, "scene");
        writePng(root.child("atlases/input/scene/" + tile.sourceRelPath()), 0xffffffff);
        writePng(root.child(tile.normalSourceRelPath), 0xff0000ff);
        assertTrue(inputs.syncNormals(root, "scene", db, null).changed());
        assertTrue(inputs.isCurrent(cold));
        SceneAtlasLoaderService.packSceneAtlas(new ProjectConfig(), "scene", root, inputs);
        for (int color : new int[]{0xff123456, 0xff654321}) {
            var waiting = inputs.capture(root, "scene");
            writePng(root.child(tile.normalSourceRelPath), color);
            assertTrue(inputs.syncNormals(root, "scene", db, null).changed());
            try (var prepared = SceneAtlasInputService.prepare(waiting)) {
                assertTrue(prepared.filesCurrent());
                assertFalse(inputs.isCurrent(waiting));
            }
        }
        var latest = inputs.capture(root, "scene");
        assertFalse(inputs.syncNormals(root, "scene", db, null).changed());
        assertTrue(inputs.isCurrent(latest));
    }

    @Test
    public void canonicalTagCannotBeRedirectedByAnotherSceneName() throws Exception {
        var project = new FileHandle(temporaryFolder.newFolder("tags"));
        var config = new ProjectConfig();
        config.createSceneMeta("Main");
        config.createSceneMeta("scene1");
        assertEquals("scene1", config.canonicalSceneTag("Main"));
        assertEquals("scene2", config.canonicalSceneTag("scene1"));
        writePng(project.child("atlases/input/scene1/a.png"), 0xffff0000);
        writePng(project.child("atlases/input/scene2/b.png"), 0xff0000ff);
        var inputs = new SceneAtlasInputService();
        SceneAtlasLoaderService.packSceneAtlas(config, "scene1", project, inputs);
        assertFalse(project.child("atlases/scene2.atlas").exists());
        assertEquals(0xffff0000, regionPixel(project.child("atlases/scene1.atlas"), "a"));
        assertNull(inputs.capture(project, "scene2").accepted());
    }

    private static void largeTile(FileHandle file, int color) throws Exception {
        file.parent().mkdirs();
        var image = new BufferedImage(1024, 1024, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(4, 4, color);
        ImageIO.write(image, "png", file.file());
    }

    private static boolean save(Harness harness, FileHandle source, FileHandle input,
                                FileHandle project, FileHandle atlas) throws Exception {
        boolean inputChanged = StudioIO.copyIfDifferent(source, input);
        if (inputChanged) {
            // Keep the source/destination metadata stable for the following unchanged save.
            assertTrue(input.file().setLastModified(source.lastModified()));
            harness.service.markRepackRequired(project, "scene");
        }
        if (!inputChanged && !harness.service.hasAsyncPackQueuedOrRunningFor("scene")
                && harness.service.coversCurrentInput("scene", input.parent(), atlas)) {
            return false;
        }
        long generation = harness.service.requestAsyncPack("scene",
                AsyncAtlasRepackCoordinator.RepackReason.SAVE);
        harness.service.updateAsyncPack();
        harness.executor.runNext();
        harness.service.applyIfPackReady();
        AtlasStudioService.PackCompletion completion = harness.service.lastPackCompletion();
        if (completion == null || completion.generation() != generation) {
            throw new IllegalStateException("Pack ended without publication");
        }
        if (completion.failure() != null) throw new IllegalStateException("Atlas pack failed",
                completion.failure());
        return true;
    }

    private static FileHandle marker(FileHandle project) {
        return project.child("atlases/scene.repack-required");
    }

    private static int regionPixel(FileHandle atlas, String name) throws Exception {
        TextureAtlasData data = new TextureAtlasData(atlas, atlas.parent(), false);
        for (TextureAtlasData.Region region : data.getRegions()) {
            if (name.equals(region.name)) {
                BufferedImage page = ImageIO.read(region.page.textureFile.file());
                return page.getRGB(region.left + 4, region.top + 4);
            }
        }
        throw new AssertionError("Missing region " + name);
    }

    private static void writePng(FileHandle file, int color) throws Exception {
        file.parent().mkdirs();
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) image.setRGB(x, y, color);
        ImageIO.write(image, "png", file.file());
    }

    private static final class Harness {
        final ControlledAtlasExecutor executor = new ControlledAtlasExecutor();
        final AtlasStudioService service;

        Harness(FileHandle project, AtomicInteger packs, AtomicBoolean failNextPack) {
            service = new AtlasStudioService(null, (tag, generation, reason) -> {
                packs.incrementAndGet();
                if (failNextPack.getAndSet(false)) throw new IllegalStateException("pack failed");
                FileHandle output = project.child("atlases/.tmp/" + tag + "-gen" + generation);
                SceneAtlasCoverage.Validation validation =
                        SceneAtlasLoaderService.packSceneAtlasToDirectory(
                                ProjectConfig.getInstance(), tag, project, output);
                return new AtlasStudioService.ScenePrepared(tag, output, output.child(tag + ".atlas"),
                        validation, null, false);
            }, executor, () -> 0L, (artifact, atlasesDir) -> {
                // The prepared files are private to this generation until this callback publishes them.
                for (FileHandle file : artifact.outputDir().list()) {
                    if (!file.isDirectory()) file.copyTo(atlasesDir.child(file.name()));
                }
            });
        }
    }
}
