package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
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
            boolean verified;
            boolean complete;

            @Override
            public void create() {
                try {
                    check = new StudioForwardDropGlCheck();
                    file = check.prepareProjectOpeningFixture();
                    open();
                } catch (Throwable ex) {
                    failAndExit(ex);
                }
            }

            private void open() {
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
                    if (!verified && check.application().getEditorDocumentManager().activeDocument() != null) {
                        check.verifyOpenedScenePixels();
                        verified = true;
                    }
                    if (complete) {
                        assertTrue(verified);
                        if (++pass == 2) {
                            Gdx.app.exit();
                        } else {
                            ProjectConfig.getInstance().getCurrentSceneMeta().forwardLighting = false;
                            ProjectConfig.ProjectIO.saveProject(ProjectConfig.getInstance(), file);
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
