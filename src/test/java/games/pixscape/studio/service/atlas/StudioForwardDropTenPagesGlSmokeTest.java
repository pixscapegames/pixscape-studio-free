package games.pixscape.studio.service.atlas;

/** A separate test class gives this native application its own Gradle worker process. */
public class StudioForwardDropTenPagesGlSmokeTest extends StudioForwardDropGlSmokeTest {
    @Override
    protected int pages() {
        return 10;
    }
}
