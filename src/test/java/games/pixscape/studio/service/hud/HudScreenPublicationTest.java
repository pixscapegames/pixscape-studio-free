package games.pixscape.studio.service.hud;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.document.HudScreenEditorDocument;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class HudScreenPublicationTest {
    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void previewIsDetachedAndBothNativeAndStrictWritersPublishIdenticalBytes() throws Exception {
        var nativeRoot = new FileHandle(temporary.newFolder());
        var root = temporary.newFolder().toPath();
        var plan = HudScreenPublication.preview(root, "Pause", () -> {});
        assertFalse(Files.exists(root.resolve("hud")));
        assertEquals(plan, HudScreenPublication.preview(root, "Pause", () -> {}));
        HudScreenPublication.publish(plan, () -> {}, () -> {});
        new HudScreenAssetAuthoringService().create(nativeRoot, "hud/Pause");
        for (String file : List.of("hud/Pause.hudscreen", "hud/Pause.json")) {
            assertArrayEquals(nativeRoot.child(file).readBytes(), Files.readAllBytes(root.resolve(file)));
        }
        var doc = new HudDocumentPersistenceService().load(nativeRoot, plan.id()).document();
        var cell = doc.root.table.rows.getFirst().cells.getFirst();
        assertEquals("cell-1", cell.id);
        assertNull(cell.content);
        assertTrue(cell.constraints.expandX && cell.constraints.expandY);
        assertThrows(IllegalArgumentException.class, () -> HudScreenPublication.preview(root, "PAUSE", () -> {}));
    }

    @Test
    public void rejectsPathsAliasesAndDocumentReservedByAnotherDescriptor() throws Exception {
        var root = temporary.newFolder().toPath();
        for (var name : List.of("dir/foo", "..", "hud\\Bar", "foo.json", "x.HUDSCREEN", "Pause ", "LPT1", "Ｐause")) {
            assertThrows(name, IllegalArgumentException.class, () -> HudScreenPublication.preview(root, name, () -> {}));
        }
        var file = new FileHandle(root.toFile());
        var service = new HudScreenAssetAuthoringService();
        String id = service.create(file, "Other");
        var loaded = new HudDocumentPersistenceService().load(file, id);
        var descriptor = root.resolve("hud/Other.hudscreen");
        Files.writeString(descriptor, Files.readString(descriptor).replace("Other.json", "pause.json"));
        assertThrows(IllegalArgumentException.class, () -> service.create(file, "Pause"));
        assertFalse(Files.exists(root.resolve("hud/Pause.json")));
        try (var tab = new HudScreenEditorDocument(id, "Other", loaded.asset(), loaded.document())) {
            Files.delete(descriptor);
            Files.delete(root.resolve("hud/Other.json"));
            assertThrows(IllegalArgumentException.class, () -> service.create(file, "other", List.of(tab)));
            assertFalse(Files.exists(descriptor));
        }
    }

    @Test
    public void lastGuardRevocationCompensatesOnlyOurUnsharedJson() throws Exception {
        var root = temporary.newFolder().toPath();
        var proof = HudScreenPublication.preview(root, "Pause", () -> {});
        var calls = new AtomicInteger();
        assertThrows(IllegalStateException.class, () -> HudScreenPublication.publish(proof, () -> {
            if (calls.incrementAndGet() == 3) {
                assertTrue(Files.exists(root.resolve("hud/Pause.json")));
                throw new IllegalStateException("Revoked");
            }
        }, () -> {}));
        assertEquals(3, calls.get());
        try (var remaining = Files.list(root.resolve("hud"))) {
            assertEquals(0, remaining.count());
        }
    }
}
