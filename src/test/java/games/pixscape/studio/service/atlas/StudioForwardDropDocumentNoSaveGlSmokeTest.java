package games.pixscape.studio.service.atlas;

public class StudioForwardDropDocumentNoSaveGlSmokeTest extends StudioForwardDropDocumentGlSmokeTest {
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
        return false;
    }
}
