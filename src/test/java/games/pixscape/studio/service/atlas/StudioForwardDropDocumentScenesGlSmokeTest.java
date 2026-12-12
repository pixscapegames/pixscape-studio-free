package games.pixscape.studio.service.atlas;

public class StudioForwardDropDocumentScenesGlSmokeTest extends StudioForwardDropDocumentGlSmokeTest {
    @Override
    protected String route() {
        return "SCENE";
    }
    @Override
    protected boolean save() {
        return false;
    }
}
