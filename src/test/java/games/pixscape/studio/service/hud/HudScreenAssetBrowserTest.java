package games.pixscape.studio.service.hud;

import com.badlogic.gdx.files.FileHandle;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class HudScreenAssetBrowserTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void discoversOnlyHudScreenAssetsInStableOrder() throws Exception {
        FileHandle root = new FileHandle(temporary.newFolder());
        root.child("hud/zeta.hudscreen").writeString("{}", false);
        root.child("hud/alpha.hudscreen").writeString("{}", false);
        root.child("hud/ignore.json").writeString("{}", false);
        var assets = HudScreenAssetBrowser.scan(root);
        Assert.assertEquals(2, assets.size);
        Assert.assertEquals("hud/alpha", assets.get(0).path);
        Assert.assertEquals("hud/zeta", assets.get(1).path);
    }

    @Test
    public void catalogUsesBrowserOrderWithoutDecodingDocumentsOrResortingWarmPages() throws Exception {
        FileHandle root = new FileHandle(temporary.newFolder());
        var path = root.file().toPath();
        var empty = HudScreenCatalog.read(path, null, () -> {});
        Assert.assertTrue(empty.names().isEmpty());
        for (String name : java.util.List.of("z", "z!", "alpha", "A", "B.12", "étoile", "2 - HUD")) {
            root.child("hud/" + name + ".hudscreen").writeString("not a descriptor", false);
        }
        var listing = HudScreenCatalog.read(path, empty, () -> {});
        var expected = new java.util.ArrayList<String>();
        for (var entry : HudScreenAssetBrowser.scan(root)) {
            expected.add(entry.path.substring(4));
        }
        Assert.assertEquals(expected, listing.names());
        Assert.assertTrue(listing.contains("étoile"));
        Assert.assertFalse(listing.contains("unlisted"));
        Assert.assertSame(listing, HudScreenCatalog.read(path, listing, () -> {}));
        root.child("hud/alpha.hudscreen").writeString("changed", false);
        var replacement = HudScreenCatalog.read(path, listing, () -> {});
        Assert.assertNotSame(listing, replacement);
        Assert.assertEquals(listing.names(), replacement.names());
        Assert.assertTrue(root.child("hud/alpha.hudscreen").delete());
        Assert.assertFalse(HudScreenCatalog.read(path, replacement, () -> {}).contains("alpha"));
    }
}
