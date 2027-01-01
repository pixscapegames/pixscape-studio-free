package games.pixscape.studio.service;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RegressionContracts013Test {

    @Test
    public void projectChanges_keepTheIntegratedBestEffortExport() throws Exception {
        String source = read("src/main/java/games/pixscape/studio/service/SceneService.java");
        String body = methodBody(source, "private void saveForProjectChange()");
        String saveAs = methodBody(source, "public void saveProjectAs(");
        assertFalse(saveAs.contains("saveForProjectChange("));
        assertFalse(saveAs.contains("exportRuntime"));
        assertFalse(saveAs.contains("packSceneAtlas("));
        assertOrdered(saveAs, "ProjectRenameService.copyProjectDirectory(", "ProjectRenameService.renameProjectFile(",
                "ProjectConfig.ProjectIO.saveProject(", "openProjectStrict(");

        assertOrdered(body,
                "prepareSaveExecutionPlan()",
                "saveProjectFile(plan.cfg())",
                "maybeRepackAtlas(plan)",
                "rebuildPlannedScene(plan)",
                "savePlannedScene(plan)",
                "saveTileAnimations(plan)",
                "exportRuntimeBestEffort(",
                "finishSaveWithScene("
        );
    }

    @Test
    public void sceneAtlasInput_sync_cleansUnusedInput_andKeepsWhitePixel() throws Exception {
        String source = read("src/main/java/games/pixscape/studio/service/atlas/SceneAtlasInputService.java");
        String body = methodBody(source,
                "public AtlasInputSyncResult syncSceneAtlasInput(ProjectConfig cfg, String sceneTag, FileHandle projectDir,");

        assertTrue(body.contains("syncSceneAtlasInput(cfg, sceneTag, projectDir, requiredProjectRelativePaths, assetDb, null)"));
        String reconciliation = methodBody(source, "InputRequest pending) {");
        assertTrue(reconciliation.contains("AtlasInputFileSync.sync("));
        String shared = read("src/main/java/games/pixscape/studio/service/atlas/AtlasInputFileSync.java");
        assertTrue(shared.contains("ensureInternalWhitePixel(inputDir);"));
        assertTrue(shared.contains("cleanupUnusedInputFiles(inputDir, requiredFileNames(required))"));
    }

    @Test
    public void atlasOperationsLogSummariesInsteadOfEveryInputOrAlias() throws Exception {
        String inputSource = read("src/main/java/games/pixscape/studio/service/atlas/SceneAtlasInputService.java");
        String loaderSource = read("src/main/java/games/pixscape/studio/service/atlas/SceneAtlasLoaderService.java");
        String packingSource = read("src/main/java/games/pixscape/studio/service/atlas/AtlasPackingService.java");

        assertTrue(inputSource.contains("\"Atlas input synced: scene=\""));
        assertFalse(inputSource.contains("\"Copied atlas input: \""));
        assertFalse(inputSource.contains("\"Deleted unused atlas input file: \""));
        assertFalse(inputSource.contains("\"Copied animation frame to atlas input: \""));
        assertTrue(loaderSource.contains("AtlasPackingService.packScene"));
        assertTrue(packingSource.contains("settings.silent = true;"));
        assertTrue(loaderSource.contains("\"Scene atlas packed: scene=\""));
    }

    @Test
    public void sceneAtlasInput_cleanup_onlyRemovesUnreferencedAssets() throws Exception {
        String source = read("src/main/java/games/pixscape/studio/service/atlas/SceneAtlasInputService.java");
        String collectBody = methodBody(source, "public Set<String> collectRequiredAtlasInputPathsForScene(");

        assertOrdered(collectBody,
                "Aspect.all(AssetRefComponent.class)",
                "Aspect.all(AnimationComponent.class)",
                "collectTiledReferences(world, dependencies)",
                "dependencies.availability(scene.runtimeAvailability)",
                "addRuntimeAvailabilitySourcePaths(cfg, world, scene, assetDb, required)",
                "addParticleImageSourcePaths(cfg, world, required)"
        );
    }

    @Test
    public void sceneAtlasInput_cleanup_isIdempotent_andFileNameBased() throws Exception {
        String source = read("src/main/java/games/pixscape/studio/service/atlas/AtlasInputFileSync.java");
        String methodBody = methodBody(source, "private static Set<String> requiredFileNames(");
        String cleanupBody = methodBody(source, "private static int cleanupUnusedInputFiles(");

        assertTrue(methodBody.contains("fileName(path)"));
        assertTrue(cleanupBody.contains("!requiredNames.contains(child.name())"));
    }

    @Test
    public void sceneAtlasInput_cleanup_keepsAnimationAndTiledAssetsByLiveSceneReferences() throws Exception {
        String source = read("src/main/java/games/pixscape/studio/service/atlas/SceneAtlasInputService.java");
        String tiledBody = methodBody(source, "private void collectTiledReferences(");

        assertTrue(tiledBody.contains("dependencies.entityAnimation("));
        assertTrue(tiledBody.contains("dependencies.cell(chunk.get(lx, ly))"));
        assertTrue(tiledBody.contains("dependencies.cell(tiled.tileAssetIds.get(j))"));
    }

    @Test
    public void sceneAtlasInput_cleanup_ignoresPhysicsOnlyData() throws Exception {
        String source = read("src/main/java/games/pixscape/studio/service/atlas/SceneAtlasInputService.java");
        String collectBody = methodBody(source, "public Set<String> collectRequiredAtlasInputPathsForScene(");

        assertFalse(collectBody.contains("Physics"));
        assertFalse(collectBody.contains("Joint"));
    }

    @Test
    public void maybeRepackAtlas_syncsInput_delegatesAtomicPublication_andReloads() throws Exception {
        String source = read("src/main/java/games/pixscape/studio/service/SceneService.java");
        String body = methodBody(source, "private void maybeRepackAtlas(SaveExecutionPlan plan)");

        assertOrdered(body,
                "syncSceneAtlasInputForSave(plan)",
                "shouldSkipSaveAtlasRepack(plan, syncResult)",
                "SceneAtlasLoaderService.packSceneAtlas",
                "SceneAtlasLoaderService.loadSceneAtlas",
                "atlasStudioService.clearRepackRequired"
        );

        String loader = read("src/main/java/games/pixscape/studio/service/atlas/SceneAtlasLoaderService.java");
        String pack = methodBody(loader, "public static void packSceneAtlas(");
        assertTrue(pack.contains("AtlasStudioService.repackImportedScenes("));
        String atomicPublication = read("src/main/java/games/pixscape/studio/service/atlas/AtlasStudioService.java");
        String publication = methodBody(atomicPublication,
                "static void repackImportedScenes(ProjectConfig cfg, FileHandle project, java.util.Set<String> tags,");
        assertOrdered(publication,
                "packer.pack(cfg, tag, project, output)",
                "ProjectFileCleanupService.deleteSceneAtlasFiles(project, tag)",
                "file.copyTo(atlasRoot.child(file.name()))");
    }

    @Test
    public void runtimeExport_rebuildsAndDoesNotExportStudioAnimationSources() throws Exception {
        String source = read("src/main/java/games/pixscape/studio/configuration/RuntimeExport.java");
        String entry = methodBody(source, "public static synchronized RuntimeConfig exportRuntime(");
        assertOrdered(entry, "new SceneHudRuntimeExport().prepare(", "AtomicDirectoryPublication.createCandidate(",
                "exportPrepared(", "AtomicDirectoryPublication.publish(");
        assertFalse("Previous export must survive HUD preparation failure.", entry.contains("deleteDirectory()"));
        String body = methodBody(source, "private static RuntimeConfig exportPrepared(");

        assertTrue(body.contains("copySceneAtlases("));
        assertTrue(body.contains("StudioFs.DIR_ORIG_EFFECTS"));
        assertTrue(body.contains("StudioFs.DIR_ORIG_SHADERS"));
        assertTrue(body.contains("StudioFs.DIR_ORIG_AUDIO"));

        assertFalse("Runtime export must not copy Studio animation source frames.",
                body.contains("StudioFs.DIR_ORIG_ANIMATIONS"));
    }

    @Test
    public void asyncCoordinator_latestWins_andObsoleteOrInterruptedNeverApply() throws Exception {
        String source = read("src/main/java/games/pixscape/studio/service/atlas/AsyncAtlasRepackCoordinator.java");

        String requestBody = methodBody(source, "public synchronized long requestAsyncPack(");
        assertOrdered(requestBody, "long generation = requestedGeneration + 1;",
                "packRunner.capture(targetKey, generation)", "requestedGeneration = generation;");
        assertTrue(requestBody.contains("cancelRunning(\"newer request\")"));

        String launchBody = methodBody(source, "private void launchAsyncPack()");
        assertTrue(launchBody.contains("if (Thread.currentThread().isInterrupted())"));
        assertTrue(launchBody.contains("if (disposed || generation != requestedGeneration)"));
    }

    private static void assertOrdered(String text, String... markers) {
        int previous = -1;
        for (String marker : markers) {
            int current = text.indexOf(marker);
            assertTrue("Missing marker: " + marker, current >= 0);
            assertTrue("Marker order invalid for: " + marker, current > previous);
            previous = current;
        }
    }

    private static String read(String rel) throws Exception {
        return Files.readString(Path.of(rel), StandardCharsets.UTF_8);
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
