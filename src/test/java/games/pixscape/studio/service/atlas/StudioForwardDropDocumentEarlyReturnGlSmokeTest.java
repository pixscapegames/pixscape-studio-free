package games.pixscape.studio.service.atlas;

public class StudioForwardDropDocumentEarlyReturnGlSmokeTest extends StudioForwardDropDocumentGlSmokeTest {
    @Override
    protected String route() {
        return "GO";
    }
    @Override
    protected boolean save() {
        return false;
    }
    @Override
    protected boolean earlyReturn() {
        return true;
    }
}
