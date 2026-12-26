package games.pixscape.studio.ui.property.entityproperties;

import com.artemis.World;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.utils.Array;
import com.kotcrab.vis.ui.widget.VisCheckBox;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisSelectBox;
import com.kotcrab.vis.ui.widget.VisTextButton;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.EditPhysicsBodyCommand.Snapshot;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.service.IconResolver;
import games.pixscape.studio.service.LayerService;
import games.pixscape.studio.service.SelectionService;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;
import games.pixscape.studio.service.atlas.AtlasStudioService;
import games.pixscape.studio.service.physics.PhysicsBodyPropertyService;
import games.pixscape.studio.service.physics.PhysicsBodyPropertyService.Policy;
import games.pixscape.studio.service.physics.PhysicsSelectionService;
import games.pixscape.studio.ui.property.entityproperties.physics.BodyPanel;
import games.pixscape.studio.ui.widget.FloatField;
import games.pixscape.studio.ui.widget.VisUiTestBootstrap;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.*;

public class EntityActionsInspectorTest {
    private static com.badlogic.gdx.graphics.GL20 originalGl;

    @Test
    public void inspectorAndServiceRestoreTheSavedCursorWithoutBinderFeedback() throws Exception {
        for (boolean inspector : new boolean[]{true, false}) {
            try (Harness h = new Harness()) {
                int id = h.sprite();
                var pose = h.world.getMapper(TransformComponent.class).get(id);
                pose.originX = 7;
                pose.originY = 19;
                pose.x = 50;
                pose.y = 90;
                h.identities.setName(id, "Start");
                h.select(id);
                h.history.markSaved();
                var target = h.document.entityProperties().target(id);
                var name = field(h.panel, "entityName", games.pixscape.studio.ui.widget.SimpleTextField.class);
                var visible = field(h.panel, "visibleCheckBox", VisCheckBox.class);
                var transform = field(h.panel, "transformPanel", TransformPanel.class);
                var x = field(transform, "xField", games.pixscape.studio.ui.widget.FloatField.class);
                if (inspector) {
                    name.setText("Beacon");
                    name.commit();
                    visible.toggle();
                    x.setText("12");
                    x.commit();
                } else {
                    target.write(games.pixscape.studio.service.property.EntityPropertyService.NAME, "Beacon");
                    target.write(games.pixscape.studio.service.property.EntityPropertyService.VISIBLE, false);
                    target.write(games.pixscape.studio.service.property.EntityPropertyService.Field.X, 12f);
                }
                for (int step = 0; step <= 6; step++) {
                    if (step > 0 && step <= 3) {
                        h.history.undo();
                    } else if (step > 3) {
                        h.history.redo();
                    }
                    games.pixscape.studio.event.EventFlow.i().flush();
                    int cursor = Math.abs(step - 3);
                    assertEquals(cursor, h.history.getCursor());
                    assertEquals(3L + step, h.history.getMutationRevision());
                    assertEquals(cursor != 0, h.history.isDirty());
                    assertEquals(cursor == 0 ? "Start" : "Beacon", name.getText());
                    assertEquals(cursor < 2, visible.isChecked());
                    assertEquals(cursor == 3 ? "12" : "43", x.getText());
                    assertEquals(cursor == 3 ? 19f : 50f, pose.x, 0);
                    assertEquals(90f, pose.y, 0);
                }
            }
        }
    }

    @Test
    public void lightingSelectionIsPassiveAndOneSurfaceCommandRestoresAllSpriteData() throws Exception {
        try (Harness h = new Harness()) {
            h.meta.lightingEnabled = true;
            int id = h.sprite();
            var surfaces = h.world.getMapper(SurfaceLightingComponent.class);
            h.select(id);
            var mode = h.panel.<games.pixscape.studio.ui.widget.SimpleSelectBox<String>>findActor("lighting-surface");
            VisCheckBox cast = h.panel.findActor("lighting-cast-shadow");
            VisCheckBox receive = h.panel.findActor("lighting-receive-light");
            var lighting = field(h.panel, "lightingPanel", LightingPanel.class);
            var threshold = field(lighting, "casterFields", games.pixscape.studio.ui.widget.CollapsibleVisTable.class);
            var altitude = field(lighting, "altitudeRow", games.pixscape.studio.ui.widget.CollapsibleVisTable.class);
            assertEquals("Sprite", mode.getSelected());
            assertFalse(mode.isDisabled());
            assertFalse(altitude.isCollapsed());
            var height = h.panel.<games.pixscape.studio.ui.widget.FloatField>findActor("lighting-altitude");
            assertEquals("0.0", height.getText());
            height.commit();
            assertTrue(receive.isChecked());
            assertTrue(threshold.isCollapsed());
            mode.setSelected("Sprite");
            h.panel.setEntityId(id);
            assertFalse(surfaces.has(id));
            assertFalse(h.history.isDirty());
            mode.setSelected("Ground");
            assertEquals(1, h.history.getCursor());
            assertEquals(0, surfaces.get(id).altitude, 0);
            h.history.undo();
            h.panel.act(0);
            assertFalse(surfaces.has(id));
            assertEquals("Sprite", mode.getSelected());
            assertFalse(h.history.isDirty());
            cast.setChecked(true);
            receive.setChecked(false);
            assertFalse(threshold.isCollapsed());
            var s = surfaces.get(id);
            s.altitude = -7.125f;
            s.anchorU = .23f;
            s.anchorV = .41f;
            s.directionX = 4;
            s.directionY = -2;
            s.alphaThreshold = .67f;
            h.history.markSaved();
            int cursor = h.history.getCursor();
            mode.setSelected("Ground");
            assertEquals(cursor + 1, h.history.getCursor());
            assertTrue(h.history.isDirty());
            assertTrue(cast.isDisabled());
            assertFalse(cast.isChecked());
            assertFalse(receive.isDisabled());
            assertFalse(receive.isChecked());
            assertTrue(threshold.isCollapsed());
            assertFalse(altitude.isCollapsed());
            assertEquals(-7.125f, s.altitude, 0);
            for (int i = 0; i < 3; i++) {
                h.history.undo();
                h.panel.act(0);
                assertEquals("Sprite", mode.getSelected());
                assertTrue(s.shadowCaster);
                assertTrue(cast.isChecked());
                assertFalse(cast.isDisabled());
                assertFalse(threshold.isCollapsed());
                assertFalse(h.history.isDirty());
                h.history.redo();
                h.panel.act(0);
                assertEquals("Ground", mode.getSelected());
                assertFalse(s.shadowCaster);
                assertFalse(s.receiveLight);
                assertEquals(.67f, s.alphaThreshold, 0);
                assertEquals(.23f, s.anchorU, 0);
                assertEquals(.41f, s.anchorV, 0);
                assertEquals(4, s.directionX, 0);
                assertEquals(-2, s.directionY, 0);
            }
            receive.setChecked(true);
            mode.setSelected("Sprite");
            assertTrue(s.receiveLight);
            assertFalse(s.shadowCaster);
            assertFalse(altitude.isCollapsed());
            assertEquals(-7.125f, Float.parseFloat(height.getText()), 0);
            assertTrue(threshold.isCollapsed());
        }
    }

    @Test
    public void historicalSpriteAndGroundRebindWithoutWritingAcrossSelectionsAndDocuments() throws Exception {
        try (Harness scene = new Harness()) {
            scene.meta.lightingEnabled = true;
            int first = scene.sprite(), second = scene.sprite();
            var surfaces = scene.world.getMapper(SurfaceLightingComponent.class);
            var old = new com.badlogic.gdx.utils.Json().fromJson(SurfaceLightingComponent.class,
                    "{\"shadowCaster\":true,\"alphaThreshold\":0.25}");
            surfaces.create(first).set(old);
            surfaces.create(second).surface = SurfaceLightingComponent.Surface.GROUND;
            scene.select(first);
            var mode = scene.panel.<games.pixscape.studio.ui.widget.SimpleSelectBox<String>>findActor("lighting-surface");
            assertEquals("Sprite", mode.getSelected());
            assertTrue(scene.panel.<VisCheckBox>findActor("lighting-cast-shadow").isChecked());
            scene.select(second);
            assertEquals("Ground", mode.getSelected());
            try (Harness asset = new Harness(games.pixscape.studio.document.EditorDocumentType.GAME_OBJECT)) {
                int id = asset.sprite();
                assertEquals(first, id);
                asset.select(id);
                var other = asset.panel.<games.pixscape.studio.ui.widget.SimpleSelectBox<String>>findActor("lighting-surface");
                assertEquals("Sprite", other.getSelected());
                assertFalse(asset.world.getMapper(SurfaceLightingComponent.class).has(id));
                other.setSelected("Ground");
                assertTrue(asset.history.isDirty());
            }
            scene.select(first);
            assertEquals("Sprite", mode.getSelected());
            assertEquals(.25f, surfaces.get(first).alphaThreshold, 0);
            assertFalse(scene.history.isDirty());
            assertFalse(scene.history.canUndo());
        }
    }

    @Test
    public void standaloneAnimationAcceptsOnlyFiniteAltitudeAndKeepsItsExactPose() throws Exception {
        try (Harness h = new Harness(games.pixscape.studio.document.EditorDocumentType.GAME_OBJECT)) {
            h.meta.lightingEnabled = false;
            int id = h.sprite();
            h.world.getMapper(EntityMetaComponent.class).get(id).kind = EntityKind.ANIMATION;
            var animation = h.world.getMapper(AnimationComponent.class).create(id);
            h.world.getMapper(VisibilityComponent.class).get(id).visible = false;
            h.world.getMapper(LayerComponent.class).get(h.layer).spatialEnabled = true;
            h.world.getMapper(PhysicsBodyComponent.class).create(id);
            h.representation(id);
            var t = h.world.getMapper(TransformComponent.class).get(id);
            t.x = 37;
            t.y = 46;
            t.originX = 12;
            t.originY = 9;
            h.select(id);
            assertTrue(field(h.panel, "lightingSection", ToggleSection.class).isVisible());
            var mode = h.panel.<games.pixscape.studio.ui.widget.SimpleSelectBox<String>>findActor("lighting-surface");
            assertFalse(mode.isDisabled());
            var field = h.panel.<games.pixscape.studio.ui.widget.FloatField>findActor("lighting-altitude");
            assertFalse(h.world.getMapper(SurfaceLightingComponent.class).has(id));
            field.setText("150");
            field.commit();
            assertTrue(h.history.isDirty());
            h.history.undo();
            h.panel.act(0);
            assertFalse(h.world.getMapper(SurfaceLightingComponent.class).has(id));
            assertFalse(h.history.isDirty());
            h.history.redo();
            h.panel.act(0);
            assertEquals(150, Float.parseFloat(field.getText()), 0);
            var s = h.world.getMapper(SurfaceLightingComponent.class).get(id);
            for (float value : new float[]{12, 0, -.125f, 1.2345678f, Float.MAX_VALUE, Float.MIN_VALUE, -47.5f}) {
                h.history.markSaved();
                int cursor = h.history.getCursor();
                float before = s.altitude;
                field.setText(Float.toString(value));
                field.commit();
                field.commit();
                assertEquals(cursor + 1, h.history.getCursor());
                assertEquals(value, s.altitude, 0);
                h.history.undo();
                h.panel.act(0);
                assertEquals(before, Float.parseFloat(field.getText()), 0);
                assertFalse(h.history.isDirty());
                h.history.redo();
                h.panel.act(0);
                assertEquals(value, Float.parseFloat(field.getText()), 0);
            }
            animation.currentClip = "walk";
            h.panel.setEntityId(id);
            h.history.markSaved();
            long revision = h.history.getMutationRevision();
            for (String invalid : new String[]{"", "-", "2..1", "bad", "NaN", "Infinity", "-Infinity", "1e90"}) {
                field.setText(invalid);
                field.commit();
                assertFalse(invalid, field.isInputValid());
                assertEquals(invalid, field.getText());
                assertEquals(-47.5f, s.altitude, 0);
                assertEquals(revision, h.history.getMutationRevision());
                assertFalse(h.history.isDirty());
            }
            assertEquals(37, t.x, 0);
            assertEquals(46, t.y, 0);
            assertEquals(12, t.originX, 0);
            assertEquals(9, t.originY, 0);
            assertEquals("Sprite", mode.getSelected());
        }
    }

    @Test
    public void ancestorSpatialChangesLockAndUnlockWithoutReselecting() throws Exception {
        try (Harness h = new Harness()) {
            h.meta.lightingEnabled = true;
            h.world.getMapper(LayerComponent.class).get(h.layer).spatialEnabled = true;
            int root = h.sprite(), group = h.sprite(), child = h.sprite();
            h.world.getMapper(GameObjectComponent.class).create(root);
            h.world.getMapper(GameObjectComponent.class).create(group);
            h.world.getMapper(GameObjectMemberComponent.class).create(group).parentStableId = h.identities.getStableId(root);
            h.world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = h.identities.getStableId(group);
            h.select(child);
            var mode = h.panel.<games.pixscape.studio.ui.widget.SimpleSelectBox<String>>findActor("lighting-surface");
            assertFalse(mode.isDisabled());
            var toggle = new games.pixscape.studio.history.commands.ToggleSpatialActorCommand(h.world,
                    h.history.historyIds(), root, true, true, new SpatialFootprintComponent());
            h.history.execute(toggle);
            h.panel.act(0);
            assertTrue(mode.isDisabled());
            assertTrue(h.panel.<games.pixscape.studio.ui.widget.FloatField>findActor("lighting-altitude").isDisabled());
            mode.setSelected("Ground");
            assertEquals("Sprite", mode.getSelected());
            assertFalse(h.panel.<VisCheckBox>findActor("lighting-cast-shadow").isDisabled());
            assertFalse(h.panel.<VisCheckBox>findActor("lighting-receive-light").isDisabled());
            assertFalse(h.world.getMapper(SurfaceLightingComponent.class).has(child));
            h.history.undo();
            h.panel.act(0);
            assertFalse(mode.isDisabled());
            mode.setSelected("Ground");
            int cursor = h.history.getCursor();
            var failure = games.pixscape.studio.history.commands.ToggleSpatialActorCommand.activationRejection(h.world, root);
            assertTrue(failure, failure.contains("Ground"));
            h.history.execute(toggle);
            assertEquals(cursor, h.history.getCursor());
            assertFalse(h.world.getMapper(SpatialFootprintComponent.class).has(root));
            assertEquals("Ground", mode.getSelected());
        }
    }

    @Test
    public void hierarchyCommandsRefreshSelectedFieldsWithoutEditingOrReselecting() throws Exception {
        try (Harness h = new Harness()) {
            int parent = h.sprite(), child = h.sprite();
            h.world.getMapper(GameObjectComponent.class).create(parent);
            var p = h.world.getMapper(TransformComponent.class).get(parent);
            p.x = 100; p.y = -40; p.rotationRad = .4f; p.scaleX = p.scaleY = 2;
            var t = h.world.getMapper(TransformComponent.class).get(child);
            t.x = 20; t.y = 30; t.rotationRad = -.2f;
            t.scaleX = -1; t.scaleY = 3; t.originX = 7; t.originY = 9;
            h.select(child);
            games.pixscape.studio.event.EventFlow.i().flush();
            Object panel = field(h.panel, "transformPanel", TransformPanel.class);
            String[] names = {"xField", "yField", "rotationField", "scalexField", "scaleyField", "originxField", "originyField"};
            var fields = new games.pixscape.studio.ui.widget.FloatField[names.length];
            for (int i = 0; i < names.length; i++) {
                fields[i] = field(panel, names[i], games.pixscape.studio.ui.widget.FloatField.class);
                fields[i].setDisplayDecimals(5);
            }
            h.history.execute(new games.pixscape.studio.history.commands.AddEntityToGameObjectCommand(
                    h.world, h.history.historyIds(), h.identities, child, parent, 0));
            assertHierarchyFields(h, child, fields, 1);
            for (int cycle = 0; cycle < 3; cycle++) {
                h.history.undo();
                assertHierarchyFields(h, child, fields, 0);
                h.history.redo();
                assertHierarchyFields(h, child, fields, 1);
            }
            h.history.execute(new games.pixscape.studio.history.commands.RemoveEntityFromGameObjectCommand(
                    h.world, h.history.historyIds(), h.identities, child, 0));
            assertHierarchyFields(h, child, fields, 2);
            for (int cycle = 0; cycle < 3; cycle++) {
                h.history.undo();
                assertHierarchyFields(h, child, fields, 1);
                h.history.redo();
                assertHierarchyFields(h, child, fields, 2);
            }
        }
    }

    @Test
    public void hierarchyRefreshKeepsPhysicalAncestorScaleLocked() throws Exception {
        try (Harness h = new Harness()) {
            int parent = h.sprite(), group = h.sprite(), child = h.sprite();
            h.world.getMapper(GameObjectComponent.class).create(parent);
            h.world.getMapper(GameObjectComponent.class).create(group);
            h.world.getMapper(PhysicsBodyComponent.class).create(child);
            h.world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = h.identities.getStableId(group);
            h.world.getMapper(TransformComponent.class).get(parent).rotationRad = .4f;
            h.select(group);
            var panel = field(h.panel, "transformPanel", TransformPanel.class);
            var scale = field(panel, "uniformScaleField", games.pixscape.studio.ui.widget.FloatField.class);
            assertTrue(scale.isDisabled());
            h.history.execute(new games.pixscape.studio.history.commands.AddEntityToGameObjectCommand(
                    h.world, h.history.historyIds(), h.identities, group, parent, 0));
            for (int step = 0; step < 6; step++) {
                if (step == 1 || step == 4) {
                    h.history.undo();
                } else if (step == 2 || step == 5) {
                    h.history.redo();
                } else if (step == 3) {
                    h.history.execute(new games.pixscape.studio.history.commands.RemoveEntityFromGameObjectCommand(
                            h.world, h.history.historyIds(), h.identities, group, 0));
                }
                games.pixscape.studio.event.EventFlow.i().flush();
                assertTrue(scale.isDisabled());
                assertEquals(group, h.selection.getFirstSelectedEntityId());
                assertEquals(new int[]{1, 0, 1, 2, 1, 2}[step], h.history.getCursor());
            }
        }
    }

    private static void assertHierarchyFields(Harness h, int child,
            games.pixscape.studio.ui.widget.FloatField[] fields, int cursor) {
        var t = h.world.getMapper(TransformComponent.class).get(child);
        float[] before = {t.x, t.y, t.rotationRad, t.scaleX, t.scaleY, t.originX, t.originY};
        games.pixscape.studio.event.EventFlow.i().flush();
        // Sprite position fields use the existing origin-relative display convention.
        float[] displayed = {t.x - t.originX, t.y - t.originY, games.pixscape.studio.helper.GeometryHelper.rotationRadToEditorDeg(t.rotationRad),
                t.scaleX, t.scaleY, t.originX, t.originY};
        for (int i = 0; i < fields.length; i++) {
            assertEquals("field " + i, displayed[i], Float.parseFloat(fields[i].getText()), .0001f);
        }
        assertArrayEquals(before, new float[]{t.x, t.y, t.rotationRad, t.scaleX, t.scaleY, t.originX, t.originY}, 0);
        assertEquals(cursor, h.history.getCursor());
        assertEquals(child, h.selection.getFirstSelectedEntityId());
    }

    @Test
    public void addComponentOffersSpatialOnlyInTheEffectiveSpatialLayer() throws Exception {
        try (Harness h = new Harness()) {
            var batch = (com.badlogic.gdx.graphics.g2d.Batch) java.lang.reflect.Proxy.newProxyInstance(
                    com.badlogic.gdx.graphics.g2d.Batch.class.getClassLoader(),
                    new Class[]{com.badlogic.gdx.graphics.g2d.Batch.class}, (proxy, method, args) -> null);
            var stage = new com.badlogic.gdx.scenes.scene2d.Stage(new com.badlogic.gdx.utils.viewport.ScreenViewport(), batch);
            try {
                stage.addActor(h.panel);
                h.meta.physicsEnabled = false;
                int parent = h.sprite(), child = h.sprite();
                h.world.getMapper(GameObjectComponent.class).create(parent);
                h.world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = h.identities.getStableId(parent);
                h.world.getMapper(EntityIndexComponent.class).get(child).layerIndex = 7;
                var otherLayer = h.world.getMapper(LayerComponent.class).create(h.world.create());
                otherLayer.layerIndex = 7;
                otherLayer.spatialEnabled = true;
                h.select(child);
                var menu = openComponentMenu(h);
                assertFalse(menuLabels(menu).stream().anyMatch(s -> s.startsWith("Spatial") || s.startsWith("Footprint")));
                assertFalse(menuLabels(menu).stream().anyMatch(s -> s.startsWith("Physics")));
                assertFalse(h.history.canUndo());

                otherLayer.spatialEnabled = false;
                h.world.getMapper(LayerComponent.class).get(h.layer).spatialEnabled = true;
                h.select(child);
                menu = openComponentMenu(h);
                assertTrue(menuLabels(menu).contains("Spatial"));
                assertFalse(menuLabels(menu).stream().anyMatch(s -> s.startsWith("Footprint")));
                assertFalse(h.world.getMapper(SpatialFootprintComponent.class).has(child));
                assertFalse(h.history.canUndo());
                var spatial = field(h.panel, "spatialPanel", SpatialActorPanel.class);
                spatial.addFootprint();
                h.select(child);
                menu = openComponentMenu(h);
                assertFalse(menuLabels(menu).contains("Spatial"));
                var section = field(h.panel, "spatialSection", ToggleSection.class);
                var title = field(section, "button", VisTextButton.class);
                title.fire(new ChangeListener.ChangeEvent());
                assertTrue(spatial.isCollapsed());
                var cross = section.<com.badlogic.gdx.scenes.scene2d.ui.Button>findActor("remove-spatial");
                assertSame(com.kotcrab.vis.ui.VisUI.getSkin().get("delete", com.badlogic.gdx.scenes.scene2d.ui.Button.ButtonStyle.class), cross.getStyle());
                int removalCursor = h.history.getCursor();
                for (int cancellation = 0; cancellation < 2; cancellation++) {
                    cross.fire(new ChangeListener.ChangeEvent());
                    var cancelled = (games.pixscape.studio.ui.modal.StudioDialog) stage.getRoot().findActor("remove-spatial-dialog");
                    assertNotNull(cancelled);
                    assertEquals(2, cancelled.getButtonsTable().getChildren().size);
                    assertEquals("Cancel", ((VisTextButton) cancelled.getButtonsTable().getChildren().get(0)).getText().toString());
                    assertEquals("OK", ((VisTextButton) cancelled.getButtonsTable().getChildren().get(1)).getText().toString());
                    if (cancellation == 0) {
                        cancelled.getButtonsTable().getChildren().get(0).fire(new ChangeListener.ChangeEvent());
                    } else {
                        stage.keyDown(com.badlogic.gdx.Input.Keys.ESCAPE);
                    }
                    stage.act(com.kotcrab.vis.ui.widget.VisDialog.FADE_TIME);
                    stage.act(0);
                    stage.act(0);
                    assertNull(cancelled.getStage());
                    assertTrue(h.world.getMapper(SpatialFootprintComponent.class).has(child));
                    assertEquals(removalCursor, h.history.getCursor());
                }
                cross.fire(new ChangeListener.ChangeEvent());
                assertTrue("Opening removal must not click the title", spatial.isCollapsed());
                var dialog = (games.pixscape.studio.ui.modal.StudioDialog) stage.getRoot().findActor("remove-spatial-dialog");
                assertNotNull(dialog);
                var confirmationText = new java.util.ArrayList<String>();
                collectLabels(dialog, confirmationText);
                assertTrue(confirmationText.contains("Remove Spatial from this object and all its descendants?\nUse Undo to restore all."));
                assertFalse(confirmationText.stream().anyMatch(text -> text.contains("reactivation")));
                assertEquals(2, dialog.getButtonsTable().getChildren().size);
                dialog.getButtonsTable().getChildren().get(1).fire(new ChangeListener.ChangeEvent());
                stage.act(com.kotcrab.vis.ui.widget.VisDialog.FADE_TIME);
                stage.act(0);
                stage.act(0);
                h.select(child);
                menu = openComponentMenu(h);
                assertTrue(menuLabels(menu).contains("Spatial"));
                h.history.undo();
                h.select(child);
                assertFalse(menuLabels(openComponentMenu(h)).contains("Spatial"));
                h.history.redo();
                h.select(child);
                menu = openComponentMenu(h);
                assertTrue(menuLabels(menu).contains("Spatial"));
                for (String required : new String[]{"transformSection", "textureSection", "materialSection"}) {
                    assertNull(field(field(h.panel, required, ToggleSection.class), "removeButton", com.badlogic.gdx.scenes.scene2d.ui.Button.class));
                }

                // An already open menu must not survive a change of layer eligibility.
                h.world.getMapper(LayerComponent.class).get(h.layer).spatialEnabled = false;
                menu.act(0);
                assertNull(menu.getStage());
                menu = openComponentMenu(h);
                assertFalse(menuLabels(menu).stream().anyMatch(s -> s.startsWith("Spatial")));
            } finally {
                stage.dispose();
            }
        }
    }

    @Test
    public void spatialGroupsUseIndentedFieldsAndFifteenUnitGaps() throws Exception {
        try (Harness h = new Harness()) {
            int entity = h.sprite();
            h.world.getMapper(SpatialFootprintComponent.class).create(entity);
            h.representation(entity);
            h.select(entity);
            var spatial = field(h.panel, "spatialPanel", SpatialActorPanel.class);
            var details = field(spatial, "detailsBlock", games.pixscape.studio.ui.widget.CollapsibleVisTable.class).content();
            var ownFields = field(spatial, "ownFields", games.pixscape.studio.ui.widget.CollapsibleVisTable.class);
            assertEquals(15, details.getCell(ownFields).getPadBottom(), 0);
            assertEquals(games.pixscape.studio.ui.config.CommonLayout.PAD_LEFT_SUBMENU,
                    ownFields.content().getCells().first().getPadLeft(), 0);
            var lastRectangle = spatial.findActor("actor-spatial-rectangle-3");
            assertEquals(15, ((com.badlogic.gdx.scenes.scene2d.ui.Table) lastRectangle.getParent()).getCell(lastRectangle).getPadBottom(), 0);
            var labels = new java.util.ArrayList<String>();
            collectLabels(details, labels);
            assertFalse(labels.contains("Footprint owned by this object"));
            assertFalse(labels.contains("Owner pose / local offsets (px)"));
            assertFalse(labels.contains("Selected image / local pixels"));
            var titles = labels.stream().filter(t -> t.equals("Footprint") || t.equals("Occlusion rectangle") || t.equals("Shadow pivot")).toList();
            assertEquals(java.util.List.of("Footprint", "Occlusion rectangle", "Shadow pivot"), titles);
            spatial.setSize(400, spatial.getPrefHeight());
            spatial.validate();
            var representation = field(spatial, "representationFields", games.pixscape.studio.ui.widget.CollapsibleVisTable.class);
            Actor footprintTitle = details.getCells().first().getActor();
            Actor occlusionTitle = representation.content().getCells().first().getActor();
            Actor altitude = spatial.findActor("spatial-footprint-0");
            Actor width = spatial.findActor("actor-spatial-rectangle-0");
            float footprintGap = footprintTitle.localToAscendantCoordinates(spatial, new com.badlogic.gdx.math.Vector2()).y
                    - altitude.localToAscendantCoordinates(spatial, new com.badlogic.gdx.math.Vector2(0, altitude.getHeight())).y;
            float occlusionGap = occlusionTitle.localToAscendantCoordinates(spatial, new com.badlogic.gdx.math.Vector2()).y
                    - width.localToAscendantCoordinates(spatial, new com.badlogic.gdx.math.Vector2(0, width.getHeight())).y;
            assertEquals("Title-to-field spacing", occlusionGap, footprintGap, 1f);
        }
    }

    private static com.kotcrab.vis.ui.widget.PopupMenu openComponentMenu(Harness h) throws Exception {
        h.panel.findActor("entity-add-component").fire(new ChangeListener.ChangeEvent());
        return field(h.panel, "componentMenu", com.kotcrab.vis.ui.widget.PopupMenu.class);
    }

    private static java.util.List<String> menuLabels(com.kotcrab.vis.ui.widget.PopupMenu menu) {
        var labels = new java.util.ArrayList<String>();
        for (Actor child : menu.getChildren()) {
            if (child instanceof com.kotcrab.vis.ui.widget.MenuItem item) {
                assertFalse("Unavailable components must not appear in Add component", item.isDisabled());
                labels.add(item.getText().toString());
            }
        }
        return labels;
    }

    @Test
    public void spatialGroupsKeepOwnershipAndRefreshAfterLayerRemovalAndUndo() throws Exception {
        try (Harness h = new Harness()) {
            int parent = h.sprite();
            int child = h.sprite();
            h.world.getMapper(GameObjectComponent.class).create(parent);
            h.world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = h.identities.getStableId(parent);
            h.world.getMapper(SpatialFootprintComponent.class).create(parent).radiusPx = 12;
            h.representation(parent);
            h.representation(child);
            h.world.getMapper(LayerComponent.class).get(h.layer).spatialEnabled = true;
            h.select(child);
            var section = field(h.panel, "spatialSection", ToggleSection.class);
            var header = field(section, "button", VisTextButton.class);
            assertTrue(header.getText().toString().endsWith("Spatial"));
            assertEquals(1, header.getChildren().size); // Text only, no footprint icon.
            var spatial = field(h.panel, "spatialPanel", SpatialActorPanel.class);
            var labels = new java.util.ArrayList<String>();
            collectLabels(spatial, labels);
            assertTrue(labels.contains("Footprint"));
            assertTrue(labels.contains("Occlusion rectangle"));
            assertTrue(labels.contains("Shadow pivot"));
            var inherited = spatial.<VisCheckBox>findActor("spatial-inherited-footprint");
            assertEquals("Inherited from parent", inherited.getText().toString());
            assertTrue(inherited.isChecked());
            assertTrue(field(spatial, "ownFields", games.pixscape.studio.ui.widget.CollapsibleVisTable.class).isCollapsed());
            var remove = section.<com.badlogic.gdx.scenes.scene2d.ui.Button>findActor("remove-spatial");
            assertFalse(remove.isVisible());
            remove.fire(new ChangeListener.ChangeEvent());
            assertTrue(h.world.getMapper(SpatialFootprintComponent.class).has(parent));
            assertFalse(h.history.canUndo());
            var layers = new LayerService(h.world, null, h.history.historyIds(), h.identities);
            h.history.execute(new games.pixscape.studio.history.commands.ToggleSpatialActorLayerCommand(
                    h.world, h.history.historyIds(), layers, h.layer, false));
            for (int cycle = 0; cycle < 3; cycle++) {
                h.world.process();
                games.pixscape.studio.event.EventFlow.i().flush();
                h.panel.act(0);
                assertFalse(section.isVisible());
                assertEquals(-1, games.pixscape.studio.service.SpatialActorShapeSupport.owner(h.world, child));
                h.history.undo();
                h.world.process();
                games.pixscape.studio.event.EventFlow.i().flush();
                h.panel.act(0);
                assertTrue(section.isVisible());
                assertEquals(parent, games.pixscape.studio.service.SpatialActorShapeSupport.owner(h.world, child));
                assertEquals(12, h.world.getMapper(SpatialFootprintComponent.class).get(parent).radiusPx, 0);
                h.history.redo();
            }
        }
    }

    private static void collectLabels(Actor actor, java.util.List<String> labels) {
        if (actor instanceof com.badlogic.gdx.scenes.scene2d.ui.Label label) {
            labels.add(label.getText().toString());
        }
        if (actor instanceof com.badlogic.gdx.scenes.scene2d.Group group) {
            for (Actor child : group.getChildren()) {
                collectLabels(child, labels);
            }
        }
    }

    @BeforeClass
    public static void loadSkin() {
        VisUiTestBootstrap.loadSkin();
        // This test exercises widget behavior, not shader compilation. Material's color picker
        // needs successful shader status in the headless GL stub; native rendering is checked separately.
        originalGl = com.badlogic.gdx.Gdx.gl;
        com.badlogic.gdx.Gdx.gl = com.badlogic.gdx.Gdx.gl20 = (com.badlogic.gdx.graphics.GL20)
                java.lang.reflect.Proxy.newProxyInstance(com.badlogic.gdx.graphics.GL20.class.getClassLoader(),
                        new Class[]{com.badlogic.gdx.graphics.GL20.class}, (proxy, method, args) -> {
                            if (method.getName().equals("glCreateShader") || method.getName().equals("glCreateProgram")) {
                                return 1;
                            }
                            if ((method.getName().equals("glGetShaderiv") || method.getName().equals("glGetProgramiv"))
                                    && ((int) args[1] == com.badlogic.gdx.graphics.GL20.GL_COMPILE_STATUS
                                    || (int) args[1] == com.badlogic.gdx.graphics.GL20.GL_LINK_STATUS)) {
                                ((java.nio.IntBuffer) args[2]).put(0, 1);
                                return null;
                            }
                            return method.invoke(originalGl, args);
                        });
    }

    @AfterClass
    public static void unloadSkin() {
        com.badlogic.gdx.Gdx.gl = com.badlogic.gdx.Gdx.gl20 = originalGl;
        VisUiTestBootstrap.unloadSkin();
    }

    @Test
    public void spriteParentRetainsVisibilityTextureAndTypeWithoutSpuriousProvenance() throws Exception {
        try (Harness h = new Harness()) {
            int entity = h.sprite();
            h.world.getMapper(GameObjectComponent.class).create(entity);
            h.select(entity);
            assertEquals("SPRITE", field(h.panel, "typeLabelValue", VisLabel.class).getText().toString());
            assertTrue(field(h.panel, "visibleCheckBox", VisCheckBox.class).isVisible());
            assertTrue(field(h.panel, "textureSection", ToggleSection.class).isVisible());
            assertTrue(field(h.panel, "materialSection", ToggleSection.class).isVisible());
            assertFalse(field(h.panel, "gameObjectSection", ToggleSection.class).isVisible());
            field(h.panel, "visibleCheckBox", VisCheckBox.class).setChecked(false);
            assertFalse(h.world.getMapper(VisibilityComponent.class).get(entity).visible);

            h.world.getMapper(GameObjectComponent.class).get(entity).sourceAssetId = "asset-source";
            h.select(entity);
            assertTrue(field(h.panel, "gameObjectSection", ToggleSection.class).isVisible());
            assertEquals("SPRITE", field(h.panel, "typeLabelValue", VisLabel.class).getText().toString());
            h.world.getMapper(AnimationComponent.class).create(entity);
            h.world.getMapper(EntityMetaComponent.class).get(entity).kind = EntityKind.ANIMATION;
            h.select(entity);
            assertEquals("ANIMATION", field(h.panel, "typeLabelValue", VisLabel.class).getText().toString());
            assertFalse(field(h.panel, "textureSection", ToggleSection.class).isVisible());
            assertTrue(field(h.panel, "animationSection", ToggleSection.class).isVisible());
        }
    }

    @Test
    public void classicAltitudeRemainsEditableWhenSceneLightingIsDisabled() throws Exception {
        try (Harness h = new Harness()) {
            int parent = h.sprite(), child = h.sprite();
            h.world.getMapper(GameObjectComponent.class).create(parent);
            h.world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = h.identities.getStableId(parent);
            var settings = h.world.getMapper(SurfaceLightingComponent.class).create(parent);
            settings.receiveLight = false;
            settings.shadowCaster = true;
            settings.alphaThreshold = .27f;
            h.meta.lightingEnabled = false;
            h.select(parent);
            var section = field(h.panel, "lightingSection", ToggleSection.class);
            assertTrue(section.isVisible());
            assertFalse(h.panel.<games.pixscape.studio.ui.widget.FloatField>findActor("lighting-altitude").isDisabled());
            assertFalse(h.history.canUndo());
            h.history.execute(new games.pixscape.studio.history.commands.SetSceneLightingCommand(
                    h.world, h.meta, true, enabled -> { }, () -> { }));
            for (int cycle = 0; cycle < 3; cycle++) {
                games.pixscape.studio.event.EventFlow.i().flush();
                h.panel.act(0);
                assertTrue("Existing selection refreshes on scene activation", section.isVisible());
                assertFalse(settings.receiveLight);
                assertTrue(settings.shadowCaster);
                assertEquals(.27f, settings.alphaThreshold, 0);
                h.history.undo();
                games.pixscape.studio.event.EventFlow.i().flush();
                h.panel.act(0);
                assertTrue(section.isVisible());
                assertSame(settings, h.world.getMapper(SurfaceLightingComponent.class).get(parent));
                h.select(child);
                assertTrue(section.isVisible());
                assertFalse(h.world.getMapper(SurfaceLightingComponent.class).has(child));
                h.select(parent);
                h.history.redo();
            }
        }
    }

    @Test
    public void parentWithoutSpatialShowsItsOwnPhysicsAndCanRemoveItWithUndo() throws Exception {
        try (Harness h = new Harness()) {
            h.enableBodyEditing();
            int parent = h.sprite(), child = h.sprite();
            h.world.getMapper(GameObjectComponent.class).create(parent);
            h.world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = h.identities.getStableId(parent);
            h.select(parent);
            BodyPanel bodyPanel = field(h.panel, "bodyPanel", BodyPanel.class);
            bodyPanel.addBody();
            h.world.getMapper(PhysicsBodyComponent.class).get(parent).gravityScale = 2.5f;
            h.select(parent);
            assertFalse(h.world.getMapper(SpatialFootprintComponent.class).has(parent));
            assertFalse(field(h.panel, "spatialSection", ToggleSection.class).isVisible());
            assertTrue("An own Body remains inspectable without Spatial", field(h.panel, "physicsSection", ToggleSection.class).isVisible());
            var remove = h.panel.<com.badlogic.gdx.scenes.scene2d.ui.Button>findActor("remove-physics");
            assertTrue(remove.isVisible());
            assertFalse(remove.isDisabled());

            h.select(child);
            assertFalse("An ancestor Body is not a child's own component", field(h.panel, "physicsSection", ToggleSection.class).isVisible());
            h.select(parent);
            h.confirmRemoval();
            for (int cycle = 0; cycle < 3; cycle++) {
                h.select(parent);
                assertFalse(h.world.getMapper(PhysicsBodyComponent.class).has(parent));
                assertFalse(field(h.panel, "physicsSection", ToggleSection.class).isVisible());
                h.history.undo();
                h.select(parent);
                assertTrue(field(h.panel, "physicsSection", ToggleSection.class).isVisible());
                assertEquals(2.5f, h.world.getMapper(PhysicsBodyComponent.class).get(parent).gravityScale, 0);
                assertEquals(h.identities.getStableId(parent), h.world.getMapper(GameObjectMemberComponent.class).get(child).parentStableId);
                assertFalse(h.world.getMapper(PhysicsBodyComponent.class).has(child));
                h.history.redo();
            }
        }
    }

    @Test
    public void inspectorAndOneCombinedBodyEditHaveTheSameSevenValues() throws Exception {
        try (Harness h = new Harness()) {
            int id = h.sprite();
            var body = h.world.getMapper(PhysicsBodyComponent.class).create(id);
            body.type = PhysicsBodyComponent.DYNAMIC;
            body.allowSleep = true;
            h.select(id);
            var panel = field(h.panel, "bodyPanel", BodyPanel.class);
            var initial = Snapshot.capture(body);
            var patch = Map.of("type", "KINEMATIC", "gravityScale", -2.5, "linearDamping", 3.25,
                    "angularDamping", 4.75, "fixedRotation", true, "bullet", true, "allowSleep", false);
            var expected = new Snapshot(PhysicsBodyComponent.KINEMATIC, -2.5f, 3.25f, 4.75f, true, true, false);
            var history = h.history;
            long revision = history.getMutationRevision();
            field(panel, "bodyTypeBox", VisSelectBox.class).setSelectedIndex(PhysicsBodyComponent.KINEMATIC);
            for (String key : new String[]{"gravityScale", "linearDamping", "angularDamping"}) {
                var control = field(panel, key, FloatField.class);
                control.setText(patch.get(key).toString());
                control.commit();
            }
            for (String key : new String[]{"fixedRotation", "bullet", "allowSleep"}) {
                field(panel, key + "Box", VisCheckBox.class).setChecked((boolean) patch.get(key));
            }
            assertEquals(expected, Snapshot.capture(body));
            assertEquals(revision + 7, history.getMutationRevision());
            for (int i = 0; i < 7; i++) {
                history.undo();
            }
            assertEquals(initial, Snapshot.capture(body));
            assertTrue(history.canRedo());
            assertFalse(PhysicsBodyPropertyService.apply(h.world, history, id, Map.of("bullet", false), Policy.STRICT));
            assertTrue(history.canRedo());
            assertTrue(PhysicsBodyPropertyService.apply(h.world, history, id, patch, Policy.STRICT));
            assertEquals(1, history.getCursor());
            assertEquals(revision + 15, history.getMutationRevision());
            assertEquals(expected, Snapshot.capture(body));
            history.undo();
            assertEquals(initial, Snapshot.capture(body));
            history.redo();
            assertEquals(expected, Snapshot.capture(body));
            assertTrue(h.selection.isOnlySelected(id));
        }
    }

    @Test
    public void inspectorClampsDampingButStrictBodyProjectionRejectsInvalidInputWithoutHistory() throws Exception {
        try (Harness h = new Harness()) {
            int id = h.sprite();
            var body = h.world.getMapper(PhysicsBodyComponent.class).create(id);
            body.linearDamping = 2;
            h.select(id);
            var panel = field(h.panel, "bodyPanel", BodyPanel.class);
            var input = field(panel, "linearDamping", FloatField.class);
            var history = h.history;
            long binding = history.historyIds().historyIdOfEntity(id);
            var state = PhysicsBodyPropertyService.inspect(h.world, id);
            for (var bad : java.util.List.of(Map.of("linearDamping", -1), Map.of("angularDamping", -0.5),
                    Map.of("type", 2), Map.of("type", "UNKNOWN"), Map.of("gravityScale", Double.NaN),
                    Map.of("gravityScale", Double.POSITIVE_INFINITY), Map.of("gravityScale", Double.MAX_VALUE),
                    Map.of("allowSleep", 1), Map.of("bullet", "false"), Map.of("other", false))) {
                assertThrows(IllegalArgumentException.class, () ->
                        PhysicsBodyPropertyService.apply(h.world, history, id, bad, Policy.STRICT));
            }
            input.setText("1e100");
            input.commit();
            assertEquals(state.values(), Snapshot.capture(body));
            assertEquals(binding, history.historyIds().historyIdOfEntity(id));
            assertEquals(0, history.getMutationRevision());
            input.setText("-1");
            input.commit();
            assertEquals(0f, body.linearDamping, 0);
            assertEquals(1, history.getCursor());
            history.undo();
            assertEquals(2f, body.linearDamping, 0);
            h.world.getMapper(PhysicsBodyComponent.class).remove(id);
            assertThrows(IllegalStateException.class, () ->
                    PhysicsBodyPropertyService.apply(h.world, history, id, Map.of("bullet", true), Policy.STRICT));
            assertTrue(history.canRedo());
        }
    }

    @Test
    public void tiledBodyProjectsStaticBeforeAnyHistoryAllocation() throws Exception {
        try (Harness h = new Harness()) {
            int id = h.sprite();
            h.world.getMapper(TiledLayerComponent.class).create(id);
            h.world.getMapper(PhysicsBodyComponent.class).create(id).type = PhysicsBodyComponent.STATIC;
            var state = PhysicsBodyPropertyService.inspect(h.world, id);
            assertTrue(state.staticOnly());
            var patch = Map.of("type", "DYNAMIC");
            assertThrows(IllegalArgumentException.class, () ->
                    PhysicsBodyPropertyService.project(state, patch, Policy.STRICT));
            assertFalse(PhysicsBodyPropertyService.apply(h.world, h.history, id, patch, Policy.INSPECTOR));
            assertTrue(h.history.historyIds().historyIdOfEntity(id) <= 0);
            assertEquals(0, h.history.getMutationRevision());
        }
    }

    @Test
    public void physicsAddRemoveUsesHistoryAndPreservesIndependentFootprint() throws Exception {
        try (Harness h = new Harness()) {
            h.enableBodyEditing();
            int entity = h.sprite();
            SpatialFootprintComponent footprint = h.world.getMapper(SpatialFootprintComponent.class).create(entity);
            footprint.radiusPx = 17;
            footprint.altitude = 23;
            h.representation(entity);
            h.select(entity);
            assertFalse(field(h.panel, "physicsSection", ToggleSection.class).isVisible());
            BodyPanel body = field(h.panel, "bodyPanel", BodyPanel.class);
            body.addBody();
            h.world.process();
            h.select(entity);
            assertTrue(field(h.panel, "physicsSection", ToggleSection.class).isVisible());
            body.addBody();
            h.history.undo();
            assertFalse(h.world.getMapper(PhysicsBodyComponent.class).has(entity));
            assertFalse(h.history.canUndo());
            h.history.redo();
            h.world.process();
            h.select(entity);
            h.confirmRemoval();
            assertFalse(h.world.getMapper(PhysicsBodyComponent.class).has(entity));
            for (int cycle = 0; cycle < 3; cycle++) {
                h.history.undo();
                assertTrue(h.world.getMapper(PhysicsBodyComponent.class).has(entity));
                h.history.redo();
                assertFalse(h.world.getMapper(PhysicsBodyComponent.class).has(entity));
                assertEquals(17, footprint.radiusPx, 0);
                assertEquals(23, footprint.altitude, 0);
            }
        }
    }

    @Test
    public void repeatSectionTracksActualCapabilityAndKeepsFunctionalAxisControls() throws Exception {
        try (Harness h = new Harness()) {
            int entity = h.sprite();
            h.world.getMapper(TransformComponent.class).get(entity).rotationRad = .5f;
            h.select(entity);
            assertFalse(field(h.panel, "repeatableSection", ToggleSection.class).isVisible());
            RepeatablePanel repeat = field(h.panel, "repeatablePanel", RepeatablePanel.class);
            repeat.addRepeat(true, false);
            h.world.process();
            h.select(entity);
            assertTrue(field(h.panel, "repeatableSection", ToggleSection.class).isVisible());
            assertEquals(0, h.world.getMapper(TransformComponent.class).get(entity).rotationRad, 0);
            repeat.addRepeat(false, true);
            h.history.undo();
            assertFalse(h.history.canUndo());
            assertFalse(h.world.getMapper(RenderRepeatComponent.class).has(entity));
            assertEquals(.5f, h.world.getMapper(TransformComponent.class).get(entity).rotationRad, 0);
            h.history.redo();
            h.select(entity);
            field(repeat, "repeatYBox", VisCheckBox.class).setChecked(true);
            assertTrue(h.world.getMapper(RenderRepeatComponent.class).get(entity).repeatY);
        }
    }

    @Test
    public void tiledStructuresKeepSpecializedActions() throws Exception {
        try (Harness h = new Harness()) {
            int entity = h.sprite();
            h.select(entity);
            assertTrue(h.panel.findActor("entity-add-component").isVisible());
            h.world.getMapper(TiledMapComponent.class).create(entity);
            h.select(entity);
            assertFalse(h.panel.findActor("entity-add-component").isVisible());
        }
    }

    @Test
    public void footprintAdmissionInheritedEditingAndOwnRemovalRemainIndependentOfPhysics() throws Exception {
        try (Harness h = new Harness()) {
            h.meta.physicsEnabled = false;
            int parent = h.sprite();
            h.world.getMapper(GameObjectComponent.class).create(parent);
            int child = h.sprite();
            h.world.getMapper(GameObjectMemberComponent.class).create(child).parentStableId = h.identities.getStableId(parent);
            // Child's authored layer cannot bypass the parent's effective layer.
            h.world.getMapper(EntityIndexComponent.class).get(child).layerIndex = 7;
            h.select(parent);
            SpatialActorPanel spatial = field(h.panel, "spatialPanel", SpatialActorPanel.class);
            assertFalse(field(h.panel, "spatialSection", ToggleSection.class).isVisible());
            assertNotNull(spatial.activationRejection());
            spatial.addFootprint();
            assertFalse(h.history.canUndo());
            h.world.getMapper(LayerComponent.class).get(h.layer).spatialEnabled = true;
            h.select(parent);
            assertNull(spatial.activationRejection());
            spatial.addFootprint();
            h.select(child);
            assertTrue(field(h.panel, "spatialSection", ToggleSection.class).isVisible());
            assertEquals(parent, games.pixscape.studio.service.SpatialActorShapeSupport.owner(h.world, child));
            var radius = spatial.<games.pixscape.studio.ui.widget.FloatField>findActor("spatial-footprint-1");
            assertTrue(field(spatial, "ownFields", games.pixscape.studio.ui.widget.CollapsibleVisTable.class).isCollapsed());
            float previousRadius = h.world.getMapper(SpatialFootprintComponent.class).get(parent).radiusPx;
            radius.setText("31.5");
            radius.commit(); // Hidden controls have no bound owner and cannot edit the ancestor.
            assertEquals(previousRadius, h.world.getMapper(SpatialFootprintComponent.class).get(parent).radiusPx, 0);
            h.select(parent);
            radius.setText("31.5");
            radius.commit();
            h.select(child);
            assertEquals(31.5f, h.world.getMapper(SpatialFootprintComponent.class).get(parent).radiusPx, 0);
            var inherited = spatial.<VisCheckBox>findActor("spatial-inherited-footprint");
            assertTrue(inherited.isChecked());
            assertNotNull(spatial.activationRejection());
            inherited.setChecked(false);
            h.select(child);
            assertEquals(child, games.pixscape.studio.service.SpatialActorShapeSupport.owner(h.world, child));
            assertFalse(h.panel.findActor("remove-spatial").isVisible());
            int cursor = h.history.getCursor();
            spatial.addFootprint();
            assertEquals(cursor, h.history.getCursor());
            inherited.setChecked(true);
            for (int i = 0; i < 3; i++) {
                h.select(child);
                assertEquals(parent, games.pixscape.studio.service.SpatialActorShapeSupport.owner(h.world, child));
                assertEquals(31.5f, h.world.getMapper(SpatialFootprintComponent.class).get(parent).radiusPx, 0);
                h.history.undo();
                h.select(child);
                assertEquals(child, games.pixscape.studio.service.SpatialActorShapeSupport.owner(h.world, child));
                h.history.redo();
            }
            assertFalse(h.world.getMapper(PhysicsBodyComponent.class).has(parent));
            assertFalse(h.world.getMapper(PhysicsBodyComponent.class).has(child));
        }
    }

    static <T> T field(Object target, String name, Class<T> type) throws Exception {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(target));
    }

    static final class Harness implements AutoCloseable {
        final games.pixscape.studio.service.StudioGlTestScope globals;
        final World world = new World(new com.artemis.WorldConfigurationBuilder().with(
                new games.pixscape.runtime.system.DirtyTrackerSystem(32),
                new games.pixscape.runtime.system.GameObjectHierarchySystem(),
                new games.pixscape.runtime.system.GameObjectCompositionSystem(null)).build());
        final games.pixscape.studio.scene.SceneEditorContext document;
        final HistoryManager history;
        final IdentityRegistry identities;
        final EntityProperties panel;
        final SelectionService selection;
        final SceneMeta meta = new SceneMeta();
        int layer;

        Harness() throws Exception {
            this(games.pixscape.studio.document.EditorDocumentType.SCENE);
        }

        Harness(games.pixscape.studio.document.EditorDocumentType type) throws Exception {
            globals = new games.pixscape.studio.service.StudioGlTestScope();
            meta.physicsEnabled = true;
            document = new games.pixscape.studio.scene.SceneEditorContext("test",
                    new games.pixscape.studio.service.StudioEditingModeService(), type);
            selection = document.initializeWorld(world, new games.pixscape.studio.service.tiled.TiledAllocatorService(), meta);
            document.attached();
            identities = document.identityRegistry();
            history = document.historyManager();
            LayerService layers = document.layerService();
            layer = world.create();
            world.getMapper(LayerComponent.class).create(layer).layerIndex = 0;
            world.getMapper(games.pixscape.studio.component.LayerMetaComponent.class).create(layer).name = "Layer";
            AssetMetaDatabase assets = new AssetMetaDatabase();
            EntityPropertiesContext context = new EntityPropertiesContext(world, history,
                    new PhysicsSelectionService(), new PhysicsService(world, null, meta), layers,
                    new AtlasStudioService(null), selection, identities, new IconResolver(world), () -> { },
                    assets::findById, ignored -> { }, Array::new,
                    0, meta);
            context.document = document;
            var resolver = new StudioAssetVisualResolver(new games.pixscape.runtime.service.AtlasRuntimeService(),
                    assets::findById, StudioAssetVisualResolver.projectStandaloneAccess());
            panel = new EntityProperties(context, resolver, Array::new, ignored -> { });
        }

        private games.pixscape.studio.service.physics.ScenePhysicsFixture physics;
        private com.badlogic.gdx.scenes.scene2d.Stage stage;

        void enableBodyEditing() throws Exception {
            physics = new games.pixscape.studio.service.physics.ScenePhysicsFixture(world, meta, history);
            var ctx = field(panel, "ctx", EntityPropertiesContext.class);
            ctx.physicsService.setBox2d((games.pixscape.runtime.service.Box2dWorldService) physics.nativeWorld());
            document.bindScenePhysics(physics, ctx.physicsService);
            var batch = (com.badlogic.gdx.graphics.g2d.Batch) java.lang.reflect.Proxy.newProxyInstance(
                    com.badlogic.gdx.graphics.g2d.Batch.class.getClassLoader(),
                    new Class[]{com.badlogic.gdx.graphics.g2d.Batch.class}, (proxy, method, args) -> null);
            stage = new com.badlogic.gdx.scenes.scene2d.Stage(new com.badlogic.gdx.utils.viewport.ScreenViewport(), batch);
            stage.addActor(panel);
        }

        void confirmRemoval() {
            long revision = history.getMutationRevision();
            for (int answer = 0; answer <= 1; answer++) {
                panel.findActor("remove-physics").fire(new ChangeListener.ChangeEvent());
                var dialog = (games.pixscape.studio.ui.modal.StudioDialog) stage.getRoot().findActor("remove-physics-dialog");
                assertNotNull(dialog);
                assertEquals(revision, history.getMutationRevision());
                dialog.getButtonsTable().getChildren().get(answer).fire(new ChangeListener.ChangeEvent());
                stage.act(com.kotcrab.vis.ui.widget.VisDialog.FADE_TIME);
                stage.act(0);
                stage.act(0);
                assertEquals(revision + answer, history.getMutationRevision());
            }
        }

        int sprite() {
            int entity = world.create();
            identities.ensureStableId(entity);
            world.getMapper(EntityMetaComponent.class).create(entity).kind = EntityKind.SPRITE;
            world.getMapper(TransformComponent.class).create(entity);
            var dimensions = world.getMapper(DimensionsComponent.class).create(entity);
            dimensions.width = 32;
            dimensions.height = 24;
            world.getMapper(TextureRegionComponent.class).create(entity);
            world.getMapper(RenderMaterialComponent.class).create(entity);
            world.getMapper(AssetRefComponent.class).create(entity).assetId = 1;
            world.getMapper(VisibilityComponent.class).create(entity).visible = true;
            world.getMapper(EntityIndexComponent.class).create(entity).layerIndex = 0;
            return entity;
        }

        void representation(int entity) {
            var settings = new games.pixscape.runtime.spatial.ActorSpatialRectangles();
            settings.put(0, null, new games.pixscape.runtime.spatial.ActorSpatialRectangleData());
            world.getMapper(games.pixscape.runtime.component.spatial.SpatialRepresentationComponent.class).create(entity).rectangles = settings;
        }

        void select(int entity) {
            world.process();
            identities.rebuild();
            selection.selectOnly(entity, SelectionService.SelectionSource.PROGRAMMATIC);
            panel.setEntityId(entity);
        }

        @Override
        public void close() throws Exception {
            if (stage != null) {
                stage.dispose();
                physics.close();
            }
            panel.dispose();
            document.dispose();
            globals.close();
        }
    }
}
