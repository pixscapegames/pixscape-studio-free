package games.pixscape.studio;

import com.badlogic.gdx.Files.FileType;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3WindowConfiguration;
import com.badlogic.gdx.graphics.glutils.HdpiMode;
import games.pixscape.studio.configuration.EditorSettings;
import games.pixscape.studio.ui.crash.CrashDialog;
import games.pixscape.studio.ui.main.StudioApplicationAdapter;
import org.lwjgl.glfw.GLFW;

import static com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration.GLEmulation.GL32;

public class PixscapeStudioApplication {
    public static final int EDITOR_WIDTH = 1200;
    public static final int EDITOR_HEIGHT = 800;
    public static String STUDIO_TITLE = "Pixscape 2D Game Studio";
    public static final String ICON_48 = "icons/png/pixscape-48.png";

    public static void configureWindowIcons(Lwjgl3WindowConfiguration configuration) {
        configuration.setWindowIcon(FileType.Classpath,
                "icons/png/pixscape-16.png", "icons/png/pixscape-20.png",
                "icons/png/pixscape-24.png", "icons/png/pixscape-32.png",
                "icons/png/pixscape-40.png", ICON_48,
                "icons/png/pixscape-64.png", "icons/png/pixscape-96.png",
                "icons/png/pixscape-128.png", "icons/pixscape_icon.png");
    }

    public static void main(String[] args) {
        games.pixscape.studio.service.StartupDiagnostics.mark("main-entry");
        try (var timing = games.pixscape.studio.service.StartupDiagnostics.measure("StartupHelper/natives")) {
            if (StartupHelper.startNewJvmIfRequired()) return;
        }

        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            CrashDialog.show("Unhandled exception in thread: " + thread.getName(), throwable);
        });

        try {
            EditorSettings.load();
            createApplication();
        } catch (Throwable t) {
            CrashDialog.show("Pixscape Studio crashed", t);
        }
    }

    private static void createApplication() {
        // libGDX 1.14.2 skips window icons on native Wayland. Use XWayland for the portable AppImage.
        String display = System.getenv("DISPLAY");
        if (System.getenv("APPIMAGE") != null && "wayland".equals(System.getenv("XDG_SESSION_TYPE"))
                && display != null && !display.isBlank()) {
            GLFW.glfwInitHint(GLFW.GLFW_PLATFORM, GLFW.GLFW_PLATFORM_X11);
        }
        games.pixscape.studio.service.StartupDiagnostics.mark("LWJGL-start");
        new DiagnosticApplication(new StudioApplicationAdapter(), getDefaultConfiguration());
    }

    public static final class DiagnosticApplication extends Lwjgl3Application {
        public DiagnosticApplication(com.badlogic.gdx.ApplicationListener listener, Lwjgl3ApplicationConfiguration configuration) {
            super(listener, configuration);
        }

        @Override
        public com.badlogic.gdx.backends.lwjgl3.audio.Lwjgl3Audio createAudio(Lwjgl3ApplicationConfiguration configuration) {
            try (var timing = games.pixscape.studio.service.StartupDiagnostics.measure("audio")) {
                return super.createAudio(configuration);
            }
        }
    }

    private static Lwjgl3ApplicationConfiguration getDefaultConfiguration() {
        Lwjgl3ApplicationConfiguration configuration = new Lwjgl3ApplicationConfiguration();
        boolean deferShow = System.getProperty("os.name").startsWith("Windows");
        if (deferShow) {
            configuration.setInitialVisible(false);
        }
        configuration.setWindowListener(new com.badlogic.gdx.backends.lwjgl3.Lwjgl3WindowAdapter() {
            @Override
            public void created(com.badlogic.gdx.backends.lwjgl3.Lwjgl3Window window) {
                games.pixscape.studio.service.StartupDiagnostics.mark("window-created/GL-ready");
                if (deferShow) {
                    // Let the first frame finish so Windows can query the icon as soon as the taskbar button appears.
                    Gdx.app.postRunnable(() -> window.setVisible(true));
                }
            }
        });
        configuration.setTitle(STUDIO_TITLE);
        configureWindowIcons(configuration);
        configuration.setWindowedMode(EDITOR_WIDTH, EDITOR_HEIGHT);
        configuration.setHdpiMode(HdpiMode.Logical);
        configuration.setOpenGLEmulation(GL32, 3, 2);
        configuration.useVsync(true);

        configuration.setBackBufferConfig(
                8, 8, 8, 8,
                24, 8,
                EditorSettings.get().msaaSamples
        );

        return configuration;
    }
}
