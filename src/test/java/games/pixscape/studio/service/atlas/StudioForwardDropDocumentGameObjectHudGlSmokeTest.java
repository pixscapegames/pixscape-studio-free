package games.pixscape.studio.service.atlas;

public class StudioForwardDropDocumentGameObjectHudGlSmokeTest extends StudioForwardDropDocumentGlSmokeTest {
    @Override
    protected String route() {
        return "GO-HUD";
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
