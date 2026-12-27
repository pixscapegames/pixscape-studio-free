package games.pixscape.studio.service.gameobject;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** One project attachment per endpoint. Only workers take the rebuild lock. */
public final class GameObjectIndex {
    @FunctionalInterface
    interface Observation {
        Map<String, ModelStamp> read(GameObjectCatalog catalog) throws IOException;
    }

    private record Snapshot(long generation, Map<String, ModelStamp> stamps, List<GameObjectCatalog.Entry> entries) {}

    private final Object workers = new Object();
    private final Observation observation;
    private Snapshot published;
    private long generation;
    private String project;
    private boolean closed;

    public GameObjectIndex() {
        this(GameObjectCatalog::observe);
    }

    GameObjectIndex(Observation observation) {
        this.observation = observation;
    }

    public synchronized void invalidate() {
        generation++;
    }

    public synchronized void release() {
        generation++;
        project = null;
        published = null;
    }

    public synchronized void close() {
        closed = true;
        release();
    }

    /** Called on Studio before dispatch. A late worker cannot switch the current project back. */
    public synchronized long bind(String root) {
        if (!closed && !root.equals(project)) {
            release();
            project = root;
        }
        return generation;
    }

    public synchronized boolean current(String root, long ticket) {
        return !closed && root.equals(project) && generation == ticket;
    }

    private synchronized void check(long ticket) throws IOException {
        if (closed || project == null || generation != ticket) {
            throw new IOException("Catalog invalidated.");
        }
    }

    /** Explicit O(N) metadata check on every pass, including the independent post-queue check. */
    public List<GameObjectCatalog.Entry> read(long ticket) throws IOException {
        synchronized (workers) {
            Snapshot previous;
            String root;
            synchronized (this) {
                check(ticket);
                root = project;
                previous = published;
            }
            var catalog = new GameObjectCatalog(Path.of(root));
            var current = observation.read(catalog);
            Snapshot candidate;
            if (current == null) {
                // Invalidate the evidence as well, even if a subsequent fallback scan fails.
                synchronized (this) {
                    check(ticket);
                    published = null;
                }
                var entries = catalog.scan();
                check(ticket);
                return entries;
            } else if (previous != null && previous.stamps.equals(current)
                    && previous.entries.stream().noneMatch(entry -> entry.digest().isEmpty())) {
                candidate = previous.generation == ticket ? previous : new Snapshot(ticket, current, previous.entries);
            } else {
                var entries = catalog.refresh(current, previous == null ? Map.of() : previous.stamps,
                        previous == null ? List.of() : previous.entries);
                if (!current.equals(observation.read(catalog))) {
                    throw new IOException("Catalog changed during inspection.");
                }
                candidate = new Snapshot(ticket, current, entries);
            }
            synchronized (this) {
                check(ticket);
                published = candidate;
                return candidate.entries;
            }
        }
    }
}
