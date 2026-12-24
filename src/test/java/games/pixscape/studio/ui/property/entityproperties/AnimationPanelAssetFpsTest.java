package games.pixscape.studio.ui.property.entityproperties;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.scenes.scene2d.ui.Skin;
import com.badlogic.gdx.utils.Array;
import com.kotcrab.vis.ui.VisUI;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.studio.asset.*;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.IconResolver;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import games.pixscape.studio.service.atlas.AtlasStudioService;
import games.pixscape.studio.service.physics.PhysicsSelectionService;
import games.pixscape.studio.ui.widget.FloatField;
import games.pixscape.studio.ui.widget.VisUiTestBootstrap;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.Assert.assertEquals;

public class AnimationPanelAssetFpsTest {

    @BeforeClass
    public static void loadStudioSkin() {
        VisUiTestBootstrap.loadSkin();
        VisUI.dispose();
        VisUI.load(new Skin(Gdx.files.internal("assets/ui/skin/uiskin.json")));
    }

    @AfterClass
    public static void unloadStudioSkin() {
        VisUI.dispose();
        VisUiTestBootstrap.unloadSkin();
    }

    @Test
    public void editingFpsAndUndoRedoOnlyAffectTheSelectedEntity() throws Exception {
        try (Harness harness = new Harness()) {
            int otherId = harness.world.create();
            harness.world.getMapper(AssetRefComponent.class).create(otherId).assetId = harness.idle.id();
            AnimationComponent other = harness.world.getMapper(AnimationComponent.class).create(otherId);
            other.animationAssetIds.add(harness.idle.id());
            other.currentClip = "idle";
            other.fps = 15f;
            harness.world.process();
            FloatField fpsField = field(harness.panel, "fpsField", FloatField.class);
            int cursor = harness.history.getCursor();
            fpsField.setText("8.25");
            fpsField.commit();

            assertEquals(cursor + 1, harness.history.getCursor());
            assertEquals(8.25f, harness.animation.fps, 0f);
            assertEquals(15f, other.fps, 0f);
            assertEquals(12f, harness.idle.fps, 0f);

            harness.panel.setEntityId(otherId);
            harness.history.undo();
            assertEquals(12f, harness.animation.fps, 0f);
            assertEquals(15f, other.fps, 0f);
            harness.history.redo();
            assertEquals(8.25f, harness.animation.fps, 0f);
            assertEquals(15f, other.fps, 0f);
            assertEquals(12f, harness.idle.fps, 0f);
        }
    }

    @Test
    public void unchangedAndNonFiniteFpsLeaveHistoryAndPlaybackUntouched() throws Exception {
        try (Harness harness = new Harness()) {
            FloatField fpsField = field(harness.panel, "fpsField", FloatField.class);
            int cursor = harness.history.getCursor();
            for (String value : new String[]{"12.00", "NaN", "1e100"}) {
                fpsField.setText(value);
                fpsField.commit();
                assertEquals(cursor, harness.history.getCursor());
                assertEquals(12f, harness.animation.fps, 0f);
            }
        }
    }

    @Test
    public void entityFpsSurvivesSwitchingAwayAndBack() throws Exception {
        try (Harness harness = new Harness()) {
            FloatField fpsField = field(harness.panel, "fpsField", FloatField.class);
            fpsField.setText("8.00");
            fpsField.commit();

            switchAnimation(harness.panel, harness.walk.id());
            assertEquals(harness.walk.id(), harness.assetRef.assetId);
            assertEquals("walk", harness.animation.currentClip);
            assertEquals(8f, harness.animation.fps, 0f);
            assertEquals(18f, harness.walk.fps, 0f);

            switchAnimation(harness.panel, harness.idle.id());
            assertEquals(harness.idle.id(), harness.assetRef.assetId);
            assertEquals("idle", harness.animation.currentClip);
            assertEquals(8f, harness.animation.fps, 0f);
            assertEquals(12f, harness.idle.fps, 0f);
        }
    }

    private static void switchAnimation(AnimationPanel panel, int assetId) throws Exception {
        Method method = AnimationPanel.class.getDeclaredMethod("switchAnimation", int.class);
        method.setAccessible(true);
        method.invoke(panel, assetId);
    }

    private static <T> T field(Object owner, String name, Class<T> type) throws Exception {
        Field field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(owner));
    }

    private static final class Harness implements AutoCloseable {
        private final World world = new World(new WorldConfiguration());
        private final SceneEditorContext document = new SceneEditorContext("scene", new StudioEditingModeService());
        private final HistoryManager history = document.historyManager();
        private final AssetMetaDatabase assets = new AssetMetaDatabase();
        private final AnimationAssetMeta idle;
        private final AnimationAssetMeta walk;
        private final AnimationComponent animation;
        private final AssetRefComponent assetRef;
        private final AnimationPanel panel;

        private Harness() {
            idle = animation(assets, "idle", 12f);
            walk = animation(assets, "walk", 18f);
            walk.clips.put("idle", new AnimationClipMeta(0, 0));
            Array<AnimationAssetMeta> available = new Array<>();
            available.add(idle);
            available.add(walk);

            SceneMeta sceneMeta = new SceneMeta();
            var selection = document.initializeWorld(world, new TiledAllocatorService(), sceneMeta);
            document.attached();
            document.entityProperties().bindAnimationAssets(assets::findById, ignored -> { });
            var layers = document.layerService();
            var identities = document.identityRegistry();
            EntityPropertiesContext context = new EntityPropertiesContext(
                    world,
                    history,
                    new PhysicsSelectionService(),
                    new PhysicsService(world, null, sceneMeta),
                    layers,
                    new AtlasStudioService(null),
                    selection,
                    identities,
                    new IconResolver(world),
                    () -> {
                    },
                    assets::findById,
                    ignored -> {
                    },
                    () -> available,
                    0, sceneMeta);

            context.document = document;
            int entityId = world.create();
            identities.ensureStableId(entityId);
            animation = world.getMapper(AnimationComponent.class).create(entityId);
            animation.animationAssetIds.add(idle.id());
            animation.animationAssetIds.add(walk.id());
            animation.currentClip = "idle";
            animation.fps = idle.fps;
            assetRef = world.getMapper(AssetRefComponent.class).create(entityId);
            assetRef.assetId = idle.id();
            panel = new AnimationPanel(context);
            panel.setEntityId(entityId);
        }

        @Override
        public void close() {
            document.dispose();
        }

        private static AnimationAssetMeta animation(
                AssetMetaDatabase database, String clip, float fps) {
            AnimationAssetMeta animation = (AnimationAssetMeta) database.registerIfAbsent(
                    AssetType.ANIMATION,
                    "animations/" + clip,
                    "orig/animations/" + clip,
                    AssetMeta.AssetScope.USER);
            animation.frameCount = 2;
            animation.fps = fps;
            animation.currentClip = clip;
            animation.clips.put(clip, new AnimationClipMeta(0, 1));
            return animation;
        }
    }
}
