package games.pixscape.studio.service;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.io.StudioFs;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class SceneServiceSaveAtlasRepackSkipTest {

    @Test
    public void saveDoesNotTrustAnUnownedDescriptorOrLegacyMarker() throws Exception {
        FileHandle root = studioDir();
        var atlas = root.child(StudioFs.DIR_ATLASES).child("scene.atlas");
        atlas.writeString("scene.png\nsize: 2048,2048\n", false);
        var service = new games.pixscape.studio.service.atlas.AtlasStudioService(null);
        try {
            assertFalse(SceneService.hasUsableSceneAtlas(root, "scene", service));
            root.child("atlases/input/scene/.repack-required").writeString("", false);
            assertTrue(games.pixscape.studio.service.atlas.AtlasStudioService.isRepackRequired(root, "scene"));
            assertNull(service.inputService().publishedPlan(root, "scene"));
        } finally {
            service.disposeAsyncPack();
        }
    }

    private static FileHandle studioDir() throws Exception {
        Path path = Files.createTempDirectory("scene-service-save-atlas-skip");
        return new FileHandle(path.toFile());
    }
}
