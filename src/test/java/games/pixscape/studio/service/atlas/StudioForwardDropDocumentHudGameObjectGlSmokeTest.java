package games.pixscape.studio.service.atlas;

public class StudioForwardDropDocumentHudGameObjectGlSmokeTest extends StudioForwardDropDocumentGlSmokeTest {
    @Override
    protected String route() {
        return "HUD-GO";
    }
    @Override
    protected boolean save() {
        return false;
    }
    @Override
    protected boolean earlyReturn() {
        return false;
    }
}
