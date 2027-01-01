package games.pixscape.studio.configuration;

import com.badlogic.gdx.files.FileHandle;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class RuntimeExportPathsTest {

    @Test
    public void exportRefusesOverlapAndAnUnidentifiedOccupiedDirectory() throws Exception {
        Path root = Files.createTempDirectory("export-validation").toRealPath();
        ProjectConfig cfg = new ProjectConfig();
        cfg.projectFileName = "demo";
        FileHandle author = new FileHandle(Files.createDirectory(root.resolve("author")).toFile());
        cfg.exportRootPathDir = root.resolve("author/export/../pixscape-project").toString();
        assertThrows(IllegalStateException.class, () -> RuntimeExportPaths.requireSafeDestination(cfg, author));
        Path target = root.resolve(RuntimeExport.RUNTIME_DIR_NAME);
        cfg.exportRootPathDir = target.toString();
        RuntimeExportPaths.requireSafeDestination(cfg, author);
        Files.createDirectory(target);
        Path unrelated = Files.writeString(target.resolve("keep.txt"), "untouched");
        assertThrows(IllegalStateException.class, () -> RuntimeExportPaths.requireSafeDestination(cfg, author));
        assertEquals("untouched", Files.readString(unrelated));
        var project = target.resolve(RuntimeExport.PROJECT_JSON);
        var manifest = new com.badlogic.gdx.utils.JsonValue(com.badlogic.gdx.utils.JsonValue.ValueType.object);
        manifest.addChild("projectKind", new com.badlogic.gdx.utils.JsonValue(RuntimeExport.RUNTIME_PROJECT_KIND));
        manifest.addChild("projectFileName", new com.badlogic.gdx.utils.JsonValue(cfg.projectFileName));
        manifest.addChild("runtimeRootDir", new com.badlogic.gdx.utils.JsonValue(target.toString()));
        Files.writeString(project, manifest.toJson(com.badlogic.gdx.utils.JsonWriter.OutputType.json));
        var confirmation = RuntimeExportPaths.requireSafeDestination(cfg, author);
        assertEquals(target, confirmation.folder());
        assertEquals(confirmation, RuntimeExportPaths.requireSafeDestination(cfg, author));
        Files.writeString(project, Files.readString(project) + "\n");
        org.junit.Assert.assertNotEquals(confirmation, RuntimeExportPaths.requireSafeDestination(cfg, author));
        FileHandle nested = new FileHandle(Files.createDirectory(target.resolve("studio")).toFile());
        assertThrows(IllegalStateException.class, () -> RuntimeExportPaths.requireSafeDestination(cfg, nested));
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
