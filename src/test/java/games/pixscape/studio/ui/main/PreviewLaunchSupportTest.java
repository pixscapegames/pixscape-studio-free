package games.pixscape.studio.ui.main;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.runtime.configuration.AtlasFilter;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.RuntimeExport;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.ui.preview.PreviewLauncher;
import games.pixscape.studio.ui.preview.PreviewTarget;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class PreviewLaunchSupportTest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void previewIoFailureIsReportedOnceAndKeepsItsCause() {
        var failure = new java.nio.file.AccessDeniedException("project.json");
        var logged = new ArrayList<Throwable>();
        var messages = new ArrayList<String>();

        PreviewLaunchSupport.reportFailure(failure, (message, cause) -> logged.add(cause), messages::add);

        assertEquals(List.of(failure), logged);
        assertEquals(List.of("project.json"), messages);
    }

    @Test
    public void readOnlyExportStopsBothPlayersBeforeLaunchAndCleansUpTemporaryFile() throws Exception {
        // Windows rejects atomic replacement of a file with the DOS read-only attribute.
        org.junit.Assume.assumeTrue(java.io.File.separatorChar == '\\');
        FileHandle studio = new FileHandle(folder.newFolder("studio"));
        FileHandle output = new FileHandle(folder.newFolder("output"));
        studio.child(StudioFs.DIR_SCENES).child("scene1.json").writeString(
                "{\"metadata\":{\"version\":1},\"componentIdentifiers\":{},\"archetypes\":{},\"entities\":{}}", false);
        new AssetMetaDatabase().save(studio.child(StudioFs.FILE_ASSETS_JSON));
        ProjectConfig cfg = new ProjectConfig();
        cfg.projectFileName = "filters";
        cfg.exportRootPathDir = output.path();
        cfg.createSceneMeta("Main");
        RuntimeExport.exportRuntime(cfg, studio, output);
        var file = output.child(RuntimeExport.RUNTIME_DIR_NAME).child(RuntimeExport.PROJECT_JSON).file().toPath();
        byte[] before = Files.readAllBytes(file);
        cfg.hudAtlasMinFilter = AtlasFilter.Nearest;

        Files.setAttribute(file, "dos:readonly", true);
        try {
            for (PreviewTarget target : PreviewTarget.values()) {
                IOException failure = assertThrows(IOException.class, () -> PreviewLauncher.open(
                        cfg, () -> fail("Player started"), null, null, null, true, target, false));
                assertTrue(failure.getMessage(), failure.getMessage().contains("Cannot update Preview filters"));
                assertTrue(failure.getCause() instanceof IOException);
                assertArrayEquals(before, Files.readAllBytes(file));
                try (var entries = Files.list(file.getParent())) {
                    assertFalse(entries.anyMatch(path -> path.getFileName().toString().startsWith(".project-")));
                }
            }
        } finally {
            Files.setAttribute(file, "dos:readonly", false);
        }
    }


    @Test
    public void unexpectedFailureNeverBecomesAnOperationalDialog() {
        var bug = new NullPointerException("broken invariant");
        assertSame(bug, assertThrows(NullPointerException.class, () -> PreviewLaunchSupport.reportFailure(
                bug, (message, cause) -> fail(message), message -> fail(message))));
    }
}
