package games.pixscape.studio.automation;

import games.pixscape.studio.asset.AssetType;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class StudioImagesTest {
    @Rule
    public TemporaryFolder project = new TemporaryFolder();

    @Test
    public void pageBoundsAndTotalCountOnlyAvailableSources() throws IOException {
        project.newFile("first.png");
        project.newFolder("wrong-kind.png");
        project.newFile("second.png");
        project.newFile("last.png");
        var listing = listing(1, List.of(image(1, "missing.png"), image(2, "first.png"),
                image(3, "wrong-kind.png"), image(4, "second.png"), image(5, "last.png")));

        var page = listing.load();

        assertEquals(3, page.total());
        assertEquals(List.of(4), page.sources().stream().map(StudioImages.Source::id).toList());
    }

    @Test
    public void emptyPageBecomesPopulatedWhenAnEarlierSourceAppears() throws IOException {
        var last = project.newFile("last.png").toPath();
        var listing = listing(1, List.of(image(1, "first.png"), image(2, "last.png")));
        var end = listing.load();
        assertEquals(1, end.total());
        assertTrue(end.sources().isEmpty());

        project.newFile("first.png");
        var page = listing.load();
        assertEquals(2, page.total());
        assertEquals(2, page.sources().getFirst().id());

        Files.writeString(last, "changed");
        var refreshed = listing.load();
        assertEquals(7L, refreshed.sources().getFirst().size());
        assertEquals(0L, page.sources().getFirst().size());
    }

    private StudioImages.Listing listing(int offset, List<StudioImages.Item> items) {
        return new StudioImages.Listing(project.getRoot().getPath(), null, false,
                new StudioAutomation.Page(offset, 1), items);
    }

    private static StudioImages.Item image(int id, String path) {
        return new StudioImages.Item(id, AssetType.IMAGE, path, path, path, path);
    }
}
