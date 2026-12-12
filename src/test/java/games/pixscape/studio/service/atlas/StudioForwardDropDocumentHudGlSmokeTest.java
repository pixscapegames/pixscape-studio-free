package games.pixscape.studio.service.atlas;

public class StudioForwardDropDocumentHudGlSmokeTest extends StudioForwardDropDocumentGlSmokeTest {
    @Override
    protected String route() {
        return "HUD";
    }
    @Override
    protected boolean save() {
        return true;
    }
    @Override
    protected boolean earlyReturn() {
        return false;
    }
}
