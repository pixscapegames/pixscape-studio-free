package games.pixscape.studio.scene;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.service.tiled.TiledAllocatorService;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class SceneAtlasPublicationTest {
    @Test
    public void latestRevisionIsAppliedOnceAndNeverRegresses() {
        var context = context(EditorDocumentType.SCENE);
        try {
            var calls = new AtomicInteger();
            context.attached();
            context.synchronizeAtlasPublication(3, calls::incrementAndGet);
            for (int i = 0; i < 50; i++) {
                context.detached();
                context.attached();
                context.synchronizeAtlasPublication(3, calls::incrementAndGet);
            }
            context.synchronizeAtlasPublication(2, calls::incrementAndGet);
            assertEquals(1, calls.get());
            context.synchronizeAtlasPublication(7, calls::incrementAndGet);
            assertEquals(2, calls.get());
            assertEquals(7, context.appliedAtlasPublicationRevision());
        } finally {
            context.dispose();
        }
    }

    @Test
    public void failedRebindRemainsPendingUntilSuccessfulRetry() {
        var context = context(EditorDocumentType.SCENE);
        try {
            context.attached();
            assertThrows(IllegalStateException.class, () -> context.synchronizeAtlasPublication(5, () -> {
                throw new IllegalStateException("Injected rebind failure");
            }));
            assertEquals(0, context.appliedAtlasPublicationRevision());
            var calls = new AtomicInteger();
            context.synchronizeAtlasPublication(5, calls::incrementAndGet);
            assertEquals(1, calls.get());
            assertEquals(5, context.appliedAtlasPublicationRevision());
        } finally {
            context.dispose();
        }
    }

    @Test
    public void inactiveAndGameObjectContextsNeverConsumeScenePublication() {
        var scene = context(EditorDocumentType.SCENE);
        var object = context(EditorDocumentType.GAME_OBJECT);
        try {
            Runnable foreign = () -> fail("A foreign or inactive World cannot be rebound");
            scene.synchronizeAtlasPublication(4, foreign);
            object.attached();
            object.synchronizeAtlasPublication(4, foreign);
            assertEquals(0, scene.appliedAtlasPublicationRevision());
            assertEquals(0, object.appliedAtlasPublicationRevision());
        } finally {
            scene.dispose();
            object.dispose();
        }
    }

    @Test
    public void replacementClearsAppliedRevisionAndDisposedContextCannotRebind() {
        var context = context(EditorDocumentType.SCENE);
        context.attached();
        context.synchronizeAtlasPublication(9, () -> {});
        context.resetForSceneReplacement(0);
        context.bindSceneIdentity("same-tag");
        assertEquals(0, context.appliedAtlasPublicationRevision());
        context.dispose();
        assertThrows(IllegalStateException.class,
                () -> context.synchronizeAtlasPublication(10, () -> fail("Disposed")));
    }

    private static SceneEditorContext context(EditorDocumentType type) {
        var context = new SceneEditorContext("same-tag", new StudioEditingModeService(), type);
        context.initializeWorld(new World(new WorldConfiguration()), new TiledAllocatorService(), null);
        return context;
    }
}
