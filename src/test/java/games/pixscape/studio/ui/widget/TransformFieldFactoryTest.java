package games.pixscape.studio.ui.widget;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.property.EntityPropertyService.Field;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import org.junit.After;
import org.junit.Before;
import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;

public class TransformFieldFactoryTest {

    private final World world = new World(new WorldConfiguration());
    private final SceneEditorContext context = new SceneEditorContext("scene", new StudioEditingModeService());
    private final HistoryManager history = context.historyManager();
    private TransformFieldFactory factory;
    private int entityId;

    @Before
    public void attach() {
        context.initializeWorld(world, new TiledAllocatorService(), new SceneMeta());
        context.attached();
        entityId = world.create();
        context.identityRegistry().ensureStableId(entityId);
        var target = context.entityProperties().target(entityId);
        factory = new TransformFieldFactory(world, () -> target);
    }

    @After
    public void detach() {
        context.dispose();
    }

    private FloatField bind(Field key) {
        var field = factory.field(key);
        field.setEntityId(entityId);
        return field;
    }

    @BeforeClass
    public static void loadVisUiSkin() {
        VisUiTestBootstrap.loadSkin();
    }

    @AfterClass
    public static void unloadVisUiSkin() {
        VisUiTestBootstrap.unloadSkin();
    }


    @Test
    public void posXCommit_createsHistoryCommandAndSupportsUndoRedo() {
        TransformComponent t = world.getMapper(TransformComponent.class).create(entityId);
        t.x = 3f;
        t.originX = 0f;

        FloatField field = bind(Field.X);

        field.setText("12");
        field.commit();

        Assert.assertEquals(12f, t.x, 0.0001f);
        Assert.assertTrue(history.canUndo());

        history.undo();
        Assert.assertEquals(3f, t.x, 0.0001f);

        history.redo();
        Assert.assertEquals(12f, t.x, 0.0001f);
    }

    @Test
    public void spriteVisiblePosition_usesXMinusOriginAndCommitWritesBackWithOriginOffset() {
        TransformComponent t = world.getMapper(TransformComponent.class).create(entityId);
        t.x = 20f;
        t.originX = 5f;
        world.getMapper(AssetRefComponent.class).create(entityId);

        FloatField field = bind(Field.X);

        Assert.assertEquals("15", field.getText());

        field.setText("8");
        field.commit();

        Assert.assertEquals(13f, t.x, 0.0001f);
        Assert.assertEquals("8", field.getText());
    }

    @Test
    public void gameObjectPositionFieldKeepsAuthoredBottomLeftWhenOriginIsCentered() {
        TransformComponent transform = world.getMapper(TransformComponent.class)
                .create(entityId);
        transform.x = 20f;
        transform.originX = 5f;
        transform.scaleX = transform.scaleY = 1f;
        world.getMapper(GameObjectComponent.class).create(entityId);

        FloatField field = bind(Field.X);

        Assert.assertEquals("20", field.getText());
        field.setText("8");
        field.commit();
        Assert.assertEquals(8f, transform.x, 0.0001f);
        Assert.assertEquals(5f, transform.originX, 0f);
    }

    @Test
    public void originAndScaleAndRotation_commitsThroughHistoryAndSkipsNoop() {
        TransformComponent t = world.getMapper(TransformComponent.class).create(entityId);
        t.rotationRad = 0f;
        t.scaleX = 1f;
        t.scaleY = 1f;
        t.originX = 2f;
        t.originY = 3f;

        int cursorBefore = history.getCursor();

        FloatField rotationField = bind(Field.ROTATION);
        rotationField.setText("90");
        rotationField.commit();

        FloatField scaleXField = bind(Field.SCALE_X);
        scaleXField.setText("-2");
        scaleXField.commit();

        FloatField originYField = bind(Field.ORIGIN_Y);
        originYField.setText("7");
        originYField.commit();

        FloatField noop = bind(Field.SCALE_Y);
        noop.setText("1");
        noop.commit();

        Assert.assertTrue(history.getCursor() >= cursorBefore + 3);
        Assert.assertEquals(-2f, t.scaleX, 0.0001f);
        Assert.assertEquals(7f, t.originY, 0.0001f);
        Assert.assertEquals(1f, t.scaleY, 0.0001f);

        int cursorAfterChanges = history.getCursor();
        noop.setText("1.0");
        noop.commit();
        Assert.assertEquals(cursorAfterChanges, history.getCursor());
    }
}
