package games.pixscape.studio.automation;

import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import org.junit.Test;

import static org.junit.Assert.*;

public class StudioImagesTest {
    private static final StudioAutomation.Page PAGE = new StudioAutomation.Page(0, 50);

    private final AssetMetaDatabase registry = new AssetMetaDatabase();
    private final StudioImages images = new StudioImages(() -> registry);

    @Test
    public void bothListsPageTheRegistryWithoutAProjectDirectory() {
        image("before");
        image("middle");
        image("tail");
        var page = new StudioAutomation.Page(1, 1);

        var standalone = images.assets(page);
        var placeable = images.placeableAssets("IMAGE", page);

        assertEquals(3, standalone.total());
        assertEquals(3, placeable.total());
        assertEquals(1, standalone.images().size());
        assertEquals(1, placeable.assets().size());
        assertEquals("middle", standalone.images().getFirst().name());
        assertEquals(standalone.images().getFirst().assetRef(), placeable.assets().getFirst().assetRef());
        assertEquals(0, images.placeableAssets("PARTICLE", page).total());
        var end = new StudioAutomation.Page(Integer.MAX_VALUE, 100);
        assertTrue(images.assets(end).images().isEmpty());
        assertTrue(images.placeableAssets(null, end).assets().isEmpty());
    }

    @Test
    public void hiddenAndUnsupportedEntriesAreExcludedBeforePaging() {
        registry.registerIfAbsent(AssetType.IMAGE, "internal", "orig/images/internal.png", AssetMeta.AssetScope.INTERNAL);
        registry.registerIfAbsent(AssetType.IMAGE, "unsupported", "orig/images/unused.webp", AssetMeta.AssetScope.USER);
        registry.registerIfAbsent(AssetType.IMAGE, "unsafe", "orig/images/../other.png", AssetMeta.AssetScope.USER);
        image("visible");

        assertEquals(1, images.assets(PAGE).total());
        assertEquals("visible", images.placeableAssets(null, PAGE).assets().getFirst().name());
        assertEquals(1, images.placeableAssets(null, PAGE).total());
    }

    @Test
    public void replacingTheRegistryContentsCannotTransferAReferenceEvenWithIdenticalPaths() {
        var original = image("same");
        String ref = images.assets(PAGE).images().getFirst().assetRef();
        var replacement = AssetMetaDatabase.fromSnapshotJson(registry.toSnapshotJson());

        registry.replaceStateFrom(replacement);

        assertNotSame(original, registry.findById(original.id()));
        assertEquals("INVALID_REFERENCE", assertThrows(StudioAutomation.Failure.class,
                () -> images.identify(ref, true)).getMessage());
        assertNotEquals(ref, images.assets(PAGE).images().getFirst().assetRef());
    }

    @Test
    public void aProjectionFailureCannotSilentlyRemoveAnEntryEvenOutsideThePage() {
        image("first");
        registry.registerIfAbsent(AssetType.IMAGE, "invalid/", "orig/images/last.png", AssetMeta.AssetScope.USER);
        var page = new StudioAutomation.Page(0, 1);

        assertThrows(IllegalArgumentException.class, () -> images.assets(page));
        assertThrows(IllegalArgumentException.class, () -> images.placeableAssets(null, page));
    }

    @Test
    public void anUnavailableRegistryIsNotAnEmptyCatalogue() {
        var unavailable = new StudioImages(() -> null);

        assertEquals("BUSY", assertThrows(StudioAutomation.Failure.class, () -> unavailable.assets(PAGE)).getMessage());
        assertEquals("BUSY", assertThrows(StudioAutomation.Failure.class,
                () -> unavailable.placeableAssets(null, PAGE)).getMessage());
    }

    private AssetMeta image(String name) {
        return registry.registerIfAbsent(AssetType.IMAGE, name, "orig/images/" + name + ".png", AssetMeta.AssetScope.USER);
    }
}
