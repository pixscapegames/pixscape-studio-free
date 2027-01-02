package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
import games.pixscape.runtime.configuration.AtlasFilter;
import games.pixscape.studio.configuration.ProjectConfig;
import org.junit.Test;

import static org.junit.Assert.*;

public class StudioProjectOpeningPixelsGlTest {
    @Test
    public void openedSpritesAnimationTiledParticlesAndNormalsRenderInForwardAndClassic() {
        Throwable[] failure = {null};
        var config = new Lwjgl3ApplicationConfiguration();
        config.setInitialVisible(false);
        config.setWindowedMode(1200, 800);
        config.disableAudio(true);
        config.useVsync(false);
        config.setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL30, 3, 3);
        new Lwjgl3Application(new ApplicationAdapter() {
            StudioForwardDropGlCheck check;
            FileHandle file;
            int pass;
            int frames;
            ProjectConfig previous;
            boolean verified;
            boolean complete;

            @Override
            public void create() {
                try {
                    for (var action : StudioForwardDropGlCheck.CellAction.values()) {
                        check = new StudioForwardDropGlCheck();
                        check.verifyRestoredCell(action);
                        check.close();
                    }
                    check = new StudioForwardDropGlCheck();
                    check.verifyClosedAnimationRemoval();
                    check.close();
                    for (boolean animated : new boolean[]{false, true}) {
                        check = new StudioForwardDropGlCheck();
                        check.verifyObjectRemoval(animated);
                        check.close();
                    }
                    check = new StudioForwardDropGlCheck();
                    check.verifySpriteRemoval();
                    check.close();
                    check = new StudioForwardDropGlCheck();
                    check.verifyMutation(true);
                    check.close();
                    check = new StudioForwardDropGlCheck();
                    check.verifyMutation(false);
                    check.close();
                    check = new StudioForwardDropGlCheck();
                    check.verifyColdEdits();
                    check.close();
                    check = new StudioForwardDropGlCheck();
                    file = check.prepareProjectOpeningFixture();
                    open();
                } catch (Throwable ex) {
                    failAndExit(ex);
                }
            }

            private void open() {
                previous = ProjectConfig.getInstance();
                verified = complete = false;
                check.application().getSceneService().openProjectWithProgress(file, "pixels", () -> complete = true,
                        error -> failAndExit(error.cause()));
            }

            @Override
            public void render() {
                if (failure[0] != null) {
                    return;
                }
                try {
                    check.application().render();
                    assertTrue("Loading completes", ++frames < 20000);
                    if (!verified && previous != ProjectConfig.getInstance()
                            && check.application().getEditorDocumentManager().activeDocument() != null) {
                        assertEquals(pass % 2 == 0 ? AtlasFilter.Linear : AtlasFilter.Nearest,
                                ProjectConfig.getInstance().sceneAtlasMagFilter);
                        check.verifyOpenedScenePixels();
                        var atlas = check.application().getCanvas().getAtlasService();
                        assertEquals(2, atlas.getAtlas("scene1").getTextures().size);
                        assertNotNull("Cold WORLD plan", atlas.inputService().capture(file.parent(), "scene1").accepted());
                        verified = true;
                    }
                    if (complete) {
                        assertTrue(verified);
                        if (++pass == 4) {
                            check.verifyReopenedNormal(file);
                            Gdx.app.exit();
                        } else {
                            ProjectConfig candidate = ProjectConfig.ProjectIO.loadProject(file);
                            candidate.getCurrentSceneMeta().forwardLighting = pass < 2;
                            candidate.sceneAtlasMagFilter = pass % 2 == 0 ? AtlasFilter.Linear : AtlasFilter.Nearest;
                            ProjectConfig.ProjectIO.saveProject(candidate, file);
                            open();
                        }
                    }
                } catch (Throwable ex) {
                    failAndExit(ex);
                }
            }

            private void failAndExit(Throwable ex) {
                failure[0] = ex;
                Gdx.app.exit();
            }

            @Override
            public void dispose() {
                try {
                    if (check != null) {
                        check.close();
                    }
                } catch (Throwable ex) {
                    failure[0] = ex;
                }
            }
        }, config);
        if (failure[0] != null) {
            throw new AssertionError("First opened scene pixels", failure[0]);
        }
    }
}
