package games.pixscape.studio.service.atlas;

import org.junit.Test;

public class StudioForwardDropEditsPreviewGlSmokeTest {
    @Test
    public void previewUsesSavedTab() {
        StudioForwardDropGlSmokeTest.runCheck(StudioForwardDropGlCheck::previewAfterTabSave);
    }
}
