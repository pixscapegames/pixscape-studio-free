package games.pixscape.studio.service;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SceneServiceSaveProgressContractTest {

    @Test
    public void authorSaveDoesNotRequireAtlasWorkOrAnExport() throws Exception {
        String source = readSceneServiceSource();
        String async = methodBody(source, "public void saveProjectAndCurrentSceneWithProgress(");
        String sync = methodBody(source, "public void saveProjectAndCurrentScene()");
        String author = methodBody(source, "private void persistAuthor(");
        String scene = methodBody(source, "private void persistSceneDocument(");
        assertTrue(async.contains("runSaveSteps(uiStage, steps,"));
        assertTrue(async.contains("prepareSaveExecutionPlan(false)"));
        assertTrue(async.contains("persistAuthor(plan)"));
        assertTrue(sync.contains("persistAuthor(prepareSaveExecutionPlan(false))"));
        assertTrue(scene.contains("rebuildPlannedScene(plan)"));
        assertTrue(scene.contains("savePlannedScene(plan)"));
        assertTrue(scene.contains("saveTileAnimations(plan)"));
        assertTrue(author.indexOf("persistSceneDocument(plan)") < author.indexOf("ProjectConfig.ProjectIO.saveProject(authorProject"));
        assertTrue(author.indexOf("ProjectConfig.ProjectIO.saveProject(authorProject") < author.indexOf("finishSaveWithScene(plan)"));
        for (String body : new String[]{sync, async, author, scene, methodBody(source, "public void saveSceneDocument(")}) {
            assertFalse(body.contains("Repack"));
            assertFalse(body.contains("atlasStudioService"));
            assertFalse(body.contains("exportRuntime"));
        }
    }

    @Test
    public void tabCloseAndExitShareDocumentSaveProgressAndKeepDocumentPersistence() throws Exception {
        String source = readSceneServiceSource();
        assertTrue(methodBody(source, "public void saveSceneDocumentWithProgress(").contains("saveSceneDocumentsWithProgress(app.getUiStage(), List.of(document), onSuccess, onError)"));
        assertTrue(methodBody(source, "public void saveAllDirtyScenesWithProgress(").contains("saveSceneDocumentsWithProgress(uiStage, dirty, onSuccess, onError)"));
        String batch = methodBody(source, "private void saveSceneDocumentsWithProgress(");
        assertTrue(batch.contains("saveSceneDocument(document)"));
        assertTrue(methodBody(source, "public void saveSceneDocument(").contains("persistAuthor(prepareSaveExecutionPlan(false, document.context()))"));
        assertTrue(batch.contains("runSaveSteps(uiStage, steps,"));
        assertTrue(methodBody(source, "static void runSaveSteps(").contains("new SaveProgressRunner(uiStage).run("));
    }

    @Test
    public void explicitExportPublishesOnlyAfterPersistenceAndPropagatesFailures() throws Exception {
        String source = readSceneServiceSource();
        String start = methodBody(source, "public void saveAndExportWithProgress(");
        assertTrue(start.contains("saveAllWithProgress(stage, () -> exportSavedProject("));
        String export = methodBody(source, "private void exportSavedProject(");
        assertTrue(export.contains("RuntimeExport.Documents.SAVED"));
        assertTrue(export.contains("request.publish("));
        assertTrue(export.contains("RuntimeExportPaths.requireSafeDestination"));
        assertFalse(export.contains("exportRuntimeBestEffort"));
        assertFalse(export.contains("markSaved"));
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
