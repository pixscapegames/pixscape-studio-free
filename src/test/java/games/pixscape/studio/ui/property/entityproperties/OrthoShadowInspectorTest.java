package games.pixscape.studio.ui.property.entityproperties;

import com.artemis.Aspect;
import com.artemis.World;
import com.artemis.WorldConfiguration;
import com.artemis.managers.WorldSerializationManager;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.Array;
import games.pixscape.runtime.component.PixscapeIdentityComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.loading.SceneLoader;
import games.pixscape.runtime.loading.SceneMetaRuntime;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.tiled.TiledProjection;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.service.IconResolver;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import games.pixscape.studio.service.atlas.AtlasStudioService;
import games.pixscape.studio.service.physics.PhysicsSelectionService;
import games.pixscape.studio.ui.widget.SimpleSelectBox;
import games.pixscape.studio.ui.widget.VisUiTestBootstrap;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class OrthoShadowInspectorTest {
    @org.junit.Rule
    public org.junit.rules.TemporaryFolder files = new org.junit.rules.TemporaryFolder();

    @Test
    public void selectingHardPcfAndNoneCanBeUndoneAndRedone() throws Exception {
        VisUiTestBootstrap.loadSkin();
        SceneMeta scene = new SceneMeta("Ortho", "ortho.json");
        scene.lightingEnabled = true;
        World world = world(scene);
        var document = document(world, scene);
        try {
            var history = document.historyManager();
            LightingPanel panel = panel(document, scene);
            int mapEntity = world.create();
            world.getMapper(PixscapeIdentityComponent.class).create(mapEntity).stableId = 1;
            var map = world.getMapper(TiledLayerComponent.class).create(mapEntity);
            map.projection = TiledProjection.ORTHO;
            map.mapWidthCells = map.mapHeightCells = map.chunkSize = 4;
            map.tileWidth = map.tileHeight = 16;
            int entity = world.create();
            world.getMapper(PixscapeIdentityComponent.class).create(entity).stableId = 2;
            scene.nextEntityStableId = 3;
            history.historyIds().ensureForEntity(entity);
            var light = world.getMapper(PointLightComponent.class).create(entity);
            light.shadowQuality = 0;
            world.process();
            document.identityRegistry().rebuild();
            panel.setEntityId(entity);
            SimpleSelectBox<String> quality = panel.findActor("light-shadow-quality");
            quality.setSelected("Hard");
            assertEquals(1, light.shadowQuality);
            quality.setSelected("PCF");
            assertEquals(2, light.shadowQuality);
            quality.setSelected("None");
            assertEquals(0, light.shadowQuality);
            history.undo();
            assertEquals(2, light.shadowQuality);
            panel.setEntityId(entity);
            assertEquals("PCF", quality.getSelected());
            history.undo();
            assertEquals(1, light.shadowQuality);
            panel.setEntityId(entity);
            assertEquals("Hard", quality.getSelected());
            history.undo();
            assertEquals(0, light.shadowQuality);
            history.redo();
            assertEquals(1, light.shadowQuality);
            history.redo();
            assertEquals(2, light.shadowQuality);
            FileHandle file = new FileHandle(files.newFile("ortho.json"));
            SceneService.saveScene(world, file, false);
            World reopened = world(scene);
            SceneLoader.loadScene(reopened, file, false, scene);
            var reloaded = document(reopened, scene);
            try {
                reopened.process();
                int restored = reopened.getAspectSubscriptionManager().get(Aspect.all(PointLightComponent.class))
                        .getEntities().get(0);
                LightingPanel reopenedPanel = panel(reloaded, scene);
                reopenedPanel.setEntityId(restored);
                SimpleSelectBox<String> reopenedQuality = reopenedPanel.findActor("light-shadow-quality");
                assertEquals("PCF", reopenedQuality.getSelected());
            } finally {
                reloaded.dispose();
            }
            history.redo();
            assertEquals(0, light.shadowQuality);
            panel.setEntityId(entity);
            assertEquals("None", quality.getSelected());
        } finally {
            document.dispose();
            VisUiTestBootstrap.unloadSkin();
        }
    }

    private static World world(SceneMeta scene) {
        return new World(new WorldConfiguration().setSystem(new WorldSerializationManager())
                .register(SceneMetaRuntime.class.getName(), scene));
    }

    private static SceneEditorContext document(World world, SceneMeta scene) {
        var document = new SceneEditorContext("ortho", new StudioEditingModeService());
        document.initializeWorld(world, new TiledAllocatorService(), scene);
        document.attached();
        return document;
    }

    private static LightingPanel panel(SceneEditorContext document, SceneMeta scene) {
        var world = document.world();
        AssetMetaDatabase assets = new AssetMetaDatabase();
        var ctx = new EntityPropertiesContext(world, document.historyManager(),
                new PhysicsSelectionService(), new PhysicsService(world, null, scene), document.layerService(),
                new AtlasStudioService(null), document.selectionService(), document.identityRegistry(),
                new IconResolver(world), () -> {
        }, assets::findById, ignored -> {
        }, Array::new,
                0, scene);
        ctx.document = document;
        return new LightingPanel(ctx, true);
    }
}
