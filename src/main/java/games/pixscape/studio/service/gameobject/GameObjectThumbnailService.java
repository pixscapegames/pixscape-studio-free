package games.pixscape.studio.service.gameobject;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Texture;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Explicit derived-resource queue, owned by the application. Navigation only registers interest.
 * A single worker owns saved-input inspection and PNG encoding; update() owns all GL and publication.
 * One pipeline job at a time bounds readback memory and permits at most one capture per update/frame.
 * Entries and reverse dependencies are indexed; only navigation/mutation boundaries schedule inspection.
 */
public final class GameObjectThumbnailService implements AutoCloseable {
    @FunctionalInterface
    interface Capturer {
        Capture capture(FileHandle project, GameObjectThumbnailInputs inputs);
    }

    record Capture(GameObjectPreviewCapture.Pixels pixels, long setupNanos) {
    }

    public record Metrics(long captures, long captureNanos, long maxCaptureNanos, long setupNanos,
                          long maxSetupNanos, long workerNanos, long published, long failed,
                          long textureBytes, long peakTextureBytes) {
    }

    private static final class Entry {
        final FileHandle source;
        final FileHandle preview;
        final Map<Object, Consumer<FileHandle>> listeners = new LinkedHashMap<>();
        final Set<Object> visibleOwners = new HashSet<>();
        volatile long generation;
        boolean force;
        final Set<Integer> invalidatedIds = new HashSet<>();
        boolean queued;
        String failedSignature;
        Set<Integer> dependencies = Set.of();
        GameObjectThumbnailPng.Status status = GameObjectThumbnailPng.Status.MISSING;

        Entry(FileHandle source, FileHandle preview) {
            this.source = source;
            this.preview = preview;
        }
    }

    private record Job(long projectGeneration, long generation, FileHandle project, Entry entry,
                       boolean force, Set<Integer> invalidatedIds) {
    }

    private record Completion(Job job, GameObjectThumbnailInputs inputs,
                              GameObjectThumbnailPng.Inspection inspection, Path temporary,
                              Throwable failure, long workerNanos, String previewStamp) {
        Completion(Job job, GameObjectThumbnailInputs inputs, GameObjectThumbnailPng.Inspection inspection,
                   Path temporary, Throwable failure, long workerNanos) {
            this(job, inputs, inspection, temporary, failure, workerNanos, "");
        }
    }

    private final ExecutorService worker;
    private final Capturer capturer;
    private final GameObjectThumbnailInputs.Reader reader = new GameObjectThumbnailInputs.Reader();
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final Map<Integer, Set<Entry>> dependents = new HashMap<>();
    private final LinkedHashSet<Entry> visible = new LinkedHashSet<>();
    private final LinkedHashSet<Entry> pending = new LinkedHashSet<>();
    private final ConcurrentLinkedQueue<Completion> completions = new ConcurrentLinkedQueue<>();
    private final EventFlow.SubscriptionScope subscriptions;
    private final ThumbnailTextures textures = new ThumbnailTextures();
    private final GameObjectPreviewCapture.Session captureSession = new GameObjectPreviewCapture.Session();
    private FileHandle project;
    private Job running;
    private boolean runningInspected;
    private volatile long projectGeneration;
    private volatile boolean closed;
    private long captures, captureNanos, maxCaptureNanos, setupNanos, maxSetupNanos, workerNanos, published, failed;

    public GameObjectThumbnailService(java.util.function.Supplier<AtlasRuntimeService> atlases) {
        this(Executors.newSingleThreadExecutor(action -> {
            Thread thread = new Thread(action, "game-object-thumbnails");
            thread.setDaemon(true);
            return thread;
        }), null, atlases);
    }

    GameObjectThumbnailService(ExecutorService worker, Capturer capturer) {
        this(worker, capturer, null);
    }

    private GameObjectThumbnailService(ExecutorService worker, Capturer capturer,
                                       java.util.function.Supplier<AtlasRuntimeService> atlases) {
        this.worker = worker;
        this.capturer = capturer != null ? capturer : (project, inputs) -> {
            textures.begin(project, inputs);
            var visuals = new StudioAssetVisualResolver(atlases.get(), inputs.database::findById, textures);
            GameObjectPreviewCapture capture = null;
            try {
                capture = captureSession.capture(inputs.asset, project, inputs.database, atlases.get(), visuals);
                return new Capture(capture.readPixels(), capture.setupNanos());
            } finally {
                if (capture != null) {
                    capture.dispose();
                }
                textures.trim();
            }
        };
        subscriptions = EventFlow.i().newSubscriptionScope(() -> !closed);
        subscriptions.run(() -> {
            EventFlow.i().subscribe(EventFlow.GameObjectSaved.class, event -> saved(event.file()));
            EventFlow.i().subscribe(EventFlow.GameObjectsChanged.class, event -> {
                if (!event.saved()) {
                    recheckKnown();
                }
            });
            EventFlow.i().subscribe(EventFlow.AssetVisualsChanged.class, event -> invalidate(event.assetIds()));
        });
    }

    /** Called at project activation/closure, before any project-owned GPU caches can be released. */
    public void bindProject(FileHandle next) {
        if (closed || java.util.Objects.equals(path(project), path(next))) {
            return;
        }
        projectGeneration++;
        project = next;
        entries.clear();
        dependents.clear();
        pending.clear();
        visible.clear();
        running = null;
        discardCompletions();
        captureSession.dispose();
        textures.close();
    }

    private static String path(FileHandle file) {
        return file == null ? null : file.path();
    }

    private boolean belongs(FileHandle source) {
        return project != null && path(source.parent().parent()).equals(path(project));
    }

    /** O(1), no filesystem reads or capture. The owner releases its registration when its tile is replaced. */
    public void watch(FileHandle source, FileHandle preview, Object owner, Consumer<FileHandle> available) {
        if (closed || !belongs(source)) {
            return;
        }
        Entry entry = entries.computeIfAbsent(path(source), ignored -> new Entry(source, preview));
        entry.listeners.put(owner, available);
        enqueue(entry, false);
    }

    public void unwatch(FileHandle source, Object owner) {
        Entry entry = entries.get(path(source));
        if (entry != null) {
            entry.listeners.remove(owner);
            entry.visibleOwners.remove(owner);
            prioritize(entry);
        }
    }

    public void setVisible(FileHandle source, Object owner, boolean isVisible) {
        Entry entry = entries.get(path(source));
        if (entry == null) {
            return;
        }
        boolean changed = isVisible ? entry.visibleOwners.add(owner) : entry.visibleOwners.remove(owner);
        if (changed) {
            prioritize(entry);
        }
    }

    public void regenerate(FileHandle source, FileHandle preview) {
        if (!closed && belongs(source)) {
            enqueue(entries.computeIfAbsent(path(source), ignored -> new Entry(source, preview)), true);
        }
    }

    private void saved(FileHandle source) {
        if (belongs(source)) {
            // Save supersedes in-flight work, but custom previews remain protected.
            Entry entry = entries.computeIfAbsent(path(source), ignored -> new Entry(source,
                    source.sibling(source.nameWithoutExtension() + ".preview.png")));
            entry.generation++;
            entry.failedSignature = null;
            enqueue(entry, false);
        }
    }

    private void recheckKnown() {
        for (Entry entry : entries.values()) {
            enqueue(entry, false);
        }
    }

    public void invalidate(Set<Integer> assetIds) {
        Set<Entry> affected = new HashSet<>();
        for (int id : assetIds) {
            Set<Entry> matches = dependents.get(id);
            if (matches != null) {
                affected.addAll(matches);
            }
        }
        // A newly inspected job has not published its reverse index yet.
        if (running != null && !runningInspected) {
            affected.add(running.entry);
        }
        for (Entry entry : affected) {
            entry.generation++;
            entry.failedSignature = null;
            entry.invalidatedIds.addAll(assetIds);
            if (running != null && running.entry == entry) {
                entry.force |= running.force;
            }
            enqueue(entry, false);
        }
    }

    private void enqueue(Entry entry, boolean force) {
        if (force) {
            entry.generation++;
            entry.force = true;
            entry.failedSignature = null;
        } else if (running != null && running.entry == entry && running.generation == entry.generation) {
            return;
        }
        entry.queued = true;
        pending.add(entry);
        prioritize(entry);
    }

    private void prioritize(Entry entry) {
        if (entry.queued && !entry.visibleOwners.isEmpty()) {
            visible.add(entry);
        } else {
            visible.remove(entry);
        }
    }

    /** One bounded scheduling/capture step, outside Scene2D drawing. Never waits for a worker. */
    public void update() {
        if (closed || project == null) {
            return;
        }
        Completion done = completions.poll();
        if (done != null) {
            accept(done);
        }
        if (running == null && !pending.isEmpty()) {
            Entry entry = (!visible.isEmpty() ? visible : pending).iterator().next();
            pending.remove(entry);
            visible.remove(entry);
            entry.queued = false;
            Job job = new Job(projectGeneration, entry.generation, project, entry, entry.force, Set.copyOf(entry.invalidatedIds));
            entry.force = false;
            entry.invalidatedIds.clear();
            running = job;
            runningInspected = false;
            worker.execute(() -> inspect(job));
        }
    }

    private void inspect(Job job) {
        long start = System.nanoTime();
        GameObjectThumbnailInputs inputs = null;
        try {
            if (!current(job)) {
                finish(new Completion(job, null, null, null, null, 0));
                return;
            }
            inputs = reader.read(job.project, job.entry.source);
            String previewStamp = GameObjectThumbnailInputs.stamp(job.entry.preview.file().toPath());
            var inspection = GameObjectThumbnailPng.inspect(job.entry.preview.file().toPath(), inputs.signature);
            finish(new Completion(job, inputs, inspection, null, null, System.nanoTime() - start, previewStamp));
        } catch (Exception failure) {
            finish(new Completion(job, inputs, null, null, failure, System.nanoTime() - start));
        }
    }

    private void finish(Completion completion) {
        synchronized (completions) {
            if (!closed && completion.job.projectGeneration == projectGeneration) {
                completions.add(completion);
                return;
            }
        }
        delete(completion.temporary);
    }

    private boolean current(Job job) {
        return !closed && job.projectGeneration == projectGeneration && job.generation == job.entry.generation;
    }

    private void accept(Completion done) {
        Job job = done.job;
        workerNanos += done.workerNanos;
        if (!current(job)) {
            delete(done.temporary);
            if (running == job) {
                running = null;
            }
            return;
        }
        Entry entry = job.entry;
        if (done.inputs != null) {
            indexDependencies(entry, done.inputs.assetIds);
            runningInspected = true;
        }
        if (done.failure != null) {
            fail(entry, done.inputs, done.failure);
            running = null;
            return;
        }
        if (done.temporary != null) {
            try {
                // Workers never publish. A delete, rename, save or project switch wins this final barrier.
                if (entry.source.exists() && done.inputs.sourceStamp.equals(GameObjectThumbnailInputs.stamp(entry.source.file().toPath()))
                        && done.previewStamp.equals(GameObjectThumbnailInputs.stamp(entry.preview.file().toPath()))) {
                    if ("missing".equals(done.previewStamp)) {
                        // Never replace a custom preview arriving after the final stamp check.
                        Files.createLink(entry.preview.file().toPath(), done.temporary);
                    } else {
                        GameObjectThumbnailPng.publish(done.temporary, entry.preview.file().toPath());
                    }
                    entry.failedSignature = null;
                    entry.status = done.inspection.status();
                    published++;
                    for (var listener : new ArrayList<>(entry.listeners.values())) {
                        listener.accept(entry.preview);
                    }
                } else if (entry.source.exists()) {
                    running = null;
                    enqueue(entry, false);
                } else {
                    forget(entry);
                }
            } catch (IOException | RuntimeException failure) {
                fail(entry, done.inputs, failure);
            } finally {
                delete(done.temporary);
                running = null;
            }
            return;
        }
        entry.status = done.inspection.status();
        boolean refreshOwned = !java.util.Collections.disjoint(job.invalidatedIds, done.inputs.assetIds);
        if (!job.force && done.inputs.signature.equals(entry.failedSignature)) {
            entry.status = GameObjectThumbnailPng.Status.FAILED;
            running = null;
            return;
        }
        if (!job.force && !done.inspection.needsGeneration()
                && !(refreshOwned && done.inspection.status() != GameObjectThumbnailPng.Status.CUSTOM)) {
            running = null;
            return;
        }
        long start = System.nanoTime();
        try {
            if (refreshOwned || job.force) {
                textures.invalidate(done.inputs.files.keySet());
            }
            Capture capture = capturer.capture(job.project, done.inputs);
            long elapsed = System.nanoTime() - start;
            captures++;
            captureNanos += elapsed;
            maxCaptureNanos = Math.max(maxCaptureNanos, elapsed);
            setupNanos += capture.setupNanos;
            maxSetupNanos = Math.max(maxSetupNanos, capture.setupNanos);
            worker.execute(() -> encode(job, done.inputs, capture.pixels, done.previewStamp));
        } catch (RuntimeException failure) {
            fail(entry, done.inputs, failure);
            running = null;
        }
    }

    private void encode(Job job, GameObjectThumbnailInputs inputs, GameObjectPreviewCapture.Pixels pixels, String previewStamp) {
        long start = System.nanoTime();
        Path temporary = null;
        try {
            if (pixels != null && !hasCoverage(pixels)) {
                pixels = null;
            }
            if (current(job)) {
                temporary = GameObjectThumbnailPng.prepare(job.entry.preview.file().toPath(), pixels, inputs.signature);
                var latest = reader.read(job.project, job.entry.source);
                if (!inputs.signature.equals(latest.signature)) {
                    delete(temporary);
                    temporary = null;
                    finish(new Completion(job, latest, new GameObjectThumbnailPng.Inspection(
                            GameObjectThumbnailPng.Status.STALE, latest.signature), null, null, System.nanoTime() - start, previewStamp));
                    return;
                }
            }
            finish(new Completion(job, inputs, new GameObjectThumbnailPng.Inspection(
                    pixels == null ? GameObjectThumbnailPng.Status.EMPTY : GameObjectThumbnailPng.Status.VALID,
                    inputs.signature), temporary, null, System.nanoTime() - start, previewStamp));
        } catch (Exception failure) {
            delete(temporary);
            finish(new Completion(job, inputs, null, null, failure, System.nanoTime() - start));
        }
    }

    private static boolean hasCoverage(GameObjectPreviewCapture.Pixels pixels) {
        for (int i = 3; i < pixels.rgba().length; i += 4) {
            if (pixels.rgba()[i] != 0) {
                return true;
            }
        }
        return false;
    }

    private void indexDependencies(Entry entry, Set<Integer> ids) {
        for (int id : entry.dependencies) {
            Set<Entry> matches = dependents.get(id);
            if (matches != null) {
                matches.remove(entry);
                if (matches.isEmpty()) {
                    dependents.remove(id);
                }
            }
        }
        entry.dependencies = ids;
        for (int id : ids) {
            dependents.computeIfAbsent(id, ignored -> new HashSet<>()).add(entry);
        }
    }

    private void fail(Entry entry, GameObjectThumbnailInputs inputs, Throwable failure) {
        if (!entry.source.exists()) {
            forget(entry);
            return;
        }
        String signature = inputs != null ? inputs.signature : "unreadable";
        boolean repeated = signature.equals(entry.failedSignature);
        entry.failedSignature = signature;
        entry.status = GameObjectThumbnailPng.Status.FAILED;
        if (!repeated) {
            failed++;
            if (Gdx.app != null) {
                Gdx.app.error("GameObjectThumbnail", "Preview unavailable: " + entry.source.path(), failure);
            }
        }
    }

    private void forget(Entry entry) {
        entry.generation++;
        entries.remove(path(entry.source));
        pending.remove(entry);
        visible.remove(entry);
        indexDependencies(entry, Set.of());
        entry.listeners.clear();
        entry.visibleOwners.clear();
    }

    public Metrics metrics() {
        return new Metrics(captures, captureNanos, maxCaptureNanos, setupNanos, maxSetupNanos,
                workerNanos, published, failed, textures.bytes, textures.peak);
    }

    public boolean isIdle() {
        return running == null && pending.isEmpty() && completions.isEmpty();
    }

    private void discardCompletions() {
        ArrayList<Completion> discarded = new ArrayList<>();
        synchronized (completions) {
            Completion completion;
            while ((completion = completions.poll()) != null) {
                discarded.add(completion);
            }
        }
        for (Completion completion : discarded) {
            delete(completion.temporary);
        }
    }

    private static void delete(Path file) {
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                file.toFile().deleteOnExit();
            }
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        bindProject(null);
        closed = true;
        subscriptions.close();
        worker.shutdown();
        discardCompletions();
    }

    /** Isolated, bounded LRU: never changes borrowed scene textures or their filtering. */
    private static final class ThumbnailTextures implements StudioAssetVisualResolver.StandaloneAssetAccess {
        private record Cached(String stamp, Texture texture, long bytes) {
        }
        private final LinkedHashMap<String, Cached> cache = new LinkedHashMap<>(16, .75f, true);
        private final Set<String> invalidated = new HashSet<>();
        private GameObjectThumbnailInputs inputs;
        private FileHandle project;
        private long bytes, peak;

        void begin(FileHandle project, GameObjectThumbnailInputs inputs) {
            this.project = project;
            this.inputs = inputs;
        }

        void invalidate(Set<String> paths) {
            invalidated.addAll(paths);
        }

        @Override
        public Texture resolveTexture(String path) {
            String stamp = inputs.files.get(path);
            Cached existing = cache.get(path);
            boolean changed = invalidated.remove(path);
            if (!changed && existing != null && java.util.Objects.equals(stamp, existing.stamp)) {
                return existing.texture;
            }
            if (existing != null) {
                cache.remove(path);
                bytes -= existing.bytes;
                existing.texture.dispose();
            }
            Texture texture = new Texture(project.child(path));
            long size = (long) texture.getWidth() * texture.getHeight() * 4;
            cache.put(path, new Cached(stamp, texture, size));
            bytes += size;
            peak = Math.max(peak, bytes);
            return texture;
        }

        @Override
        public String[] listPngFramePaths(String directory) {
            return inputs.frames.getOrDefault(directory, new String[0]);
        }

        void trim() {
            var iterator = cache.values().iterator();
            while ((cache.size() > 64 || bytes > 64L * 1024 * 1024) && iterator.hasNext()) {
                Cached cached = iterator.next();
                cached.texture.dispose();
                bytes -= cached.bytes;
                iterator.remove();
            }
            inputs = null;
        }

        void close() {
            for (Cached cached : cache.values()) {
                cached.texture.dispose();
            }
            cache.clear();
            invalidated.clear();
            bytes = 0;
            inputs = null;
        }
    }
}
