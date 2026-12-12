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
        } finally {
            stage.dispose();
            VisUI.dispose();
        }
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
