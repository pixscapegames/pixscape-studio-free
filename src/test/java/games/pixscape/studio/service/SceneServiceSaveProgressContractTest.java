package games.pixscape.studio.service;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SceneServiceSaveProgressContractTest {

    @Test
    public void saveProjectAndCurrentSceneWithProgress_declaresExpectedStepMessages() throws Exception {
        String source = readSceneServiceSource();
        String methodBody = methodBody(source, "public void saveProjectAndCurrentSceneWithProgress(");

        assertTrue(methodBody.contains("\"Preparing save...\""));
        assertTrue(methodBody.contains("\"Saving project file...\""));
        assertTrue(methodBody.contains("\"Checking atlas inputs...\""));
        assertTrue(methodBody.contains("\"Rebuilding tiled sparse data...\""));
        assertTrue(methodBody.contains("\"Saving scene...\""));
        assertTrue(methodBody.contains("\"Saving tiled animations...\""));
        assertTrue(methodBody.contains("\"Exporting runtime...\""));
        assertTrue(methodBody.contains("\"Finalizing...\""));
    }

    @Test
    public void saveProjectAndCurrentSceneWithProgress_usesRunnerAndSceneGuard() throws Exception {
        String source = readSceneServiceSource();
        String methodBody = methodBody(source, "public void saveProjectAndCurrentSceneWithProgress(");

        assertTrue(methodBody.contains("runSaveSteps(uiStage, steps,"));
        assertTrue(methodBody.contains("if (!plan.hasSceneToSave())"));
        assertTrue(methodBody(source, "static void runSaveSteps(").contains("new SaveProgressRunner(uiStage).run(steps, onSuccess, onError)"));
    }

    @Test
    public void tabCloseAndExitShareDocumentSaveProgressAndKeepDocumentPersistence() throws Exception {
        String source = readSceneServiceSource();
        assertTrue(methodBody(source, "public void saveSceneDocumentWithProgress(").contains("saveSceneDocumentsWithProgress(app.getUiStage(), List.of(document), onSuccess, onError)"));
        assertTrue(methodBody(source, "public void saveAllDirtyScenesWithProgress(").contains("saveSceneDocumentsWithProgress(uiStage, dirty, onSuccess, onError)"));
        String batch = methodBody(source, "private void saveSceneDocumentsWithProgress(");
        assertTrue(batch.contains("saveSceneDocument(document,"));
        assertTrue(methodBody(source, "private void saveSceneDocument(").contains("maybeRepackAtlasAsync("));
        assertTrue(batch.contains("runSaveSteps(uiStage, steps,"));
        assertTrue(batch.contains("\"Finalizing...\""));
    }

    @Test
    public void asyncAtlasProgress_propagatesDeferredFailuresToRunner() throws Exception {
        String source = readSceneServiceSource();
        String saveBody = methodBody(source, "public void saveProjectAndCurrentSceneWithProgress(");
        String waitBody = methodBody(source, "private void waitForAsyncPackCompletion(");

        assertTrue(saveBody.contains("maybeRepackAtlasAsync(plan, progress, next, fail)"));
        assertTrue(waitBody.contains("catch (Throwable t)"));
        assertTrue(waitBody.contains("onError.accept(t)"));
    }

    @Test
    public void saveProjectAndCurrentSceneWithProgress_requiresRuntimeExportSuccess() throws Exception {
        String source = readSceneServiceSource();
        String methodBody = methodBody(source, "public void saveProjectAndCurrentSceneWithProgress(");
        String fallbackBody = methodBody(source, "private void executePreparedSavePlan(SaveExecutionPlan plan)");

        assertTrue(methodBody.contains("exportRuntime(plan.cfg(), plan.studioDir())"));
        assertFalse(methodBody.contains("exportRuntimeBestEffort(plan.cfg(), plan.studioDir())"));
        assertTrue(fallbackBody.contains("persistAndExport(plan)"));
        assertTrue(methodBody(source, "private void persistAndExport(")
                .contains("exportRuntime(plan.cfg(), plan.studioDir())"));
        assertFalse(fallbackBody.contains("exportRuntimeBestEffort(plan.cfg(), plan.studioDir())"));
    }

    @Test
    public void tmxImportProgress_validatesAndCommitsBeforeCompletion() throws Exception {
        String source = readSceneServiceSource();
        String progress = methodBody(source, "public void importTmxIntoLayerWithProgress(");
        int check = progress.indexOf("0.10f,");
        int insert = progress.indexOf("0.35f,");
        int complete = progress.indexOf("1.00f,");
        assertTrue(check >= 0 && insert > check && complete > insert);
        assertTrue(progress.contains("new SaveProgressRunner("));
        assertTrue(progress.contains("target.validate(app)"));
        assertTrue(progress.contains("importTmxIntoLayer(target, plan, mapName)"));
        assertFalse(progress.contains("saveCurrentSceneOnly("));
        assertFalse(progress.contains("activateImportedTmxScene("));
        String body = methodBody(source, "public void importTmxIntoLayer(");
        assertTrue(body.contains("try (var assets = new TmxProjectAssets("));
        assertTrue(body.indexOf("target.validate(app)") < body.indexOf("assets.publish()"));
        assertTrue(body.indexOf("assets.publish()") < body.indexOf("historyManager().execute("));
        assertTrue(body.indexOf("historyManager().execute(") < body.indexOf("assets.commit()"));
        assertFalse(body.contains("saveCurrentSceneOnly("));
    }

    @Test
    public void internalNewSceneImport_preservesActivationRecovery() throws Exception {
        String body = methodBody(readSceneServiceSource(), "public TmxSceneImportResult importTmxAsNewScene(");
        assertTrue(body.contains("recoverTmxImportActivationFailure("));
        assertTrue(body.contains("restorePreviousSceneAfterTmxActivationFailure("));
        assertFalse(body.contains("requiresSaveBeforeLeavingCurrentScene()"));
        assertFalse(body.contains("saveCurrentSceneOnly("));
    }

    private static String readSceneServiceSource() throws Exception {
        Path sceneServicePath = Path.of("src/main/java/games/pixscape/studio/service/SceneService.java");
        return Files.readString(sceneServicePath, StandardCharsets.UTF_8);
    }

    private static String methodBody(String source, String signaturePrefix) {
        int signatureIndex = source.indexOf(signaturePrefix);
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
