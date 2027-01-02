package games.pixscape.studio.service.atlas;

import org.junit.Test;

public class StudioForwardDropReimportGlSmokeTest {
    @Test
    public void fullCollectionOnlyRebuildsTheChangedPage() {
        StudioForwardDropGlSmokeTest.runCheck(StudioForwardDropGlCheck::reimportFullCollection);
    }
}
