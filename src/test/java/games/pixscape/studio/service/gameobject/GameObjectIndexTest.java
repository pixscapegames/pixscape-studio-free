package games.pixscape.studio.service.gameobject;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.event.EventFlow;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class GameObjectIndexTest {
    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private Path project() throws IOException {
        return Files.createDirectory(folder.newFolder().toPath().resolve("same"));
    }

    private Path model(Path root, String name) throws IOException {
        var dir = Files.createDirectories(root.resolve("gameobjects"));
        return Files.writeString(dir.resolve(name + ".gameobject"), "abc");
    }

    @Test
    public void deferredPublicationSignalsKeepTheirOriginalProject() throws Exception {
        Path first = project();
        Path second = project();
        var source = new FileHandle(model(first, "Twin").toFile());
        model(second, "Twin");
        var events = EventFlow.i();
        var saves = new ArrayList<EventFlow.GameObjectSaved>();
        var changes = new ArrayList<EventFlow.GameObjectsChanged>();
        EventFlow.Listener<EventFlow.GameObjectSaved> saved = saves::add;
        EventFlow.Listener<EventFlow.GameObjectsChanged> changed = changes::add;
        events.flush();
        events.subscribe(EventFlow.GameObjectSaved.class, saved);
        events.subscribe(EventFlow.GameObjectsChanged.class, changed);
        try {
            GameObjectAssetService.published(source);
            assertTrue(saves.isEmpty());
            events.flush();
            assertEquals(1, saves.size());
            assertEquals(1, changes.size());
            assertTrue(changes.getFirst().saved());
            assertTrue(saves.getFirst().appliesTo(first.toString()));
            assertTrue(changes.getFirst().appliesTo(first.toString()));
            assertFalse(saves.getFirst().appliesTo(second.toString()));
            assertFalse(changes.getFirst().appliesTo(second.toString()));
            assertTrue(new EventFlow.GameObjectsChanged(0).appliesTo(second.toString()));
        } finally {
            events.unsubscribe(EventFlow.GameObjectSaved.class, saved);
            events.unsubscribe(EventFlow.GameObjectsChanged.class, changed);
        }
    }

    @Test
    public void observationDetectsExternalChangesWithoutNotificationsAndIgnoresPreviews() throws Exception {
        Path root = project();
        var index = new GameObjectIndex();
        long ticket = index.bind(root.toString());
        assertTrue(index.read(ticket).isEmpty());
        assertFalse(Files.exists(root.resolve("gameobjects")));
        var file = model(root, "first");
        var old = index.read(ticket);
        var catalog = new GameObjectCatalog(root);
        boolean observed = catalog.observe() != null;
        Files.writeString(file.resolveSibling("first.preview.png"), "preview");
        if (observed) {
            assertSame(old, index.read(ticket));
        }
        var originalTime = Files.getLastModifiedTime(file);
        Files.writeString(file, "xyz");
        Files.setLastModifiedTime(file, originalTime);
        assertThrows(IOException.class, () -> new GameObjectCatalog(root).detail(old.getFirst()));
        var edited = index.read(ticket);
        assertNotEquals(old, edited);
        index.invalidate();
        index.invalidate();
        assertThrows(IOException.class, () -> index.read(ticket));
        assertEquals(edited, index.read(index.bind(root.toString())));
        var replacement = model(root, "other");
        Files.move(replacement, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        assertNotEquals(edited, index.read(index.bind(root.toString())));
        var parent = file.getParent();
        Files.move(parent, root.resolve("away"));
        assertTrue(index.read(index.bind(root.toString())).isEmpty());
        model(root, "new");
        assertEquals("new", index.read(index.bind(root.toString())).getFirst().name());
    }

    @Test
    public void unobservableDirectoryUsesFreshBytesAndRecoversAfterFailure() throws Exception {
        var step = new AtomicInteger();
        var index = new GameObjectIndex(catalog -> switch (step.incrementAndGet()) {
            case 1 -> throw new IOException("injected observation failure");
            case 2, 3 -> null;
            default -> catalog.observe();
        });
        var root = project();
        var file = model(root, "x");
        long ticket = index.bind(root.toString());
        assertThrows(IOException.class, () -> index.read(ticket));
        var first = index.read(ticket);
        var time = Files.getLastModifiedTime(file);
        Files.writeString(file, "xyz");
        Files.setLastModifiedTime(file, time);
        assertNotEquals(first, index.read(ticket));
        assertEquals(new GameObjectCatalog(root).scan(), index.read(ticket));
    }

    @Test
    public void invalidationDuringLoadCannotPublishAnOldGeneration() throws Exception {
        race(false);
    }

    @Test
    public void homonymousProjectSwitchDiscardsTheOldBuild() throws Exception {
        race(true);
    }

    private void race(boolean switchProject) throws Exception {
        Path root = project();
        Path next = switchProject ? project() : root;
        Path file = model(root, "one");
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        var index = new GameObjectIndex(catalog -> {
            var state = catalog.observe();
            if (first.getAndSet(false)) {
                entered.countDown();
                try {
                    assertTrue(resume.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    throw new IOException(interrupted);
                }
            }
            return state;
        });
        long old = index.bind(root.toString());
        try (var pool = Executors.newFixedThreadPool(2)) {
            var pending = pool.submit(() -> index.read(old));
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                if (!switchProject) {
                    Files.delete(file);
                    index.invalidate();
                }
                model(next, "two");
                index.bind(next.toString());
            } finally {
                resume.countDown();
            }
            assertTrue(assertThrows(ExecutionException.class, pending::get).getCause() instanceof IOException);
            long current = index.bind(next.toString());
            assertEquals("two", index.read(current).getFirst().name());
            assertThrows(IOException.class, () -> index.read(old));
            index.close();
            assertThrows(IOException.class, () -> index.read(current));
        }
    }

    @Test
    public void simultaneousReadersShareOneOrderedSnapshot() throws Exception {
        var root = project();
        model(root, "Berry");
        model(root, "apple");
        model(root, "Apricot");
        var view = new GameObjectCatalog(root);
        var reference = view.scan();
        var index = new GameObjectIndex();
        long ticket = index.bind(root.toString());
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var readers = new ArrayList<java.util.concurrent.Future<List<GameObjectCatalog.Entry>>>();
            for (int i = 0; i < 8; i++) {
                readers.add(pool.submit(() -> {
                    gate.await();
                    return index.read(ticket);
                }));
            }
            gate.countDown();
            var snapshot = readers.getFirst().get();
            boolean observed = view.observe() != null;
            for (var reader : readers) {
                assertEquals(reference, reader.get());
                if (observed) {
                    assertSame(snapshot, reader.get());
                }
            }
        }
        index.release();
        assertThrows(IOException.class, () -> index.read(ticket));
        Files.move(root, root.resolveSibling("closed"));
    }

    @Test
    public void deletionSignalsTheModelEvenWhenPreviewDeletionFails() throws Exception {
        var root = project();
        var file = model(root, "gone");
        var calls = new AtomicInteger();
        EventFlow.Listener<EventFlow.GameObjectsChanged> listener = ignored -> calls.incrementAndGet();
        var events = EventFlow.i();
        events.subscribe(EventFlow.GameObjectsChanged.class, listener);
        try {
            var preview = new FileHandle(model(root, "unrelated").toFile()) {
                @Override
                public boolean delete() {
                    throw new IllegalStateException("preview unavailable");
                }
            };
            var item = new GameObjectAssetItem("gone", new FileHandle(file.toFile()), preview);
            assertThrows(IllegalStateException.class, () -> new GameObjectBrowserService().deleteGameObject(item));
            assertFalse(Files.exists(file));
            events.flush();
            assertTrue(calls.get() > 0);
        } finally {
            events.unsubscribe(EventFlow.GameObjectsChanged.class, listener);
        }
    }

    @Test
    public void retainedEntriesStillCountTowardsTheAggregateLimit() throws Exception {
        var root = project();
        var block = new byte[4 * 1024 * 1024];
        for (int i = 0; i < 8; i++) {
            Files.write(model(root, "file" + i), block);
        }
        var index = new GameObjectIndex();
        long ticket = index.bind(root.toString());
        assertEquals(8, index.read(ticket).size());
        var extra = model(root, "extra");
        assertThrows(GameObjectInspection.Limit.class, () -> index.read(ticket));
        Files.delete(extra);
        assertEquals(8, index.read(ticket).size());
    }

    @Test
    public void rejectsTooManyModelsAndRecoversAfterRemoval() throws Exception {
        var root = project();
        for (int i = 0; i < 1024; i++) {
            model(root, "file" + i);
        }
        var index = new GameObjectIndex();
        long ticket = index.bind(root.toString());
        var extra = model(root, "extra");
        assertThrows(GameObjectInspection.Limit.class, () -> index.read(ticket));
        Files.delete(extra);
        assertEquals(1024, index.read(ticket).size());
    }
}
