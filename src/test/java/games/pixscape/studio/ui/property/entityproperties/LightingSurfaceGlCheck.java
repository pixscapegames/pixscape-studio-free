package games.pixscape.studio.ui.property.entityproperties;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.scenes.scene2d.Stage;
import com.badlogic.gdx.scenes.scene2d.ui.Skin;
import com.badlogic.gdx.utils.viewport.ScreenViewport;
import com.kotcrab.vis.ui.VisUI;
import com.kotcrab.vis.ui.widget.VisCheckBox;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.SurfaceLightingComponent;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.studio.history.commands.ToggleSpatialActorCommand;
import games.pixscape.studio.ui.widget.FloatField;
import games.pixscape.studio.ui.widget.SimpleSelectBox;

import games.pixscape.studio.ui.modal.LightingConversionDialog;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.math.Vector2;
import java.util.List;

import static org.junit.Assert.*;

/** Draw the real inspector section with the desktop skin in the smoke test's GL context. */
public final class LightingSurfaceGlCheck {
    public static void run() throws Exception {
        VisUI.load(new Skin(Gdx.files.internal("assets/ui/skin/uiskin.json")));
        Stage stage = new Stage(new ScreenViewport());
        try (var h = new EntityActionsInspectorTest.Harness()) {
            h.meta.lightingEnabled = true;
            h.world.getMapper(LayerComponent.class).get(h.layer).spatialEnabled = true;
            int id = h.sprite();
            h.select(id);
            var section = EntityActionsInspectorTest.field(h.panel, "lightingSection", ToggleSection.class);
            stage.addActor(section);
            SimpleSelectBox<String> mode = section.findActor("lighting-surface");
            VisCheckBox cast = section.findActor("lighting-cast-shadow");
            FloatField altitude = section.findActor("lighting-altitude");
            assertFalse(altitude.isDisabled());
            stage.setKeyboardFocus(altitude);
            altitude.setText("150.12346");
            stage.setKeyboardFocus(null);
            float exact = h.world.getMapper(SurfaceLightingComponent.class).get(id).altitude;
            assertEquals(150.12346f, exact, 0);
            h.history.markSaved();
            stage.setKeyboardFocus(altitude);
            stage.setKeyboardFocus(null);
            assertFalse(h.history.isDirty());
            assertEquals(exact, h.world.getMapper(SurfaceLightingComponent.class).get(id).altitude, 0);
            cast.setChecked(true);
            capture(stage, section, "01-sprite");
            var slider = section.<games.pixscape.studio.ui.widget.SimpleFloatSlider>findActor("lighting-alpha-threshold");
            var point = slider.localToScreenCoordinates(new com.badlogic.gdx.math.Vector2(20, 10));
            assertTrue(stage.touchDown((int) point.x, (int) point.y, 0, 0));
            var settings = h.world.getMapper(SurfaceLightingComponent.class).get(id);
            assertNotEquals(.5f, settings.alphaThreshold, .01f);
            int cursor = h.history.getCursor();
            mode.setSelected("Ground");
            stage.touchUp((int) point.x, (int) point.y, 0, 0);
            assertEquals(.5f, settings.alphaThreshold, 0);
            assertEquals(cursor + 1, h.history.getCursor());
            capture(stage, section, "02-ground");
            assertTrue(cast.isDisabled());
            assertEquals(mode.getWidth(), altitude.getWidth(), 1);
            stage.setKeyboardFocus(altitude);
            altitude.setText("-12.75");
            stage.setKeyboardFocus(null);
            capture(stage, section, "04-negative");
            altitude.setText("10..5");
            altitude.commit();
            capture(stage, section, "05-invalid");
            assertFalse(altitude.isInputValid());
            assertEquals(-12.75f, h.world.getMapper(SurfaceLightingComponent.class).get(id).altitude, 0);
            mode.setSelected("Sprite");
            h.history.execute(new ToggleSpatialActorCommand(h.world, h.history.historyIds(), id,
                true, true, new SpatialFootprintComponent()));
            h.world.process();
            capture(stage, section, "03-spatial");
            assertTrue(mode.isDisabled());
            assertFalse(cast.isDisabled());
            h.history.undo();
            h.world.process();
            stage.act(.4f);
            mode.setSelected("Ground");
            h.world.getMapper(games.pixscape.runtime.component.PixscapeIdentityComponent.class)
                    .get(id).name = "Magic circle";
            var spatial = EntityActionsInspectorTest.field(h.panel, "spatialPanel", SpatialActorPanel.class);
            stage.addActor(spatial);
            spatial.setEntityId(id);
            int before = h.history.getCursor();
            spatial.addFootprint();
            var dialog = captureDialog(stage, "01-enable");
            click(stage, dialog.getButtonsTable().getChildren().first());
            assertEquals(before, h.history.getCursor());
            assertEquals("Ground", mode.getSelected());
            assertFalse(h.world.getMapper(SpatialFootprintComponent.class).has(id));
            spatial.addFootprint();
            stage.act(.5f);
            dialog = stage.getRoot().findActor("lighting-conversion");
            click(stage, dialog.getButtonsTable().getChildren().peek());
            h.world.process();
            stage.act(.4f);
            assertEquals(before + 1, h.history.getCursor());
            assertEquals("Sprite", mode.getSelected());
            assertTrue(mode.isDisabled());
            h.history.undo();
            h.world.process();
            stage.act(.4f);
            assertFalse(mode.isDisabled());
            assertEquals("Ground", mode.getSelected());
            assertEquals(-12.75f, settings.altitude, 0);
            dialogs(stage);
        } finally {
            stage.dispose();
            VisUI.dispose();
        }
    }

    private static void dialogs(Stage stage) {
        var labels = List.of("Magic circle (#14)", "Ground effect (#19)", "Animated grass (#23)");
        int[] count = {0};
        Runnable apply = () -> count[0]++;
        LightingConversionDialog.request(stage, List.of(), "move", () -> true, apply);
        assertEquals(1, count[0]);
        assertNull(stage.getRoot().findActor("lighting-conversion"));
        LightingConversionDialog.request(stage, labels, "enable Spatial", () -> true, apply);
        captureDialog(stage, "02-descendants");
        stage.keyDown(com.badlogic.gdx.Input.Keys.ESCAPE);
        stage.keyUp(com.badlogic.gdx.Input.Keys.ESCAPE);
        stage.act(.6f);
        stage.act(.6f);
        assertNull(stage.getRoot().findActor("lighting-conversion"));
        LightingConversionDialog.request(stage, labels.subList(1, 3), "move", () -> true, apply);
        var move = captureDialog(stage, "03-move");
        click(stage, move.getTitleTable().getChildren().peek());
        assertNull(stage.getRoot().findActor("lighting-conversion"));
        assertEquals(1, count[0]);
        LightingConversionDialog.request(stage, labels, "paste", () -> true, apply);
        var paste = captureDialog(stage, "04-paste");
        click(stage, paste.getButtonsTable().getChildren().peek());
        assertEquals(2, count[0]);
        var many = java.util.stream.IntStream.range(1, 101).mapToObj(i -> "Grass (#" + i + ")").toList();
        LightingConversionDialog.request(stage, many, "instantiate", () -> true, apply);
        var large = captureDialog(stage, "05-long-list");
        var list = large.<com.kotcrab.vis.ui.widget.VisScrollPane>findActor("lighting-conversion-list");
        assertTrue("Scroll extent " + list.getMaxY(), list.getMaxY() > 0);
        click(stage, large.getButtonsTable().getChildren().first());
        assertEquals(2, count[0]);
        LightingConversionDialog.request(stage, labels, "attach", () -> false, apply);
        stage.act(.5f);
        stage.draw();
        LightingConversionDialog stale = stage.getRoot().findActor("lighting-conversion");
        click(stage, stale.getButtonsTable().getChildren().peek());
        assertEquals(2, count[0]);
    }

    private static void click(Stage stage, Actor button) {
        stage.draw();
        var point = button.localToScreenCoordinates(new Vector2(button.getWidth() / 2, button.getHeight() / 2));
        assertTrue(stage.touchDown((int) point.x, (int) point.y, 0, 0));
        stage.touchUp((int) point.x, (int) point.y, 0, 0);
        for (int i = 0; i < 10; i++) stage.act(.1f);
        assertNull(stage.getRoot().findActor("lighting-conversion"));
    }

    private static LightingConversionDialog captureDialog(Stage stage, String name) {
        LightingConversionDialog dialog = stage.getRoot().findActor("lighting-conversion");
        assertNotNull(name, dialog);
        stage.act(.5f);
        stage.draw();
        stage.act(.5f);
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT);
        stage.draw();
        int width = (int) Math.ceil(dialog.getWidth()) + 24;
        int height = (int) Math.ceil(dialog.getHeight()) + 24;
        assertTrue(width <= Gdx.graphics.getWidth() && height <= Gdx.graphics.getHeight());
        Pixmap pixels = Pixmap.createFromFrameBuffer((int) dialog.getX() - 12, (int) dialog.getY() - 12, width, height);
        try {
            PixmapIO.writePNG(Gdx.files.local("build/lighting-conversions/" + name + ".png"), pixels, -1, true);
        } finally {
            pixels.dispose();
        }
        return dialog;
    }

    private static void capture(Stage stage, ToggleSection section, String name) {
        stage.getViewport().apply();
        stage.act(.4f);
        section.setWidth(320);
        int height = (int) Math.ceil(section.getPrefHeight());
        int top = Gdx.graphics.getHeight();
        assertTrue("Section height " + height, height > 80 && height + 24 <= top);
        section.setBounds(12, top - height - 12, 320, height);
        Gdx.gl.glClearColor(.15f, .15f, .15f, 1);
        Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT);
        stage.draw();
        Pixmap pixels = Pixmap.createFromFrameBuffer(0, top - height - 24, 344, height + 24);
        try {
            PixmapIO.writePNG(Gdx.files.local("build/lighting-surface/" + name + ".png"), pixels, -1, true);
        } finally {
            pixels.dispose();
        }
    }
}
