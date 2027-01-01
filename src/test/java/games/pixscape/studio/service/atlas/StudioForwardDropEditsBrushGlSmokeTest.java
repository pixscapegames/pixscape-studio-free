package games.pixscape.studio.service.atlas;

import org.junit.Test;

public class StudioForwardDropEditsBrushGlSmokeTest {
    @Test
    public void brushPreparationPreservesRedo() {
        StudioForwardDropGlSmokeTest.runCheck(StudioForwardDropGlCheck::brushPreparation);
    }
}
