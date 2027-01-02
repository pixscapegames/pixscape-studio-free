package games.pixscape.studio.service.atlas;

import org.junit.Test;

public class StudioForwardDropPixelsGlSmokeTest {
    @Test
    public void retryDeliversNewPixels() {
        StudioForwardDropGlSmokeTest.runCheck(check -> check.previewAfterPixelChange(false, false));
    }
}
