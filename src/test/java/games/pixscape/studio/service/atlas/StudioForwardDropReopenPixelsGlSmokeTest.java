package games.pixscape.studio.service.atlas;

import org.junit.Test;

public class StudioForwardDropReopenPixelsGlSmokeTest {
    @Test
    public void reopenDeliversNewPixels() {
        StudioForwardDropGlSmokeTest.runCheck(check -> check.previewAfterPixelChange(true, false));
    }
}
