package games.pixscape.studio.ui.preview;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.JsonReader;
import games.pixscape.runtime.configuration.AtlasFilter;
import games.pixscape.runtime.loading.RuntimeProjectIO;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.RuntimeExport;
import games.pixscape.studio.io.StudioFs;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.attribute.FileTime;

import static org.junit.Assert.*;

public class AtlasFilterPreviewTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void studioAndRuntimeRoundTripAllPairsAndReuseExportWithoutPacking() throws Exception {
        FileHandle studio = new FileHandle(folder.newFolder("studio"));
        FileHandle output = new FileHandle(folder.newFolder("output"));
        FileHandle project = studio.child("filters.json");
        FileHandle runtime = output.child(RuntimeExport.RUNTIME_DIR_NAME);
        FileHandle file = runtime.child("project.json");
        studio.child(StudioFs.DIR_SCENES).child("scene1.json").writeString(
                "{\"metadata\":{\"version\":1},\"componentIdentifiers\":{},\"archetypes\":{},\"entities\":{}}", false);
        new AssetMetaDatabase().save(studio.child(StudioFs.FILE_ASSETS_JSON));
        ProjectConfig cfg = new ProjectConfig();
        cfg.projectTitle = "Atlas filters";
        cfg.projectFileName = "filters";
        cfg.exportRootPathDir = output.path();
        cfg.createSceneMeta("Main");
        FileHandle sentinel = runtime.child("atlases/untouched.png");
        // Start at Linear/Nearest, Nearest/Linear. Gray code changes exactly one axis per step.
        for (int step = 0; step < 16; step++) {
            int mask = 6 ^ step ^ (step >> 1);
            cfg.sceneAtlasMinFilter = value(mask, 8);
            cfg.sceneAtlasMagFilter = value(mask, 4);
            cfg.hudAtlasMinFilter = value(mask, 2);
            cfg.hudAtlasMagFilter = value(mask, 1);
            ProjectConfig.ProjectIO.saveProject(cfg, project);
            checkFields(project, mask);
            ProjectConfig reopened = ProjectConfig.ProjectIO.loadProject(project);
            assertEquals(cfg.sceneAtlasMinFilter, reopened.sceneAtlasMinFilter);
            assertEquals(cfg.sceneAtlasMagFilter, reopened.sceneAtlasMagFilter);
            assertEquals(cfg.hudAtlasMinFilter, reopened.hudAtlasMinFilter);
            assertEquals(cfg.hudAtlasMagFilter, reopened.hudAtlasMagFilter);

            if (step > 0) {
                PreviewLauncher.preparePreviewExport(reopened, runtime);
                assertEquals(42, new JsonReader().parse(file).get("extra").getInt("kept"));
                assertEquals("unchanged", sentinel.readString());
                checkFields(file, mask);
            }
            RuntimeExport.exportRuntime(reopened, studio, output);
            checkFields(file, mask);
            var exported = RuntimeProjectIO.loadProject(runtime);
            assertEquals(cfg.sceneAtlasMinFilter, exported.sceneAtlasMinFilter);
            assertEquals(cfg.sceneAtlasMagFilter, exported.sceneAtlasMagFilter);
            assertEquals(cfg.hudAtlasMinFilter, exported.hudAtlasMinFilter);
            assertEquals(cfg.hudAtlasMagFilter, exported.hudAtlasMagFilter);
            file.writeString("{\"extra\":{\"kept\":42}," + file.readString().substring(1), false);
            sentinel.writeString("unchanged", false);
        }

        // Even when all effective values already match, remove both provisional keys atomically.
        file.writeString("{\"sceneAtlasFilter\":\"Nearest\",\"hudAtlasFilter\":\"Nearest\","
                + file.readString().substring(1), false);
        PreviewLauncher.preparePreviewExport(cfg, runtime);
        checkFields(file, 14);
        assertEquals(42, new JsonReader().parse(file).get("extra").getInt("kept"));
        var path = file.file().toPath();
        Files.setLastModifiedTime(path, FileTime.fromMillis(100000));
        PreviewLauncher.preparePreviewExport(cfg, runtime);
        assertEquals(100000L, Files.getLastModifiedTime(path).toMillis());

        byte[] before = file.readBytes();
        FileHandle copy = new FileHandle(folder.newFolder("foreign")).child(RuntimeExport.RUNTIME_DIR_NAME);
        runtime.copyTo(copy.parent());
        assertThrows(IOException.class, () -> PreviewLauncher.preparePreviewExport(cfg, copy));
        cfg.hudAtlasMagFilter = AtlasFilter.Nearest;
        assertThrows(IOException.class, () -> PreviewLauncher.preparePreviewExport(cfg, copy));
        assertArrayEquals(before, copy.child("project.json").readBytes());

        cfg.projectFileName = "another-project";
        assertThrows(IOException.class, () -> PreviewLauncher.preparePreviewExport(cfg, runtime));
        assertArrayEquals(before, file.readBytes());
        assertFalse(runtime.child("project.json.bak").exists());
    }

    private static AtlasFilter value(int mask, int bit) {
        return (mask & bit) == 0 ? AtlasFilter.Linear : AtlasFilter.Nearest;
    }

    private static void checkFields(FileHandle file, int mask) {
        var root = new JsonReader().parse(file);
        assertFalse(root.has("sceneAtlasFilter"));
        assertFalse(root.has("hudAtlasFilter"));
        String[] keys = {"sceneAtlasMinFilter", "sceneAtlasMagFilter", "hudAtlasMinFilter", "hudAtlasMagFilter"};
        int previous = -1;
        String json = file.readString("UTF-8");
        for (int i = 0; i < keys.length; i++) {
            assertEquals(value(mask, 8 >> i).name(), root.getString(keys[i]));
            int index = json.indexOf(keys[i]);
            assertTrue(keys[i], index > previous);
            previous = index;
        }
    }
}
