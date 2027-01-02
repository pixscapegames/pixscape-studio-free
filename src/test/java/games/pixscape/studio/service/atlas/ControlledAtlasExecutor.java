package games.pixscape.studio.service.atlas;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Deterministic scheduling; work still executes on an actual non-caller thread.
 */
public final class ControlledAtlasExecutor extends AbstractExecutorService {
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private boolean stopped;

    public static ControlledAtlasExecutor install(AtlasStudioService atlas, java.util.concurrent.atomic.AtomicLong clock)
            throws ReflectiveOperationException {
        var executor = new ControlledAtlasExecutor();
        var coordinator = AtlasStudioService.class.getDeclaredField("repackCoordinator");
        coordinator.setAccessible(true);
        var original = (AsyncAtlasRepackCoordinator<?>) coordinator.get(atlas);
        var runner = AsyncAtlasRepackCoordinator.class.getDeclaredField("packRunner");
        runner.setAccessible(true);
        @SuppressWarnings("unchecked")
        var production = (AsyncAtlasRepackCoordinator.PackRunner<AtlasStudioService.ScenePrepared>) runner.get(original);
        original.dispose();
        coordinator.set(atlas, new AsyncAtlasRepackCoordinator<>(production, executor, clock::get,
                AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS));
        return executor;
    }

    @Override
    public void execute(Runnable task) {
        tasks.add(task);
    }

    public int queued() {
        return tasks.size();
    }

    public Thread startNext() {
        Thread worker = new Thread(tasks.remove(), "controlled-atlas-worker");
        worker.start();
        return worker;
    }

    public void runNext() throws InterruptedException {
        join(startNext());
    }

    public static void join(Thread worker) throws InterruptedException {
        join(worker, 10000);
    }

    public static void join(Thread worker, long timeoutMs) throws InterruptedException {
        worker.join(timeoutMs);
        if (worker.isAlive()) throw new AssertionError("Atlas worker did not finish");
    }

    @Override
    public void shutdown() {
        stopped = true;
    }

    @Override
    public List<Runnable> shutdownNow() {
        stopped = true;
        var result = List.copyOf(tasks);
        tasks.clear();
        return result;
    }

    @Override
    public boolean isShutdown() {
        return stopped;
    }

    @Override
    public boolean isTerminated() {
        return stopped;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
        return stopped;
    }
}
