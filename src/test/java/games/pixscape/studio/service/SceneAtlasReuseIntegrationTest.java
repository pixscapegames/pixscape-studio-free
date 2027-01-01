package games.pixscape.studio.service;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.headless.HeadlessApplication;
import com.badlogic.gdx.backends.headless.HeadlessApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.service.atlas.AtlasStudioService;
import games.pixscape.studio.service.atlas.SceneAtlasLoaderService;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;

import static org.junit.Assert.*;

public class SceneAtlasReuseIntegrationTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @BeforeClass
    public static void app() {
        if (Gdx.app == null) new HeadlessApplication(new ApplicationAdapter() {
        },
                new HeadlessApplicationConfiguration());
    }

    @Test
    public void unchangedSaveReusesThePlanAndAddingCarExtendsItOnce() throws Exception {
        var project = new FileHandle(temporaryFolder.newFolder("project"));
        var db = new games.pixscape.studio.asset.AssetMetaDatabase();
        var inputs = new games.pixscape.studio.service.atlas.SceneAtlasInputService();
        writePng(project.child("wheel.png"), 0xff00ff00);
        writePng(project.child("car.png"), 0xff0000ff);
        inputs.select(project, "scene", java.util.Set.of("wheel.png"), db);
        SceneAtlasLoaderService.packSceneAtlas(null, "scene", project, inputs);
        var before = inputs.publishedPlan(project, "scene");
        assertNotNull(before);
        assertFalse(inputs.select(project, "scene", java.util.Set.of("wheel.png"), db));
        assertSame(before, inputs.publishedPlan(project, "scene"));
        assertTrue(inputs.include(project, "scene", java.util.Set.of("car.png"), db));
        assertNull(inputs.publishedPlan(project, "scene"));
        assertFalse(inputs.include(project, "scene", java.util.Set.of("car.png"), db));
        SceneAtlasLoaderService.packSceneAtlas(null, "scene", project, inputs);
        assertEquals(3, inputs.publishedPlan(project, "scene").regions().size());
        assertFalse(project.child("atlases/input").exists());
    }

    @Test
    public void saveCompletionRequiresPublishedGenerationAndPropagatesFailure() {
        assertFalse(SceneService.packPublishedOrThrow("scene", 4, null, true));
        try {
            SceneService.packPublishedOrThrow("scene", 4, null, false);
            fail("Worker termination alone must not be success");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("without publication"));
        }
        RuntimeException failure = new RuntimeException("invalid atlas");
        try {
            SceneService.packPublishedOrThrow("scene", 4,
                    new AtlasStudioService.PackCompletion("scene", 4, failure), false);
            fail("Pack failure must reach save");
        } catch (IllegalStateException expected) {
            assertSame(failure, expected.getCause());
        }
        assertFalse(SceneService.packPublishedOrThrow("scene", 4,
                new AtlasStudioService.PackCompletion("scene", 3, null), true));
        assertTrue(SceneService.packPublishedOrThrow("scene", 4,
                new AtlasStudioService.PackCompletion("scene", 4, null), false));
    }

    private static void writePng(FileHandle output, int argb) throws Exception {
        output.parent().mkdirs();
        BufferedImage image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) image.setRGB(x, y, argb);
        ImageIO.write(image, "png", output.file());
    }
}
