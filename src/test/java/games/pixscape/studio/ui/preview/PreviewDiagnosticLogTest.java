package games.pixscape.studio.ui.preview;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.headless.HeadlessFiles;
import games.pixscape.studio.configuration.ProjectConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class PreviewDiagnosticLogTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private com.badlogic.gdx.Files previousFiles;

    @Before
    public void useHeadlessFiles() {
        previousFiles = Gdx.files;
        Gdx.files = new HeadlessFiles();
    }

    @After
    public void restoreFiles() {
        Gdx.files = previousFiles;
    }

    @Test
    public void createsIndependentDurableParentAndChildLogs() throws Exception {
        Path studio = temp.newFolder("Studio project").toPath();
        Path export = temp.newFolder("Game assets").toPath();
        ProjectConfig cfg = new ProjectConfig();
        cfg.projectDirectoryPath = studio.toString();
        cfg.exportRootPathDir = export.toString();

        PreviewDiagnosticLog logs = PreviewDiagnosticLog.create(cfg, "session-a");
        Path desktop = studio.resolve(".pixscape/preview/desktop");
        assertEquals(desktop.resolve("preview-session-a-parent.log"), logs.parent());
        assertEquals(desktop.resolve("preview-session-a-child.log"), logs.child());
        PreviewDiagnosticLog.append(logs.parent(), "CHILD_STARTED", "pid=42");
        PreviewDiagnosticLog.append(logs.child(), "PROTOCOL_READY", "PIXSCAPE_PREVIEW READY session-a");

        String parent = Files.readString(logs.parent());
        String child = Files.readString(logs.child());
        assertTrue(parent.contains("CHILD_STARTED pid=42"));
        assertFalse(parent.contains("PROTOCOL_READY"));
        assertTrue(child.contains("PROTOCOL_READY"));
        assertFalse(child.contains("CHILD_STARTED"));
        assertFalse(Files.exists(studio.resolve(".pixscape/preview/html")));
        assertFalse(Files.exists(export.resolve(".pixscape")));
    }

    @Test
    public void reportsBlockedDirectoryWithoutFallingBackToExport() throws Exception {
        Path studio = temp.newFolder("Studio project").toPath();
        Path export = temp.newFolder("Game assets").toPath();
        ProjectConfig cfg = new ProjectConfig();
        cfg.projectDirectoryPath = studio.toString();
        cfg.exportRootPathDir = export.toString();
        Files.createFile(studio.resolve(".pixscape"));

        IOException error = assertThrows(IOException.class, () -> PreviewDiagnosticLog.create(cfg, "session-a"));
        assertTrue(error.getMessage().contains(studio.resolve(".pixscape/preview/desktop").toString()));
        assertFalse(Files.exists(export.resolve(".pixscape")));
    }
}
