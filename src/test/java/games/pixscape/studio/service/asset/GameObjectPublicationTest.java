package games.pixscape.studio.service.asset;

import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.studio.service.gameobject.GameObjectCatalog;
import games.pixscape.studio.service.gameobject.GameObjectIndex;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

import static org.junit.Assert.*;

public class GameObjectPublicationTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    private static GameObjectCatalog.Encoded model() {
        var asset = new GameObjectAsset();
        asset.rootSourceEntityId = 1;
        var root = new GameObjectAsset.GameObjectEntityData();
        root.sourceEntityId = 1;
        root.gameObject = new GameObjectAsset.GameObjectData();
        root.transform = new GameObjectAsset.TransformData();
        root.transform.scaleX = root.transform.scaleY = 1;
        root.identity = new GameObjectAsset.IdentityData();
        root.identity.name = "Mage";
        asset.entities.add(root);
        return GameObjectCatalog.encode(asset);
    }

    private GameObjectPublication.Proof preview(String name) throws IOException {
        return GameObjectPublication.preview(temp.getRoot().toPath(), name, model(), new ModelResources("", List.of()));
    }

    @Test
    public void previewIsReadOnlyAndCommittedModelSurvivesReopening() throws Exception {
        var index = new GameObjectIndex();
        var ticket = index.bind(temp.getRoot().toString());
        assertTrue(index.read(ticket).isEmpty());
        var proof = preview("Mage");
        assertFalse(Files.exists(proof.target().getParent()));
        try (var stage = new GameObjectPublication(proof, model().bytes())) {
            var entry = stage.publish(() -> {}, () -> {});
            assertTrue(stage.committed());
            index.invalidate();
            assertEquals(List.of(entry), index.read(index.bind(temp.getRoot().toString())));
            assertEquals(model().model(), new GameObjectCatalog(proof.project()).detail(entry));
            assertThrows(IllegalStateException.class, () -> stage.publish(() -> {}, () -> {}));
        }
        assertThrows(IOException.class, () -> preview("MAGE"));
        assertArrayEquals(model().bytes(), Files.readAllBytes(proof.target()));
    }

    @Test
    public void simpleNamesOnlyAndNoOrphanPreviewReplacement() throws Exception {
        for (String value : List.of("CON", "LPT1", "..", " test", "test ", "A.B", "A/B", "C:\\test",
                "Mage.gameobject", "NUL", "a__a123", "A".repeat(121), "a:b", "Ａ")) {
            assertThrows(value, IllegalArgumentException.class, () -> preview(value));
        }
        GameObjectPublication.validateName("Mâge 1");
        var dir = temp.newFolder("gameobjects").toPath();
        var path = Files.writeString(dir.resolve("MAGE.preview.png"), "original");
        assertThrows(IOException.class, () -> preview("Mage"));
        assertEquals("original", Files.readString(path));
    }

    @Test(timeout = 10000)
    public void exactlyOneOfTwoStagedCandidatesWins() throws Exception {
        temp.newFolder("gameobjects");
        var proof = preview("Car");
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            java.util.concurrent.Callable<Boolean> attempt = () -> {
                try (var stage = new GameObjectPublication(proof, model().bytes())) {
                    gate.await();
                    stage.publish(() -> {}, () -> {});
                    return true;
                } catch (IOException conflict) {
                    return false;
                }
            };
            var first = pool.submit(attempt);
            var second = pool.submit(attempt);
            assertNotEquals(first.get(), second.get());
        }
        assertArrayEquals(model().bytes(), Files.readAllBytes(proof.target()));
    }

    @Test
    public void revocationAndCompetitorDuringAuthorizationCannotCommit() throws Exception {
        temp.newFolder("gameobjects");
        var proof = preview("Car");
        try (var stage = new GameObjectPublication(proof, model().bytes())) {
            assertThrows(SecurityException.class, () -> stage.publish(() -> {
                throw new SecurityException();
            }, () -> {}));
        }
        assertFalse(Files.exists(proof.target()));
        try (var stage = new GameObjectPublication(proof, model().bytes())) {
            assertThrows(IOException.class, () -> stage.publish(() -> {
                try {
                    Files.writeString(proof.target(), "other");
                } catch (IOException failure) {
                    throw new AssertionError(failure);
                }
            }, () -> {}));
        }
        assertEquals("other", Files.readString(proof.target()));
    }

    @Test
    public void lastMomentCompetitorCannotBeReplaced() throws Exception {
        var proof = preview("Race");
        try (var stage = new GameObjectPublication(proof, model().bytes())) {
            assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> stage.publish(() -> {}, () -> {
                try {
                    Files.writeString(proof.target(), "other", java.nio.file.StandardOpenOption.CREATE_NEW);
                } catch (IOException failure) {
                    throw new AssertionError(failure);
                }
            }));
            assertFalse(stage.committed());
        }
        assertEquals("other", Files.readString(proof.target()));
    }

    @Test
    public void cleanupPreservesIdenticalReplacement() throws Exception {
        var proof = preview("Car");
        var stage = new GameObjectPublication(proof, model().bytes());
        Path file;
        try (var files = Files.list(proof.project())) {
            file = files.findFirst().orElseThrow();
        }
        var attrs = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class);
        Files.move(file, proof.project().resolve("retired"));
        Files.write(file, model().bytes());
        Files.setLastModifiedTime(file, attrs.lastModifiedTime());
        if (java.io.File.separatorChar == '\\') {
            Files.setAttribute(file, "basic:creationTime", attrs.creationTime());
        }
        assertThrows(ImageImportSource.Rejected.class, stage::close);
        assertArrayEquals(model().bytes(), Files.readAllBytes(file));
    }

    @Test
    public void cleanupPreservesForeignTemporaryEvenWithSameLengthAndDate() throws Exception {
        var proof = preview("Car");
        var stage = new GameObjectPublication(proof, model().bytes());
        Path file;
        try (var files = Files.list(proof.project())) {
            file = files.findFirst().orElseThrow();
        }
        var modified = Files.getLastModifiedTime(file);
        var bytes = Files.readAllBytes(file);
        bytes[0]++;
        Files.write(file, bytes);
        Files.setLastModifiedTime(file, modified);
        assertThrows(ImageImportSource.Rejected.class, () -> stage.publish(() -> {}, () -> {}));
        assertThrows(ImageImportSource.Rejected.class, stage::close);
        assertArrayEquals(bytes, Files.readAllBytes(file));
        assertFalse(Files.exists(proof.target()));
    }
}
