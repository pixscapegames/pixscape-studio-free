package games.pixscape.studio.service;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.ui.main.StudioStartupBenchmark;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.ArrayList;

import static org.junit.Assert.*;

public class ProjectOpenPreparationTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void preparationOwnsPixelsAndDoesNotPublishProjectOrRereadScene() throws Exception {
        com.badlogic.gdx.utils.GdxNativesLoader.load();
        FileHandle file = new FileHandle(temporary.newFolder()).child("project.json");
        StudioStartupBenchmark.generate(file, 0);
        Pixmap pixels = new Pixmap(4, 4, Pixmap.Format.RGBA8888);
        try {
            PixmapIO.writePNG(file.parent().child("atlases/page.png"), pixels);
        } finally {
            pixels.dispose();
        }
        file.parent().child("atlases/scene1.atlas").writeString(
                "page.png\nsize:4,4\nformat:RGBA8888\nfilter:Nearest,Nearest\nrepeat:none\nsprite\nbounds:0,0,4,4\n", false);
        ProjectConfig active = ProjectConfig.getInstance();
        ArrayList<Float> progress = new ArrayList<>();
        PreparedAtlasPublication atlas;
        try (ProjectOpenPreparation prepared = ProjectOpenPreparation.read(file, 7, (value, message) -> progress.add(value))) {
            assertSame("Worker does not publish the singleton", active, ProjectConfig.getInstance());
            atlas = prepared.atlas;
            assertEquals(7, atlas.generation());
            assertEquals(1, atlas.pageCount());
            file.parent().child("scenes/scene1.json").writeString("changed after read", false);
            assertFalse(prepared.sceneFile.readString("UTF-8").contains("changed after read"));
            float previous = 0;
            for (float value : progress) {
                assertTrue(value >= previous);
                assertTrue(value < 1);
                previous = value;
            }
        }
        assertTrue("Temporary native pixels released", atlas.isDisposed());

        file.parent().child("atlases/scene1.normals.atlas").writeString(
                "page.png\nsize:4,4\nformat:RGBA8888\nfilter:Nearest,Nearest\nrepeat:none\nsprite\nbounds:0,0,4,4\n", false);
        ArrayList<Integer> completed = new ArrayList<>();
        try (var withNormals = PreparedAtlasPublication.prepare("scene1", 8,
                file.parent().child("atlases/scene1.atlas"), true, (done, total) -> {
                    assertEquals("Both color and normal pages contribute to progress", 2, total.intValue());
                    completed.add(done);
                })) {
            assertEquals(java.util.List.of(1, 2), completed);
        }
    }

    @Test
    public void absentAtlasIsLoadOnlyAndInvalidPageFailsWithoutPublishing() throws Exception {
        com.badlogic.gdx.utils.GdxNativesLoader.load();
        FileHandle file = new FileHandle(temporary.newFolder()).child("project.json");
        StudioStartupBenchmark.generate(file, 0);
        try (var prepared = ProjectOpenPreparation.read(file, 1, (value, message) -> { })) {
            assertNull(prepared.atlas);
            assertFalse(file.parent().child("atlases/scene1.atlas").exists());
        }
        ProjectConfig before = ProjectConfig.getInstance();
        file.parent().child("atlases/scene1.atlas").writeString(
                "broken.png\nsize:4,4\nformat:RGBA8888\nfilter:Nearest,Nearest\nrepeat:none\nsprite\nbounds:0,0,4,4\n", false);
        file.parent().child("atlases/broken.png").writeString("not a png", false);
        assertThrows(RuntimeException.class, () -> ProjectOpenPreparation.read(file, 2, (value, message) -> { }));
        assertSame(before, ProjectConfig.getInstance());
    }

    @Test
    public void projectAndAssetReadersHaveIndependentJsonState() throws Exception {
        FileHandle file = new FileHandle(temporary.newFolder()).child("project.json");
        StudioStartupBenchmark.generate(file, 0);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> {
                for (int i = 0; i < 50; i++) {
                    assertEquals("Startup 0 pages", ProjectConfig.ProjectIO.loadProject(file).projectTitle);
                    assertEquals(0, AssetMetaDatabase.load(file.parent().child("assets.json")).size());
                }
            });
            var second = executor.submit(() -> {
                for (int i = 0; i < 50; i++) {
                    assertEquals(0, AssetMetaDatabase.fromSnapshotJson(new AssetMetaDatabase().toSnapshotJson()).size());
                    assertNotNull(ProjectConfig.ProjectIO.loadProject(file).getCurrentSceneMeta());
                }
            });
            first.get();
            second.get();
        } finally {
            executor.shutdownNow();
        }
    }
}
