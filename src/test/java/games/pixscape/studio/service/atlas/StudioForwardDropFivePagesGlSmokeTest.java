package games.pixscape.studio.service.atlas;

/** A separate test class gives this native application its own Gradle worker process. */
public class StudioForwardDropFivePagesGlSmokeTest extends StudioForwardDropGlSmokeTest {
    @Override
    protected int pages() {
        return 5;
    }
}
