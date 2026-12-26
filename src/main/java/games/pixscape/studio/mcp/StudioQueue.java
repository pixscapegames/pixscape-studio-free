package games.pixscape.studio.mcp;

import games.pixscape.studio.automation.StudioAutomation.Failure;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Only an SDK worker waits. Even cancelled runnables occupy a slot until LibGDX drains them. */
final class StudioQueue implements AutoCloseable {
    private final Consumer<Runnable> post;
    private final long timeout;
    private final Set<Request> pending = new HashSet<>();
    private final java.util.function.Predicate<String> live;
    private boolean closed;

    StudioQueue(Consumer<Runnable> post, Duration timeout) {
        this(post, timeout, id -> true);
    }

    StudioQueue(Consumer<Runnable> post, Duration timeout, java.util.function.Predicate<String> live) {
        this.live = live;
        this.post = post;
        this.timeout = timeout.toNanos();
    }

    Object call(Supplier<?> work) {
        return call(null, work);
    }

    Object call(String session, Supplier<?> work) {
        var request = new Request(session);
        synchronized (pending) {
            if (closed || !request.active() || pending.size() >= 16) {
                throw new Failure("BUSY");
            }
            pending.add(request);
        }
        try {
            post.accept(() -> {
                try {
                    request.run(work);
                } finally {
                    synchronized (pending) {
                        pending.remove(request);
                    }
                }
            });
        } catch (RuntimeException unavailable) {
            synchronized (pending) {
                pending.remove(request);
            }
            throw request.cancel();
        }
        try {
            return request.result.get(request.deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException expired) {
            throw request.cancel();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw request.cancel();
        } catch (ExecutionException failed) {
            throw failed.getCause() instanceof Failure failure ? failure : new Failure("OUTCOME_UNKNOWN");
        }
    }

    private final class Request {
        final long deadline = System.nanoTime() + timeout;
        final AtomicBoolean claimed = new AtomicBoolean();
        final CompletableFuture<Object> result = new CompletableFuture<>();

        final String session;

        Request(String session) {
            this.session = session;
        }

        boolean active() {
            return session == null || live.test(session);
        }

        Failure cancel() {
            if (!claimed.compareAndSet(false, true)) {
                return new Failure("OUTCOME_UNKNOWN");
            }
            var failure = new Failure("BUSY");
            result.completeExceptionally(failure);
            return failure;
        }

        void run(Supplier<?> work) {
            if (!claimed.compareAndSet(false, true)) {
                return;
            }
            if (!active() || System.nanoTime() - deadline >= 0) {
                result.completeExceptionally(new Failure("BUSY"));
                return;
            }
            try {
                result.complete(work.get());
            } catch (RuntimeException failure) {
                result.completeExceptionally(failure);
            }
        }
    }

    void cancelExpired() {
        synchronized (pending) {
            for (var request : pending) {
                if (!request.active()) {
                    request.cancel();
                }
            }
        }
    }

    @Override
    public void close() {
        synchronized (pending) {
            closed = true;
            pending.forEach(Request::cancel);
            pending.clear();
        }
    }
}
