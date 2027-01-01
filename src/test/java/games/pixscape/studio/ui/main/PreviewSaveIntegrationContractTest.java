package games.pixscape.studio.ui.main;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PreviewSaveIntegrationContractTest {

    @Test
    public void previewUsesAnIndependentWorkspace() throws Exception {
        String source = Files.readString(
                Path.of("src/main/java/games/pixscape/studio/ui/main/BottomMenuBar.java"),
                StandardCharsets.UTF_8
        );

        String prepare = methodBody(source, "private void preparePreview()");
        assertTrue(prepare.contains("workspace.prepare("));
        assertFalse(prepare.contains("saveAndExportWithProgress"));
        assertFalse(source.contains("requiresSaveBeforePreview"));
        assertFalse(source.contains("requireSavedHudDocuments"));
    }

    @Test
    public void topMenuBar_manualSave_routesThroughActiveDocument() throws Exception {
        String source = Files.readString(
                Path.of("src/main/java/games/pixscape/studio/ui/main/TopMenuBar.java"),
                StandardCharsets.UTF_8
        );

        assertTrue(source.contains("onClick(save, () -> runSaveWithProgress(null));"));
        assertTrue(source.contains("file.addItem(saveAndExport);"));
        assertTrue(methodBody(source, "private void saveAndExport(").contains("saveAndExportWithProgress("));
        String runSaveWithProgressBody = methodBody(source, "private void runSaveWithProgress(Runnable onSuccess)");
        assertTrue(runSaveWithProgressBody.contains("app.saveActiveDocumentWithProgress("));

        String application = Files.readString(
                Path.of("src/main/java/games/pixscape/studio/ui/main/StudioApplicationAdapter.java"),
                StandardCharsets.UTF_8
        );
        assertTrue(application.contains("sceneService.saveProjectAndCurrentSceneWithProgress("));
    }

    @Test
    public void quitAggregatesDirtyOpenSceneDocumentsInsteadOfPreviewReadiness() throws Exception {
        String source = Files.readString(
                Path.of("src/main/java/games/pixscape/studio/ui/main/StudioApplicationAdapter.java"),
                StandardCharsets.UTF_8
        );
        String closeBody = methodBody(source, "public boolean closeRequested()");
        String guardBody = methodBody(source, "public void runAfterCurrentSceneSaveDecision(");

        assertTrue(closeBody.contains("runAfterCurrentSceneSaveDecision("));
        assertTrue(closeBody.contains("Gdx.app::exit"));
        assertTrue(guardBody.contains("sceneService.requiresSaveBeforeLeavingAnyScene()"));
        assertTrue(guardBody.contains("this::saveAllWithProgress"));
    }

    private static String methodBody(String source, String signaturePrefix) {
        int signatureIndex = source.lastIndexOf(signaturePrefix);
        if (signatureIndex < 0) throw new AssertionError("Method signature not found: " + signaturePrefix);

        int bodyStart = source.indexOf('{', signatureIndex);
        if (bodyStart < 0) throw new AssertionError("Method body start not found: " + signaturePrefix);

        int depth = 0;
        for (int i = bodyStart; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') depth++;
            if (c == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(bodyStart + 1, i);
                }
            }
        }
        throw new AssertionError("Method body end not found: " + signaturePrefix);
    }
}
