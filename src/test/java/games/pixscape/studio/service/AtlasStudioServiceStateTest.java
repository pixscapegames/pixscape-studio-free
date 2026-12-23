package games.pixscape.studio.service;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.headless.HeadlessApplication;
import com.badlogic.gdx.backends.headless.HeadlessApplicationConfiguration;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Texture;
import games.pixscape.runtime.render.TiledRenderState;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;
import games.pixscape.studio.service.asset.VisualResolverTestSupport;
import games.pixscape.studio.service.atlas.AtlasStudioService;
import games.pixscape.studio.system.TiledFallbackSystem;
import games.pixscape.studio.ui.main.WorldCanvas;
import org.junit.BeforeClass;
import org.junit.Before;
import org.junit.After;
import games.pixscape.studio.configuration.ProjectConfig;
import org.junit.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

public class AtlasStudioServiceStateTest {
    private ProjectConfig previous;

    @Before
    public void projectScope() throws Exception {
        previous = ProjectConfig.getInstance();
        ProjectConfig config = new ProjectConfig();
        config.projectDirectoryPath = Files.createTempDirectory("atlas-request-scope").toString();
        ProjectConfig.setInstance(config);
    }

    @After
    public void restoreScope() {
        ProjectConfig.setInstance(previous);
    }

    @BeforeClass
    public static void ensureHeadlessApplication() {
        if (Gdx.app == null) {
            new HeadlessApplication(
                    new ApplicationAdapter() {
                    },
                    new HeadlessApplicationConfiguration()
            );
        }
    }

    @Test
    public void requestAsyncPackRejectsUnownedSceneWithoutQueuingWork() {
        AtlasStudioService service = new AtlasStudioService(null);

        assertThrows(IllegalStateException.class, () -> service.requestAsyncPack("main"));

        assertFalse(service.isPackRequested());
        assertFalse(service.isPackInProgress());
        assertFalse(service.hasAsyncPackQueuedOrRunningFor("main"));
        assertFalse(service.hasAsyncPackQueuedOrRunningFor("other"));
        assertFalse(service.hasAsyncPackQueuedOrRunningFor(null));
        assertFalse(service.isPublicationPending("main"));
        service.disposeAsyncPack();
    }

    @Test
    public void markDirtyAlsoRequiresARealSceneOwner() {
        AtlasStudioService service = new AtlasStudioService(null);

        assertThrows(IllegalStateException.class, () -> service.markDirty("scene-a"));
        assertFalse(service.isPackRequested());
        assertFalse(service.hasAsyncPackQueuedOrRunningFor("scene-a"));
        service.disposeAsyncPack();
    }

    @Test
    public void atlasLoadUnloadAndUnloadAllRequestFallbackValidation()
            throws Exception {
        TiledFallbackSystem fallback = fallbackSystem();
        WorldCanvas canvas = allocate(WorldCanvas.class);
        setField(canvas, "tiledFallbackSystem", fallback);
        AtlasStudioService service = new AtlasStudioService(canvas);

        fallback.setEnabled(false);
        service.unload("main");
        assertTrue(fallback.isEnabled());

        fallback.setEnabled(false);
        service.unloadAll();
        assertTrue(fallback.isEnabled());

        Path emptyAtlas = Files.createTempFile(
                "tiled-fallback-validation",
                ".atlas"
        );
        fallback.setEnabled(false);
        service.load("main", new FileHandle(emptyAtlas.toFile()));
        assertTrue(fallback.isEnabled());
    }

    private static TiledFallbackSystem fallbackSystem() {
        StudioAssetVisualResolver resolver = new StudioAssetVisualResolver(
                new VisualResolverTestSupport.TrackingAtlasService("main"),
                id -> null,
                new StudioAssetVisualResolver.StandaloneAssetAccess() {
                    @Override
                    public Texture resolveTexture(String projectRelativePath) {
                        return null;
                    }

                    @Override
                    public String[] listPngFramePaths(
                            String projectRelativeDirectory) {
                        return new String[0];
                    }
                }
        );
        TiledFallbackSystem system = new TiledFallbackSystem(
                new TiledRenderState(1),
                resolver,
                id -> null,
                null
        );
        new World(new WorldConfiguration().setSystem(system));
        return system;
    }

    private static <T> T allocate(Class<T> type) throws Exception {
        return type.cast(unsafe().allocateInstance(type));
    }

    private static void setField(Object target,
                                 String fieldName,
                                 Object value)
            throws Exception {
        Field field = WorldCanvas.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        Unsafe unsafe = unsafe();
        unsafe.putObject(
                target,
                unsafe.objectFieldOffset(field),
                value
        );
    }

    private static Unsafe unsafe() throws Exception {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }
}
