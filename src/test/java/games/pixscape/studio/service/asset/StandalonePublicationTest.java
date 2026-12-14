package games.pixscape.studio.service.asset;

import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.runtime.service.TextureRegistry;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import org.junit.Test;

import java.util.Set;

import static org.junit.Assert.*;

public class StandalonePublicationTest {
    private static final class Image extends Texture {
        boolean disposed;

        @Override
        public int getWidth() {
            return 16;
        }

        @Override
        public int getHeight() {
            return 16;
        }

        @Override
        public void setFilter(TextureFilter min, TextureFilter mag) {
        }

        @Override
        public void dispose() {
            disposed = true;
        }
    }

    private static TextureAtlas asset(Image texture, int id) {
        TextureAtlas atlas = new TextureAtlas();
        TextureAtlas.AtlasRegion region = new TextureAtlas.AtlasRegion(texture, 0, 0, 16, 16);
        region.index = -1;
        region.name = "tile__a" + id;
        atlas.getRegions().add(region);
        return atlas;
    }

    @Test
    public void fallbackSurvivesFailedCandidateAndYieldsToEachPublication() {
        AssetMetaDatabase db = new AssetMetaDatabase();
        int id = db.registerIfAbsent(AssetType.TILE, "tiles/tile", "orig/tile.png", AssetMeta.AssetScope.USER).id();
        Image standalone = new Image(), oldPage = new Image(), newPage = new Image();
        AtlasRuntimeService service = new AtlasRuntimeService();
        StudioAssetVisualResolver resolver = new StudioAssetVisualResolver(service, db::findById,
                new StudioAssetVisualResolver.StandaloneAssetAccess() {
                    @Override
                    public Texture resolveTexture(String path) {
                        assertEquals("orig/tile.png", path);
                        return standalone;
                    }

                    @Override
                    public String[] listPngFramePaths(String path) {
                        throw new AssertionError(path);
                    }
                });
        try {
            service.markPublicationPending("scene");
            assertSame(standalone, resolver.resolveFirst(id, "scene").texture());
            int handle = TextureRegistry.findHandle(standalone);
            assertTrue(handle > 1);
            service.loadBorrowed("scene", asset(oldPage, id));
            assertSame(oldPage, resolver.resolveFirst(id, "scene").texture());
            var old = service.resolveCached(id, "scene");
            resolver.invalidateImportedPixels(Set.of(id));
            service.markPublicationPending("scene");
            assertSame(standalone, resolver.resolveFirst(id, "scene").texture());
            assertThrows(IllegalStateException.class, () -> service.loadBorrowed("scene", asset(newPage, 0)));
            assertSame(standalone, resolver.resolveFirst(id, "scene").texture());
            assertTrue(service.isCurrent("scene", old));
            assertTrue(service.isPublicationPending("scene"));
            service.loadBorrowed("scene", asset(newPage, id));
            assertFalse(old.isCurrent());
            assertSame(newPage, resolver.resolveFirst(id, "scene").texture());
            assertNull(service.bundle("scene"));
            assertSame(standalone, TextureRegistry.getByHandle(handle));
            service.unload("scene");
            assertSame(standalone, resolver.resolveFirst(id, "scene").texture());
            assertFalse(standalone.disposed || oldPage.disposed || newPage.disposed);
        } finally {
            service.unloadAll();
            TextureRegistry.release(standalone);
            TextureRegistry.release(oldPage);
            TextureRegistry.release(newPage);
        }
    }
}
