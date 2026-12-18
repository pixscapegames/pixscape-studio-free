package games.pixscape.studio.ui.main;

import com.kotcrab.vis.ui.widget.VisCheckBox;
import games.pixscape.studio.ui.property.SceneProperties;
import games.pixscape.studio.ui.widget.CollapsibleVisTable;
import org.junit.Test;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

public class SceneLightingInspectorGlTest {
    @Test
    public void lightingSettingsFollowTheCheckboxAndUseThePhysicsIndent() throws Exception {
        withStudio(1120, (studio, root) -> {
            open(studio, project(studio, root.child("lighting")));
            studio.render();
            studio.render();
            VisCheckBox toggle = studio.getUiStage().getRoot().findActor("scene-enable-lighting");
            assertNotNull(toggle);
            var inspector = (SceneProperties) toggle.getParent();
            var lighting = (CollapsibleVisTable) field(inspector, "lightingBlock");
            var physics = (CollapsibleVisTable) field(inspector, "physicsBlock");
            assertFalse(toggle.isChecked());
            assertEquals(0f, lighting.getHeight(), 0f);
            screenshot(studio, "lighting-collapsed");

            toggle.setChecked(true);
            studio.render();
            studio.render();
            assertTrue(toggle.isChecked());
            assertTrue(lighting.getHeight() > 0f);
            assertTrue(lighting.getX() > toggle.getX());
            assertEquals(physics.getX(), lighting.getX(), 0f);
            screenshot(studio, "lighting-expanded");

            assertTrue(studio.undoActiveDocument());
            studio.render();
            assertFalse(toggle.isChecked());
            assertEquals(0f, lighting.getPrefHeight(), 0f);
            assertTrue(studio.redoActiveDocument());
            studio.render();
            assertTrue(toggle.isChecked());
            assertTrue(lighting.getPrefHeight() > 0f);
        });
    }
}
