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
    @Test
    public void previewSaveDoesNotTurnInternalFailuresIntoUserErrors() {
        var failure = new IllegalStateException("broken invariant");
        assertSame(failure, assertThrows(IllegalStateException.class,
                () -> PreviewLaunchSupport.saveFailureMessage(failure)));
    }

    @Test
    public void nestedIoOutsidePublicationRemainsAnInternalFailure() {
        var io = new java.nio.file.AccessDeniedException("unrelated");
        for (Throwable cause : List.of(io, new IllegalStateException(io))) {
            var failure = new IllegalStateException("broken invariant", cause);
            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> PreviewLaunchSupport.saveFailureMessage(failure)));
        }
    }

    public static void checkReplacementFailure(Throwable failure) {
        String message = PreviewLaunchSupport.saveFailureMessage(failure);
        assertTrue(message, message.startsWith("Project and scene saved. Runtime export could not be replaced: "));
    }

    @Test
    public void previewShowsCancellationWithoutClaimingAWriteFailed() {
        var failure = new java.util.concurrent.CancellationException("Save cancelled: the project changed.");
        assertEquals(failure.getMessage(), PreviewLaunchSupport.saveFailureMessage(failure));
    }

    public static void checkSaveFailure(Throwable failure, boolean exportFailure) {
        String message = PreviewLaunchSupport.saveFailureMessage(failure);
        assertTrue(message, message.startsWith(exportFailure
                ? "Project and scene saved. Runtime export failed: " : "Save before preview failed: "));
        assertNotNull(failure.getCause());
        assertTrue(message, message.contains(failure.getMessage()));
    }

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
                        cfg, () -> fail("Player started"), null, null, null, true, target, false, null));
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
    public void launchKeepingEditorAlive_previewLaunchOperationalFailure_returnsFalseWithPopupAndNoFalseSuccess() {
        final int[] saveCalls = {0};
        final int[] launchCalls = {0};
        final int[] popupCalls = {0};
        final int[] loggerCalls = {0};
        final String[] popupMessage = {null};

        boolean success = PreviewLaunchSupport.launchKeepingEditorAlive(
                true,
                () -> saveCalls[0]++,
                () -> {
                    launchCalls[0]++;
                    throw new RuntimeException("Preview window creation failed");
                },
                (message, ex) -> loggerCalls[0]++,
                message -> {
                    popupCalls[0]++;
                    popupMessage[0] = message;
                }
        );

        assertFalse(success);
        assertEquals(1, saveCalls[0]);
        assertEquals(1, launchCalls[0]);
        assertEquals(1, popupCalls[0]);
        assertEquals(1, loggerCalls[0]);
        assertEquals("Preview window creation failed", popupMessage[0]);
    }

    @Test
    public void launchKeepingEditorAlive_saveOperationalFailure_keepsEditorAliveAndDoesNotLaunchPreview() {
        final int[] launchCalls = {0};
        final int[] popupCalls = {0};

        boolean success = PreviewLaunchSupport.launchKeepingEditorAlive(
                true,
                () -> {
                    throw new RuntimeException("Project save failed");
                },
                () -> launchCalls[0]++,
                (message, ex) -> {
                },
                message -> popupCalls[0]++
        );

        assertFalse(success);
        assertEquals(0, launchCalls[0]);
        assertEquals(1, popupCalls[0]);
    }

    @Test
    public void launchKeepingEditorAlive_successPath_runsSaveAndLaunchWithoutPopup() {
        final int[] saveCalls = {0};
        final int[] launchCalls = {0};
        final int[] popupCalls = {0};

        boolean success = PreviewLaunchSupport.launchKeepingEditorAlive(
                true,
                () -> saveCalls[0]++,
                () -> launchCalls[0]++,
                (message, ex) -> fail("logger should not be called"),
                message -> popupCalls[0]++
        );

        assertTrue(success);
        assertEquals(1, saveCalls[0]);
        assertEquals(1, launchCalls[0]);
        assertEquals(0, popupCalls[0]);
    }

    @Test(expected = IllegalStateException.class)
    public void launchKeepingEditorAlive_internalInvariantFailure_isNotConvertedToPopup() {
        final int[] popupCalls = {0};

        try {
            PreviewLaunchSupport.launchKeepingEditorAlive(
                    false,
                    () -> {
                    },
                    () -> {
                        throw new IllegalStateException("internal invariant broken");
                    },
                    (message, ex) -> {
                    },
                    message -> popupCalls[0]++
            );
        } finally {
            assertEquals(0, popupCalls[0]);
        }
    }
}
