package games.pixscape.studio.service.atlas;

import org.junit.Test;

public class StudioForwardDropSyncPixelsGlSmokeTest {
    @Test
    public void bestEffortSaveRetiresDelivery() {
        StudioForwardDropGlSmokeTest.runCheck(check -> check.previewAfterPixelChange(false, true));
    }
}
