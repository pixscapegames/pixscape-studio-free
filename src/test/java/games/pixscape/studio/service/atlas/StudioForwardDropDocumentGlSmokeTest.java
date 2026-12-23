package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration;
import org.junit.Test;

public class StudioForwardDropDocumentGlSmokeTest {
    protected String lifecycle() {
        return null;
    }
    protected String route() {
        return "GO";
    }
    protected boolean save() {
        return true;
    }
    protected boolean earlyReturn() {
        return false;
    }

    @Test
    public void firstFrameAfterDocumentSwitch() {
        run(route(), save(), earlyReturn(), lifecycle());
    }

    private static void run(String route, boolean save, boolean earlyReturn, String lifecycle) {
        Throwable[] failure = {null};
        var config = new Lwjgl3ApplicationConfiguration();
        config.setInitialVisible(false);
        config.setWindowedMode(960, 640);
        config.disableAudio(true);
        config.setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL30, 3, 3);
        new Lwjgl3Application(new ApplicationAdapter() {
            StudioForwardDropGlCheck check;

            @Override
            public void create() {
                try {
                    System.out.println("Atlas regression GL: "
                            + Gdx.gl.glGetString(com.badlogic.gdx.graphics.GL20.GL_RENDERER)
                            + " / " + Gdx.gl.glGetString(com.badlogic.gdx.graphics.GL20.GL_VERSION));
                    check = new StudioForwardDropGlCheck();
                    if (lifecycle != null) {
                        check.publicationLifecycle(lifecycle);
                    } else {
                        check.documentSwitch(route, save, earlyReturn);
                    }
                } catch (Throwable error) {
                    failure[0] = error;
                } finally {
                    Gdx.app.exit();
                }
            }

            @Override
            public void dispose() {
                try {
                    if (check != null) {
                        check.close();
                    }
                } catch (Throwable error) {
                    if (failure[0] == null) {
                        failure[0] = error;
                    } else {
                        failure[0].addSuppressed(error);
                    }
                }
            }
        }, config);
        if (failure[0] != null) {
            throw new AssertionError("Atlas document isolation: " + route, failure[0]);
        }
    }
}
