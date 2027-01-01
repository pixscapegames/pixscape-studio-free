package games.pixscape.studio.service.atlas;

import org.junit.Test;

public class StudioForwardDropEditsGlSmokeTest {
    @Test
    public void readdedImageSupersedesReadyReplacement() {
        StudioForwardDropGlSmokeTest.runCheck(StudioForwardDropGlCheck::readdBeforePublication);
    }
}
