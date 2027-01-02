package games.pixscape.studio.configuration;

import org.junit.Rule;
import org.junit.rules.TemporaryFolder;
import org.junit.Test;

import java.nio.file.Path;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertEquals;

public class RuntimeExportPathsTest {

    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void missingDeliveryWithRecoveryBackupCannotBeReplaced() throws Exception {
        ProjectConfig cfg = new ProjectConfig();
        cfg.projectDirectoryPath = temporary.newFolder("studio").getAbsolutePath();
        cfg.exportRootPathDir = temporary.newFolder("delivery").getAbsolutePath();
        Path root = RuntimeExportPaths.runtimeRootPath(cfg);
        RuntimeExportPaths.requireDedicatedDestination(cfg, root);
        java.nio.file.Files.createDirectory(root.resolveSibling(".backup-" + root.getFileName() + "-recovery"));
        assertThrows(IllegalArgumentException.class, () -> RuntimeExportPaths.requireDedicatedDestination(cfg, root));
    }

    @Test
    public void userRootPathKeepsConfiguredParentExportRoot() {
        Path exportRoot = Path.of("build", "tmp", "export-root");

        assertEquals(exportRoot, RuntimeExportPaths.userRootPath(exportRoot));
    }

    @Test
    public void userRootPathAcceptsConfiguredRuntimeProjectDir() {
        Path exportRoot = Path.of("build", "tmp", "export-root");
        Path runtimeRoot = exportRoot.resolve(RuntimeExport.RUNTIME_DIR_NAME);

        assertEquals(exportRoot, RuntimeExportPaths.userRootPath(runtimeRoot));
    }

    @Test
    public void runtimeRootPathUsesCanonicalUserRoot() {
        ProjectConfig cfg = new ProjectConfig();
        Path exportRoot = Path.of("build", "tmp", "export-root");
        cfg.exportRootPathDir = exportRoot.resolve(RuntimeExport.RUNTIME_DIR_NAME).toString();

        assertEquals(exportRoot.resolve(RuntimeExport.RUNTIME_DIR_NAME), RuntimeExportPaths.runtimeRootPath(cfg));
    }
}
