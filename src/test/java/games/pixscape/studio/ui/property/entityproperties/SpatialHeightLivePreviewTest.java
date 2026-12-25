package games.pixscape.studio.ui.property.entityproperties;

import games.pixscape.studio.service.property.EntityPropertyService;
import com.artemis.BaseSystem;
import com.artemis.World;
import com.artemis.WorldConfigurationBuilder;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.utils.Array;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.render.DrawList;
import games.pixscape.runtime.render.DynamicEntityRenderState;
import games.pixscape.runtime.render.RenderKind;
import games.pixscape.runtime.render.TiledRenderState;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.system.SpatialRenderOrderSystem;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.IconResolver;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import games.pixscape.studio.service.SelectionService;
import games.pixscape.studio.service.atlas.AtlasStudioService;
import games.pixscape.studio.service.physics.PhysicsSelectionService;
import games.pixscape.studio.ui.widget.FloatField;
import games.pixscape.studio.ui.widget.VisUiTestBootstrap;
import org.junit.AfterClass;
import org.junit.Assert;
import org.junit.BeforeClass;
import org.junit.Test;


public class SpatialHeightLivePreviewTest {
    @BeforeClass
    public static void skin() {
        VisUiTestBootstrap.loadSkin();
    }

    @AfterClass
    public static void unload() {
        VisUiTestBootstrap.unloadSkin();
    }

    @Test
    public void rectangleRowsUseAltitudeColumnsAtDifferentPanelWidths() throws Exception {
        try (Harness h = new Harness()) {
            FloatField altitudeField = h.panel.findActor("spatial-footprint-0");
            for (float width : new float[]{220, 360, 600}) {
                h.panel.setSize(width, h.panel.getPrefHeight());
                layoutTree(h.panel);
                float altitudeX = altitudeField.localToAscendantCoordinates(h.panel, new com.badlogic.gdx.math.Vector2()).x;
                float labelX = Float.NaN;
                for (int group = 0; group < 2; group++) {
                    com.badlogic.gdx.scenes.scene2d.Group table = group == 0 ? altitudeField.getParent() : h.field.getParent();
                    for (com.badlogic.gdx.scenes.scene2d.Actor child : table.getChildren()) {
                        if (child instanceof FloatField field) {
                            Assert.assertEquals(altitudeX, field.localToAscendantCoordinates(h.panel,
                                    new com.badlogic.gdx.math.Vector2()).x, .001f);
                            Assert.assertEquals(altitudeField.getWidth(), field.getWidth(), .001f);
                        } else if (child instanceof com.kotcrab.vis.ui.widget.VisLabel label && label.getText().toString().endsWith(":")) {
                            float x = child.localToAscendantCoordinates(h.panel, new com.badlogic.gdx.math.Vector2()).x;
                            if (Float.isNaN(labelX)) {
                                labelX = x;
                            }
                            Assert.assertEquals(labelX, x, .001f);
                        }
                    }
                }
            }
        }
    }

    private static void layoutTree(com.badlogic.gdx.scenes.scene2d.Actor actor) {
        if (actor instanceof com.badlogic.gdx.scenes.scene2d.utils.Layout layout) {
            layout.validate();
        }
        if (actor instanceof com.badlogic.gdx.scenes.scene2d.Group group) {
            for (var child : group.getChildren()) {
                layoutTree(child);
            }
        }
    }

    @Test
    public void rectangleHeightEditUpdatesEnvelopeAndIsUndoableWithoutChangingWidthOrAltitude() throws Exception {
        try (Harness h = new Harness()) {
            h.assertRectangle(80);
            h.type("150");
            h.key(Input.Keys.ENTER);
            h.world.process();
            h.assertRectangle(150);
            Assert.assertEquals(40, h.height.rectangles.staticRectangle.width * 40, .001f);
            Assert.assertEquals(160, h.world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).get(h.actor).altitude, 0);
            h.history.undo();
            h.world.process();
            h.assertRectangle(80);
            Assert.assertFalse(h.history.canUndo());
            h.history.redo();
            h.world.process();
            h.assertRectangle(150);
        }
    }

    @Test
    public void cancelledAndInvalidRectangleEditsPreserveSorting() throws Exception {
        try (Harness h = new Harness()) {
            h.type("250");
            h.key(Input.Keys.ESCAPE);
            h.world.process();
            h.assertRectangle(80);
            h.type("-5");
            h.key(Input.Keys.ENTER);
            h.world.process();
            h.assertRectangle(80);
            Assert.assertFalse(h.history.canUndo());
        }
    }

    @Test
    public void invalidSpatialNumbersStayRedAndNeverPublishWhileSignedOffsetsRemainEditable() throws Exception {
        try (Harness h = new Harness()) {
            String[] names = {"spatial-footprint-1", "actor-spatial-rectangle-0", "actor-spatial-rectangle-1"};
            for (String name : names) {
                FloatField field = h.panel.findActor(name);
                for (String invalid : new String[]{"0", "-2", "NaN", "Infinity", "1e99", ""}) {
                    field.setText(invalid);
                    Assert.assertFalse(name + " " + invalid, field.isInputValid());
                    field.commit();
                    Assert.assertEquals(invalid, field.getText());
                    Assert.assertFalse(h.history.canUndo());
                    Assert.assertEquals(9, h.world.getMapper(SpatialFootprintComponent.class).get(h.actor).radiusPx, 0);
                    Assert.assertEquals(40, h.height.rectangles.staticRectangle.width * 40, .001f);
                    Assert.assertEquals(80, h.height.rectangles.staticRectangle.height * 300, .001f);
                }
                field.refreshFromModel();
                Assert.assertTrue(field.isInputValid());
            }
            FloatField offset = h.panel.findActor("spatial-footprint-2");
            offset.setText("-35.5");
            Assert.assertTrue(offset.isInputValid());
            offset.commit();
            h.world.process();
            Assert.assertEquals(-35.5f, h.world.getMapper(SpatialFootprintComponent.class).get(h.actor).localOffsetXPx, 0);
            h.assertRectangle(80);
            h.history.undo();
            Assert.assertEquals(0, h.world.getMapper(SpatialFootprintComponent.class).get(h.actor).localOffsetXPx, 0);
        }
    }

    @Test
    public void allTenFieldsMatchJavaWithoutRoundingUneditedValues() throws Exception {
        try (Harness h = new Harness()) {
            h.document.markSaved();
            for (var group : java.util.List.of(EntityPropertyService.FOOTPRINT, EntityPropertyService.VISUAL)) {
                String prefix = group == EntityPropertyService.FOOTPRINT ? "spatial-footprint-" : "actor-spatial-rectangle-";
                for (int i = 0; i < group.size(); i++) {
                    var key = group.get(i);
                    FloatField input = h.panel.findActor(prefix + i);
                    var target = h.document.entityProperties().target(h.actor);
                    float value = 14.23456f + i;
                    long revision = h.history.getMutationRevision();
                    input.setText(Float.toString(value));
                    input.commit();
                    Assert.assertEquals(revision + 1, h.history.getMutationRevision());
                    float actual = target.describe(key).value();
                    Assert.assertEquals(value, actual, .00001f);
                    String text = input.getText();
                    input.commit();
                    Assert.assertEquals(revision + 1, h.history.getMutationRevision());
                    Assert.assertEquals(actual, target.describe(key).value(), 0);
                    h.history.undo();
                    Assert.assertFalse(h.document.isDirty());
                    Assert.assertEquals(EntityPropertyService.Status.APPLIED, target.write(key, value).status());
                    Assert.assertEquals(actual, target.describe(key).value(), 0);
                    input.refreshFromModel();
                    Assert.assertEquals(text, input.getText());
                    h.history.undo();
                    Assert.assertFalse(h.document.isDirty());
                }
            }
        }
    }

    @Test
    public void changingClipAndDimensionsRebindsBothGroupsWithoutReselection() throws Exception {
        try (Harness h = new Harness()) {
            var table = h.height.rectangles;
            var animation = h.world.getMapper(games.pixscape.runtime.component.AnimationComponent.class).create(h.actor);
            h.world.getMapper(games.pixscape.runtime.component.AssetRefComponent.class).create(h.actor).assetId = 7;
            table.put(7, "idle", table.staticRectangle.copy());
            table.bindInitial(7, "idle");
            animation.currentClip = "walk";
            h.world.getMapper(games.pixscape.runtime.component.DimensionsComponent.class).get(h.actor).height = 150;
            h.panel.act(0);
            Assert.assertEquals("40.00", h.field.getText());
            FloatField radius = h.panel.findActor("spatial-footprint-1");
            radius.setText("23");
            radius.commit();
            Assert.assertEquals(23, h.world.getMapper(SpatialFootprintComponent.class).get(h.actor).radiusPx, 0);
            Assert.assertNull(table.get(7, "walk"));
            h.field.setText("45");
            h.field.commit();
            Assert.assertEquals(.3f, h.height.rectangles.get(7, "walk").height, 0);
            h.history.undo();
            h.panel.act(0);
            Assert.assertNull(h.height.rectangles.get(7, "walk"));
            h.field.setText("60");
            h.field.commit();
            Assert.assertEquals(.4f, h.height.rectangles.get(7, "walk").height, 0);
        }
    }

    private static final class Harness implements AutoCloseable {
        final DynamicEntityRenderState ecs = new DynamicEntityRenderState(1);
        final DrawList draw = new DrawList(4);
        final SpatialRenderOrderSystem spatial = new SpatialRenderOrderSystem(ecs, new TiledRenderState(1), draw, null, null);
        final World world;
        final SceneEditorContext document = new SceneEditorContext("scene", new StudioEditingModeService());
        final HistoryManager history = document.historyManager();
        final int actor, slot;
        final SpatialRepresentationComponent height;
        final SpatialActorPanel panel;
        final FloatField field;

        Harness() throws Exception {
            world = new World(new WorldConfigurationBuilder().with(new BaseSystem() {
                @Override
                protected void processSystem() {
                    draw.clearEntries();
                    draw.addEcsSlot(slot);
                }
            }, spatial).build());
            SceneMeta meta = new SceneMeta();
            document.initializeWorld(world, new TiledAllocatorService(), meta);
            document.attached();
            var layers = document.layerService();
            var identities = document.identityRegistry();
            layers.addLayerTop("Layer");
            int layer = layers.getLayerEntity(0);
            LayerComponent layerComponent = world.getMapper(LayerComponent.class).create(layer);
            layerComponent.layerIndex = 0;
            layerComponent.spatialEnabled = true;
            actor = world.create();
            identities.ensureStableId(actor);
            world.getMapper(EntityIndexComponent.class).create(actor).layerIndex = 0;
            TransformComponent transform = world.getMapper(TransformComponent.class).create(actor);
            transform.x = 10;
            transform.y = 200;
            height = world.getMapper(SpatialRepresentationComponent.class).create(actor);
            world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).create(actor).altitude = 160;
            height.rectangles = new games.pixscape.runtime.spatial.ActorSpatialRectangles();
            height.rectangles.staticRectangle = new games.pixscape.runtime.spatial.ActorSpatialRectangleData();
            height.rectangles.staticRectangle.width = 1;
            height.rectangles.staticRectangle.height = 80f / 300;
            height.rectangles.staticRectangle.x = 0;
            var dimensions = world.getMapper(games.pixscape.runtime.component.DimensionsComponent.class).create(actor);
            world.getMapper(games.pixscape.runtime.component.TextureRegionComponent.class).create(actor);
            dimensions.width = 40;
            dimensions.height = 300;
            SpatialFootprintComponent footprint = world.getMapper(SpatialFootprintComponent.class).create(actor);

            footprint.radiusPx = 9;
            slot = ecs.acquireSlotForEntity(actor);
            ecs.enabled[slot] = ecs.visible[slot] = true;
            ecs.kind[slot] = RenderKind.SPRITE;
            ecs.textureHandle[slot] = 1;
            ecs.layerIndex[slot] = 0;
            ecs.x1[slot] = ecs.x2[slot] = -10;
            ecs.x3[slot] = ecs.x4[slot] = 30;
            ecs.y1[slot] = ecs.y4[slot] = 200;
            ecs.y2[slot] = ecs.y3[slot] = 500;
            ecs.u2[slot] = ecs.v2[slot] = 1;
            AssetMetaDatabase assets = new AssetMetaDatabase();
            var context = new EntityPropertiesContext(world, history,
                    new PhysicsSelectionService(), new PhysicsService(world, null, meta), layers,
                    new AtlasStudioService(null), new SelectionService(world, layers), identities,
                    new IconResolver(world), () -> {
            }, assets::findById, ignored -> {
            }, Array::new,
                    0, meta);
            context.document = document;
            panel = new SpatialActorPanel(context);
            world.process();
            panel.setEntityId(actor);
            field = panel.findActor("actor-spatial-rectangle-1");
        }

        void type(String text) {
            field.setText(text);
            field.fire(new com.badlogic.gdx.scenes.scene2d.utils.ChangeListener.ChangeEvent());
        }

        void key(int code) {
            InputEvent event = new InputEvent();
            event.setType(InputEvent.Type.keyDown);
            event.setKeyCode(code);
            field.fire(event);
        }

        void assertRectangle(float height) {
            float[] quad = new float[8];
            Assert.assertTrue(spatial.writeActorInfluenceQuad(actor, quad));
            Assert.assertArrayEquals(new float[]{-10, 200, 30, 200, 30, 200 + height, -10, 200 + height}, quad, .001f);
        }

        @Override
        public void close() {
            document.dispose();
        }
    }
}
