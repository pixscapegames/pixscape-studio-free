package games.pixscape.studio.service;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.utils.GdxNativesLoader;
import games.pixscape.runtime.configuration.AtlasFilter;
import games.pixscape.studio.configuration.ProjectConfig;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.Set;

import static org.junit.Assert.*;

public class StandaloneTextureCacheTest {
    @Test
    public void imageAliasesLoadOnceReloadInPlaceAndDisposeOnceWithoutGlContext() throws Exception {
        GdxNativesLoader.load();
        ProjectConfig previous = ProjectConfig.getInstance();
        GL20 previousGl = Gdx.gl;
        GL20 previousGl20 = Gdx.gl20;
        var previousFiles = Gdx.files;
        var previousGraphics = Gdx.graphics;
        int[] generated = {0};
        int[] uploads = {0};
        int[] disposed = {0};
        FileHandle root = new FileHandle(Files.createTempDirectory("standalone-cache-").toFile());
        try {
            StandaloneTextureCache.clear(false);
            ProjectConfig config = new ProjectConfig();
            config.projectDirectoryPath = root.path();
            config.projectFileName = "test.pixscape";
            ProjectConfig.setInstance(config);
            Gdx.files = new com.badlogic.gdx.backends.headless.HeadlessFiles();
            Gdx.graphics = new com.badlogic.gdx.backends.headless.mock.graphics.MockGraphics();
            Gdx.gl = Gdx.gl20 = (GL20) Proxy.newProxyInstance(GL20.class.getClassLoader(),
                    new Class<?>[]{GL20.class}, (proxy, method, args) -> {
                        if (method.getName().equals("glGenTexture")) {
                            return ++generated[0];
                        }
                        if (method.getName().equals("glTexImage2D")) {
                            uploads[0]++;
                        }
                        if (method.getName().equals("glDeleteTexture")) {
                            disposed[0]++;
                        }
                        if (method.getReturnType() == int.class) {
                            return 0;
                        }
                        if (method.getReturnType() == boolean.class) {
                            return false;
                        }
                        return null;
                    });
            FileHandle file = root.child("orig/images/hero__a7.png");
            file.parent().mkdirs();
            Pixmap pixels = new Pixmap(4, 8, Pixmap.Format.RGBA8888);
            try {
                PixmapIO.writePNG(file, pixels);
            } finally {
                pixels.dispose();
            }
            var first = StandaloneTextureCache.get("hero__a7.png");
            assertEquals(com.badlogic.gdx.graphics.Texture.TextureFilter.Linear, first.getMinFilter());
            config.sceneAtlasMinFilter = AtlasFilter.Nearest;
            StandaloneTextureCache.applySceneFilter(config.sceneFilters());
            assertEquals(com.badlogic.gdx.graphics.Texture.TextureFilter.Nearest, first.getMinFilter());
            assertEquals(com.badlogic.gdx.graphics.Texture.TextureFilter.Linear, first.getMagFilter());
            for (int repeat = 0; repeat < 20; repeat++) {
                assertSame(first, StandaloneTextureCache.getOrLoadProjectRelative("orig/images/hero__a7.png"));
                assertSame(first, StandaloneTextureCache.get("hero__a7.png"));
            }
            assertEquals(1, generated[0]);
            assertEquals(1, uploads[0]);
            assertEquals(1, StandaloneTextureCache.all().size);
            StandaloneTextureCache.reloadProjectRelative(Set.of("orig/images/hero__a7.png"));
            assertSame(first, StandaloneTextureCache.get("hero__a7.png"));
            assertEquals(1, generated[0]);
            assertEquals(2, uploads[0]);
            assertEquals(com.badlogic.gdx.graphics.Texture.TextureFilter.Linear, first.getMagFilter());
            StandaloneTextureCache.clear(true);
            assertEquals(1, disposed[0]);
        } finally {
            StandaloneTextureCache.clear(true);
            Gdx.gl = previousGl;
            Gdx.gl20 = previousGl20;
            Gdx.files = previousFiles;
            Gdx.graphics = previousGraphics;
            ProjectConfig.setInstance(previous);
            root.deleteDirectory();
        }
    }
}
