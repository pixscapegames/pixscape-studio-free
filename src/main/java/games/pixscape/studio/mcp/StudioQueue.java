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

    private Request reserve(String session) {
        var request = new Request(session);
        synchronized (pending) {
            if (closed || !request.active() || pending.size() >= 16) {
                throw new Failure("BUSY");
            }
            pending.add(request);
        }
        return request;
    }

    Object call(String session, Supplier<?> work) {
        return guarded(session, check -> work.get());
    }

    Object guarded(String session, java.util.function.Function<Runnable, ?> work) {
        var request = reserve(session);
        try {
            post.accept(() -> {
                try {
                    request.run(() -> work.apply(request::checkRunning));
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
            if (!request.result.isCompletedExceptionally()) {
                throw request.cancel();
            }
        }
        return request.await(request.result);
    }

    /** One SDK worker owns the slot across Studio reads and detached preparation. */
    <T> T publication(String session, java.util.function.Function<Request, T> operation) {
        var request = reserve(session);
        try {
            return operation.apply(request);
        } finally {
            synchronized (pending) {
                request.finished = true;
                if (!request.posted) {
                    pending.remove(request);
                }
            }
        }
    }

    final class Request {
        private boolean posted;
        private boolean finished;

        void check() {
            if (claimed.get() || !active() || System.nanoTime() - deadline >= 0
                    || Thread.currentThread().isInterrupted()) {
                throw new Failure("BUSY");
            }
        }

        /** Called by the SDK worker only. A timeout keeps the slot until the posted task drains. */
        <T> T studio(Supplier<T> read) {
            return studio(read, false);
        }

        /** Final, guarded mutation in the same slot and deadline as a detached worker check. */
        <T> T commit(java.util.function.Function<Runnable, T> action) {
            return studio(() -> action.apply(this::checkRunning), true);
        }

        private <T> T studio(Supplier<T> read, boolean mutation) {
            var step = new CompletableFuture<T>();
            synchronized (pending) {
                check();
                posted = true;
                waiting = step;
            }
            try {
                post.accept(() -> {
                    T value;
                    try {
                        check();
                        if (mutation && !claimed.compareAndSet(false, true)) {
                            throw new Failure("BUSY");
                        }
                        value = read.get();
                    } catch (RuntimeException | Error failure) {
                        drained();
                        fail(step, failure);
                        return;
                    }
                    drained();
                    step.complete(value);
                });
            } catch (RuntimeException rejected) {
                if (!step.isCompletedExceptionally()) {
                    drained();
                    throw cancel();
                }
            }
            return await(step);
        }

        private <T> T await(CompletableFuture<T> step) {
            try {
                return step.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException expired) {
                throw cancel();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw cancel();
            } catch (ExecutionException failed) {
                if (failed.getCause() instanceof Failure failure) {
                    throw failure;
                }
                var uncertain = new Failure("OUTCOME_UNKNOWN");
                uncertain.initCause(failed.getCause());
                throw uncertain;
            }
        }

        private CompletableFuture<?> waiting;

        private void drained() {
            synchronized (pending) {
                posted = false;
                waiting = null;
                if (finished) {
                    pending.remove(this);
                }
            }
        }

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

        private volatile boolean cancelled;

        private void checkRunning() {
            if (cancelled || !active() || System.nanoTime() - deadline >= 0
                    || Thread.currentThread().isInterrupted()) {
                throw new Failure("BUSY");
            }
        }

        Failure cancel() {
            cancelled = true;
            if (!claimed.compareAndSet(false, true)) {
                return new Failure("OUTCOME_UNKNOWN");
            }
            var failure = new Failure("BUSY");
            result.completeExceptionally(failure);
            synchronized (pending) {
                if (waiting != null) {
                    waiting.completeExceptionally(failure);
                }
            }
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
            } catch (RuntimeException | Error failure) {
                fail(result, failure);
            }
        }

        private void fail(CompletableFuture<?> step, Throwable failure) {
            step.completeExceptionally(failure);
            if (failure instanceof Error fatal) {
                // Wake the SDK worker, then let Studio handle the fatal error on its own thread.
                throw fatal;
            }
            if (failure instanceof RuntimeException defect && !(defect instanceof Failure)) {
                throw defect;
            }
            if (failure.getCause() != null) {
                System.getLogger(StudioQueue.class.getName()).log(System.Logger.Level.WARNING,
                        "Studio request failed", failure);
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
