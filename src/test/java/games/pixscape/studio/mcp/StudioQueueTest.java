package games.pixscape.studio.mcp;

import games.pixscape.studio.automation.StudioAutomation.Failure;
import org.junit.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class StudioQueueTest {
    @Test
    public void directAndStagedFailuresRetainTheirCausesAndKeepExplicitRefusals() {
        var defect = new IllegalStateException("Private diagnostic");
        var refusal = new Failure("INVALID_REFERENCE");
        try (var queue = new StudioQueue(Runnable::run, Duration.ofSeconds(5))) {
            var direct = assertThrows(Failure.class, () -> queue.call(() -> {
                throw defect;
            }));
            var read = assertThrows(Failure.class, () -> queue.publication("test", slot -> slot.studio(() -> {
                throw defect;
            })));
            var commit = assertThrows(Failure.class, () -> queue.publication("test", slot -> slot.commit(guard -> {
                guard.run();
                throw defect;
            })));
            for (var failure : java.util.List.of(direct, read, commit)) {
                assertEquals("OUTCOME_UNKNOWN", failure.getMessage());
                assertSame(defect, failure.getCause());
            }
            assertSame(refusal, assertThrows(Failure.class, () -> queue.publication("test", slot -> slot.studio(() -> {
                throw refusal;
            }))));
            assertEquals(42, queue.call(() -> 42));
        }
    }

    @Test(timeout = 10000)
    public void internalExceptionEscapesOnStudioThreadAndWakesCaller() throws Exception {
        var posted = new CompletableFuture<Runnable>();
        var defect = new IllegalStateException("Internal diagnostic", new IllegalArgumentException());
        try (var queue = new StudioQueue(posted::complete, Duration.ofSeconds(5))) {
            var caller = CompletableFuture.supplyAsync(() -> assertThrows(Failure.class, () -> queue.call(() -> {
                throw defect;
            })));
            assertSame(defect, assertThrows(IllegalStateException.class, posted.get()::run));
            var failure = caller.get();
            assertEquals("OUTCOME_UNKNOWN", failure.getMessage());
            assertSame(defect, failure.getCause());
        }
    }

    @Test(timeout = 10000)
    public void fatalPublicationErrorEscapesOnStudioThreadAndWakesCaller() throws Exception {
        var posted = new CompletableFuture<Runnable>();
        var fatal = new AssertionError("Fatal diagnostic");
        try (var queue = new StudioQueue(posted::complete, Duration.ofSeconds(5))) {
            var caller = CompletableFuture.supplyAsync(() -> assertThrows(Failure.class,
                    () -> queue.publication("test", slot -> slot.studio(() -> {
                        throw fatal;
                    }))));
            var task = posted.get();
            assertSame(fatal, assertThrows(AssertionError.class, task::run));
            var failure = caller.get();
            assertEquals("OUTCOME_UNKNOWN", failure.getMessage());
            assertSame(fatal, failure.getCause());
        }
    }

    @Test(timeout = 10000)
    public void runningGuardRejectsRevocationBeforeCommit() {
        var live = new java.util.concurrent.atomic.AtomicBoolean(true);
        var mutations = new AtomicInteger();
        try (var queue = new StudioQueue(Runnable::run, Duration.ofSeconds(5), id -> live.get())) {
            assertThrows(Failure.class, () -> queue.guarded("client", guard -> {
                guard.run();
                live.set(false);
                queue.cancelExpired();
                guard.run();
                return mutations.incrementAndGet();
            }));
            assertEquals(0, mutations.get());
        }
    }

    @Test(timeout = 10000)
    public void publicationKeepsItsSlotDuringPreparationAndRevokesTheSecondRead() throws Exception {
        var tasks = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        var reads = new AtomicInteger();
        var live = new java.util.concurrent.atomic.AtomicBoolean(true);
        try (var queue = new StudioQueue(tasks::add, Duration.ofSeconds(5), id -> live.get())) {
            var result = CompletableFuture.supplyAsync(() -> assertThrows(Failure.class,
                    () -> queue.publication("test", request -> {
                        request.studio(reads::incrementAndGet);
                        return request.studio(reads::incrementAndGet);
                    })));
            tasks.take().run();
            var resume = tasks.take();
            live.set(false);
            queue.cancelExpired();
            assertEquals("BUSY", result.get().getMessage());
            resume.run();
            assertEquals(1, reads.get());
            assertTrue(tasks.isEmpty());
        }
    }

    @Test
    public void publicationCannotExtendItsDeadlineDuringPreparation() {
        var reads = new AtomicInteger();
        try (var queue = new StudioQueue(Runnable::run, Duration.ZERO)) {
            assertThrows(Failure.class, () -> queue.publication("test",
                    request -> request.studio(reads::incrementAndGet)));
            assertEquals(0, reads.get());
        }
    }

    @Test
    public void expiredCallsCannotMutateLaterOrGrowTheLibGdxQueue() {
        var pending = new ArrayList<Runnable>();
        var writes = new AtomicInteger();
        try (var queue = new StudioQueue(pending::add, Duration.ZERO)) {
            for (int i = 0; i < 32; i++) {
                assertEquals("BUSY", assertThrows(Failure.class, () -> queue.call(writes::incrementAndGet)).getMessage());
            }
            assertEquals(16, pending.size());
            pending.forEach(Runnable::run);
            assertEquals(0, writes.get());
        }
    }

    @Test
    public void shutdownRevokesPostedWorkAndRejectsNewCalls() {
        var pending = new ArrayList<Runnable>();
        var writes = new AtomicInteger();
        var posted = new CompletableFuture<Void>();
        var queue = new StudioQueue(task -> {
            pending.add(task);
            posted.complete(null);
        }, Duration.ofSeconds(5));
        var call = CompletableFuture.supplyAsync(() ->
                assertThrows(Failure.class, () -> queue.call(writes::incrementAndGet)));
        posted.join();
        queue.close();
        assertEquals("BUSY", call.join().getMessage());
        pending.forEach(Runnable::run);
        assertThrows(Failure.class, () -> queue.call(writes::incrementAndGet));
        assertEquals(0, writes.get());
    }

    @Test(timeout = 10000)
    public void interruptionBeforeClaimCancelsPostedWork() throws Exception {
        var posted = new CompletableFuture<Runnable>();
        var writes = new AtomicInteger();
        var result = new CompletableFuture<Failure>();
        try (var queue = new StudioQueue(posted::complete, Duration.ofSeconds(5))) {
            var caller = Thread.startVirtualThread(() ->
                    result.complete(assertThrows(Failure.class, () -> queue.call(writes::incrementAndGet))));
            var pending = posted.get();
            caller.interrupt();
            assertEquals("BUSY", result.get().getMessage());
            pending.run();
            caller.join();
            assertEquals(0, writes.get());
        }
    }

    @Test(timeout = 10000)
    public void deadlineAfterClaimDoesNotReplayOrCancelTheWrite() throws Exception {
        var started = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var finished = new CompletableFuture<Void>();
        var writes = new AtomicInteger();
        try (var queue = new StudioQueue(Thread::startVirtualThread, Duration.ofMillis(500))) {
            var result = CompletableFuture.supplyAsync(() -> assertThrows(Failure.class, () -> queue.call(() -> {
                started.complete(null);
                release.join();
                writes.incrementAndGet();
                finished.complete(null);
                return true;
            })));
            try {
                started.get();
                assertEquals("OUTCOME_UNKNOWN", result.get().getMessage());
                assertEquals(0, writes.get());
            } finally {
                release.complete(null);
            }
            finished.get();
            assertEquals(1, writes.get());
        }
    }

    @Test
    public void interruptionAfterClaimIsNotReportedAsCancellation() {
        var writes = new AtomicInteger();
        var worker = Thread.currentThread();
        try (var queue = new StudioQueue(Thread::startVirtualThread, Duration.ofSeconds(5))) {
            var done = new CompletableFuture<Void>();
            try {
                var error = assertThrows(Failure.class, () -> queue.call(() -> {
                    writes.incrementAndGet();
                    worker.interrupt();
                    return done.join();
                }));
                assertEquals("OUTCOME_UNKNOWN", error.getMessage());
                assertEquals(1, writes.get());
            } finally {
                Thread.interrupted();
                done.complete(null);
            }
        }
    }
}
