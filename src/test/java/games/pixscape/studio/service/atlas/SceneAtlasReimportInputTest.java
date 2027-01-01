package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.configuration.ProjectConfig;
import org.junit.Test;

import java.nio.file.Files;
import java.util.Set;

import static org.junit.Assert.*;

public class SceneAtlasReimportInputTest {
    @Test
    public void sameSizeAndTimestampReimportReadsOriginalAndNeverCreatesAnInputDirectory() throws Exception {
        AtlasRepackRecoveryIntegrationTest.app();
        var project = new FileHandle(Files.createTempDirectory("atlas-reimport").toFile());
        var cfg = new ProjectConfig();
        cfg.projectDirectoryPath = project.path();
        cfg.createSceneMeta("Main");
        var db = new games.pixscape.studio.asset.AssetMetaDatabase();
        var inputs = new SceneAtlasInputService();
        String path = "orig/tiles/terrain/0__a2.png";
        var source = project.child(path);
        source.parent().mkdirs();
        write(source, 0xffff0000);
        var atlases = Files.createDirectories(project.file().toPath().resolve("atlases"));
        try (var watcher = atlases.getFileSystem().newWatchService()) {
            atlases.register(watcher, java.nio.file.StandardWatchEventKinds.ENTRY_CREATE);
            inputs.select(project, "scene1", Set.of(path), db);
            SceneAtlasLoaderService.packSceneAtlas(cfg, "scene1", project, inputs);
            var first = inputs.capture(project, "scene1");
            inputs.invalidateSources(cfg, project, Set.of(path));
            assertFalse(inputs.isCurrent(first));
            assertTrue(AtlasStudioService.isRepackRequired(project, "scene1"));
            long size = source.length();
            write(source, 0xff00ff00);
            assertEquals(size, source.length());
            inputs.select(project, "scene1", Set.of(path), db);
            SceneAtlasLoaderService.packSceneAtlas(cfg, "scene1", project, inputs);
            var result = inputs.capture(project, "scene1").accepted();
            assertEquals(1, result.reads());
            assertEquals(1, result.encoded());
            var slot = result.plan().regions().get(new WorldAtlasPacker.Key("0__a2", -1)).slot();
            var page = javax.imageio.ImageIO.read(result.plan().pages().get(slot.page()).toFile());
            assertEquals(0xff00ff00, page.getRGB(slot.x(), slot.y()));
            assertFalse(AtlasStudioService.isRepackRequired(project, "scene1"));
            var key = watcher.poll(2, java.util.concurrent.TimeUnit.SECONDS);
            assertNotNull(key);
            do {
                for (var event : key.pollEvents()) {
                    assertNotEquals("input", event.context().toString());
                }
                key.reset();
                key = watcher.poll();
            } while (key != null);
        }
    }

    private static void write(FileHandle file, int rgb) throws Exception {
        var image = new java.awt.image.BufferedImage(1, 1, java.awt.image.BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, rgb);
        javax.imageio.ImageIO.write(image, "png", file.file());
        assertTrue(file.file().setLastModified(1000));
    }
}
