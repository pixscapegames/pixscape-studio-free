package games.pixscape.studio.service.atlas;

import org.junit.Test;

public class StudioForwardDropAtlasGpuGlSmokeTest {
    @Test
    public void incrementalWorld() {
        StudioForwardDropGlSmokeTest.runCheck(StudioForwardDropGlCheck::incrementalWorld);
    }
}
