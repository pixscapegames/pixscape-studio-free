package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import games.pixscape.studio.StartupHelper;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.configuration.EditorSettings;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.service.StartupDiagnostics;

/** Independent JVM benchmark. Always pass a disposable fixture/home directory, never a user's home. */
public final class StudioStartupBenchmark {
    public static void main(String[] args) {
        if (args.length < 2) {
            throw new IllegalArgumentException("Expected isolated root and page count (or an existing copied project file).");
        }
        System.setProperty("user.home", new java.io.File(args[0], "home").getAbsolutePath());
        System.setProperty(StartupDiagnostics.PROPERTY, "true");
        StartupDiagnostics.mark("main-entry");
        try (var timing = StartupDiagnostics.measure("StartupHelper/natives")) {
            StartupHelper.startNewJvmIfRequired();
        }
        FileHandle root = new FileHandle(args[0]);
        FileHandle project = root.child("fixture/project.json");
        int pages = Integer.parseInt(args[1]);
        boolean generate = args.length > 2 && "generate".equals(args[2]);
        EditorSettings.load();
        EditorSettings.get().lastProjectPath = !generate && pages >= 0 ? project.path() : null;
        EditorSettings.save();
        var config = new Lwjgl3ApplicationConfiguration();
        config.setTitle("Studio startup benchmark");
        config.setWindowedMode(1200, 800);
        config.setOpenGLEmulation(Lwjgl3ApplicationConfiguration.GLEmulation.GL32, 3, 2);
        config.useVsync(Boolean.getBoolean("pixscape.studio.benchmarkVsync"));
        Throwable[] failure = {null};
        StartupDiagnostics.mark("LWJGL-start");
        new Lwjgl3Application(new StudioApplicationAdapter() {
            int frames;
            int readyFrames;

            @Override
            public void create() {
                try {
                    super.create();
                    System.out.println("BENCH GPU " + Gdx.gl.glGetString(com.badlogic.gdx.graphics.GL20.GL_RENDERER));
                    if (generate) {
                        generate(project, pages);
                        Gdx.app.exit();
                    }
                } catch (Throwable ex) {
                    failure[0] = ex;
                    Gdx.app.exit();
                }
            }

            @Override
            public void render() {
                try {
                    super.render();
                    frames++;
                    if (pages < 0 || (getEditorDocumentManager().activeDocument() != null && !getSceneService().isOpeningProject())) {
                        if (++readyFrames == 8) {
                            StartupDiagnostics.mark("benchmark-complete");
                            System.out.println("BENCH frames " + frames + " heap-used "
                                    + (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()));
                            Gdx.app.exit();
                        }
                    }
                    if (frames > 20000) {
                        throw new AssertionError("Project did not become ready");
                    }
                } catch (Throwable ex) {
                    failure[0] = ex;
                    Gdx.app.exit();
                }
            }
        }, config);
        if (failure[0] != null) {
            throw new AssertionError(failure[0]);
        }
    }

    public static void generate(FileHandle file, int pages) {
        ProjectConfig cfg = new ProjectConfig();
        cfg.projectDirectoryPath = file.parent().path();
        cfg.projectFileName = file.nameWithoutExtension();
        cfg.projectTitle = "Startup " + pages + " pages";
        cfg.exportRootPathDir = file.parent().child("export").path();
        cfg.createSceneMeta("Scene");
        var world = new com.artemis.World(new com.artemis.WorldConfiguration()
                .setSystem(new com.artemis.managers.WorldSerializationManager()));
        int layer = world.create();
        world.getMapper(games.pixscape.runtime.component.LayerComponent.class).create(layer).layerIndex = 0;
        world.getMapper(games.pixscape.studio.component.LayerMetaComponent.class).create(layer).name = "Layer";
        world.process();
        SceneService.saveScene(world, file.parent().child("scenes/scene1.json"), false);
        world.dispose();
        new AssetMetaDatabase().save(file.parent().child("assets.json"));
        ProjectConfig.ProjectIO.saveProject(cfg, file);
        StringBuilder descriptor = new StringBuilder();
        for (int i = 0; i < pages; i++) {
            String page = "scene1-" + i + ".png";
            Pixmap pixels = new Pixmap(2048, 2048, Pixmap.Format.RGBA8888);
            pixels.setColor(0.7f, 0.1f, 0.3f, 1);
            pixels.fill();
            PixmapIO.writePNG(file.parent().child("atlases/" + page), pixels);
            pixels.dispose();
            descriptor.append("\n").append(page).append("\nsize: 2048,2048\nformat: RGBA8888\nfilter: Nearest,Nearest\nrepeat: none\nregion")
                    .append(i).append("\n  rotate: false\n  xy: 0, 0\n  size: 32, 32\n  orig: 32, 32\n  offset: 0, 0\n  index: -1\n");
        }
        if (pages > 0) {
            file.parent().child("atlases/scene1.atlas").writeString(descriptor.toString(), false);
        }
    }
}
