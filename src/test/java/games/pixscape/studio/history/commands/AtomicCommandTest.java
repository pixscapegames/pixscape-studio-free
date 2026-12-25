package games.pixscape.studio.history.commands;

import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryManager;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class AtomicCommandTest {
    private enum Fault { NONE, REFUSE, PARTIAL, NO_CHANGE, SILENT }

    private final HistoryManager history = new HistoryManager(20);
    private final List<String> trace = new ArrayList<>();
    private final Cell a = new Cell(0);
    private final Cell b = new Cell(1);
    private final Cell c = new Cell(3);
    private final AtomicCommand transaction = new AtomicCommand("Grove", List.of(a, b, c),
            (committed, undo, first) -> trace.add(committed ? "publish" : "discard"));

    private final class Cell implements Command, OutcomeAwareCommand, AtomicCommand.Step {
        private int value;
        private final int index;
        private Fault fault = Fault.NONE;

        Cell(int index) {
            this.index = index;
        }

        public int index() {
            return index;
        }

        public Command command() {
            return this;
        }

        public boolean matches(boolean after) {
            return value == (after ? 1 : 0);
        }

        public String label() {
            return "cell";
        }

        public void redo() {
            fail("Outcome contract bypassed");
        }

        public void undo() {
            fail("Outcome contract bypassed");
        }

        public CommandOutcome executeOutcome() {
            return apply("first", 1);
        }

        public CommandOutcome undoOutcome() {
            return apply("undo", 0);
        }

        public CommandOutcome redoOutcome() {
            return apply("redo", 1);
        }

        private CommandOutcome apply(String phase, int next) {
            trace.add(phase + index + ":" + a.value + b.value + c.value);
            EventFlow.i().publish(new EventFlow.LogMessage("child"));
            var injected = fault;
            fault = Fault.NONE;
            return switch (injected) {
                case REFUSE -> CommandOutcome.REJECTED;
                case SILENT -> CommandOutcome.APPLIED;
                case NO_CHANGE -> CommandOutcome.NO_CHANGE;
                case PARTIAL -> {
                    value = 99;
                    throw new IllegalStateException("partial");
                }
                case NONE -> {
                    value = next;
                    yield CommandOutcome.APPLIED;
                }
            };
        }
    }

    private void state(int expected, long revision) {
        assertEquals(expected, a.value);
        assertEquals(expected, b.value);
        assertEquals(expected, c.value);
        assertEquals(expected, history.getCursor());
        assertEquals(revision, history.getMutationRevision());
        assertEquals(expected == 1, history.canUndo());
        assertEquals(expected == 0, history.canRedo());
        assertEquals(expected == 0, history.isDirty());
        assertEquals(1, history.getSavedCursor());
    }

    @Test
    public void refusalSeesTwoAppliedChangesAndPreservesSavedRedoAndEarlierEvents() {
        history.execute(transaction);
        history.markSaved();
        history.undo();
        EventFlow.i().flush();
        var events = new ArrayList<String>();
        EventFlow.Listener<EventFlow.LogMessage> recorder = event -> events.add(event.text());
        EventFlow.i().subscribe(EventFlow.LogMessage.class, recorder);
        try {
            EventFlow.i().publish(new EventFlow.LogMessage("prior"));
            trace.clear();
            c.fault = Fault.REFUSE;
            var attempt = new AtomicCommand("Failed edit", List.of(a, b, c),
                    (ok, undo, first) -> trace.add(ok ? "publish" : "discard"));
            history.execute(attempt);
            assertTrue(attempt.failure().refused);
            assertEquals(3, attempt.failure().index);
            assertEquals(List.of("first0:000", "first1:100", "first3:110", "undo1:110", "undo0:100", "discard"), trace);
            state(0, 2);
            EventFlow.i().flush();
            assertEquals(List.of("prior"), events);
            history.redo();
            state(1, 3);
            assertSame(transaction, history.undoHead());
        } finally {
            EventFlow.i().unsubscribe(EventFlow.LogMessage.class, recorder);
        }
    }

    @Test
    public void restoredHandlesArePublishedOutsideTheDiscardedMutation() {
        var flow = EventFlow.i();
        flow.flush();
        var events = new ArrayList<String>();
        EventFlow.Listener<EventFlow.LogMessage> recorder = event -> events.add(event.text());
        flow.subscribe(EventFlow.LogMessage.class, recorder);
        try {
            var command = new AtomicCommand("Repair", List.of(a), new AtomicCommand.Completion() {
                @Override
                public void finish(boolean committed, boolean undo, boolean first) {
                    flow.publish(new EventFlow.LogMessage("transition"));
                }

                @Override
                public void afterRejection() {
                    assertEquals(0, a.value);
                    flow.publish(new EventFlow.LogMessage("rebound"));
                }
            });
            a.fault = Fault.PARTIAL;
            history.execute(command);
            flow.flush();
            assertEquals(List.of("rebound"), events);
            assertFalse(history.canUndo());
            events.clear();
            history.execute(command);
            flow.flush();
            assertEquals(List.of("child", "transition"), events);
        } finally {
            flow.unsubscribe(EventFlow.LogMessage.class, recorder);
        }
    }

    @Test
    public void partialWritesAndSilentNonApplicationDoNotCreateHistory() {
        for (var fault : List.of(Fault.PARTIAL, Fault.NO_CHANGE, Fault.SILENT)) {
            c.fault = fault;
            history.execute(transaction);
            assertNotNull(transaction.failure());
            assertFalse(transaction.failure().recoveryFailed);
            assertEquals(0, a.value + b.value + c.value);
            assertFalse(history.canUndo());
            assertFalse(history.isDirty());
            assertEquals(0, history.getMutationRevision());
        }
        assertTrue(trace.contains("undo3:1199"));
        history.execute(new AtomicCommand("Empty", List.of(), (ok, undo, first) -> fail()));
        assertEquals(0, history.getMutationRevision());
    }

    @Test
    public void interruptedUndoAndRedoAreSymmetricAndRetryable() {
        history.execute(transaction);
        history.markSaved();
        for (var fault : List.of(Fault.REFUSE, Fault.PARTIAL, Fault.NO_CHANGE)) {
            a.fault = fault;
            history.undo();
            state(1, 1);
            assertSame(transaction, history.undoHead());
            assertFalse(transaction.failure().recoveryFailed);
        }
        assertTrue(trace.contains("undo0:100"));
        history.undo();
        state(0, 2);
        for (var fault : List.of(Fault.REFUSE, Fault.PARTIAL, Fault.NO_CHANGE)) {
            c.fault = fault;
            history.redo();
            state(0, 2);
            assertFalse(transaction.failure().recoveryFailed);
        }
        assertTrue(trace.contains("redo3:110"));
        history.redo();
        assertNull(transaction.failure());
        state(1, 3);
    }

    private AtomicCommand edit(String label, Cell cell) {
        return new AtomicCommand(label, List.of(cell), (ok, undo, first) -> { });
    }

    @Test
    public void completePublicationFailureReplacesRedoOnceAndPreservesSavedWitness() {
        var witness = edit("Witness", a);
        history.execute(witness);
        history.markSaved();
        history.execute(edit("Future", b));
        var discarded = new ArrayList<String>();
        history.onRedoDiscard(() -> discarded.add("future"));
        history.undo();
        var interrupted = new AtomicCommand("Change", List.of(c), (ok, undo, first) -> {
            assertTrue(ok);
            throw new IllegalStateException("presentation");
        });
        var failed = assertThrows(AtomicCommand.Failure.class, () -> history.execute(interrupted));
        assertEquals("presentation", failed.getCause().getMessage());
        assertEquals(List.of("future"), discarded);
        for (int i = 0; i < 2; i++) {
            assertSame(interrupted, history.undoHead());
            assertEquals(2, history.getCursor());
            assertEquals(4 + 2 * i, history.getMutationRevision());
            assertTrue(history.isDirty());
            assertFalse(history.canRedo());
            assertThrows(AtomicCommand.Failure.class, history::undo);
            assertSame(witness, history.undoHead());
            assertEquals("Change", history.peekRedoLabel());
            assertEquals(1, history.getCursor());
            assertEquals(5 + 2 * i, history.getMutationRevision());
            assertFalse(history.isDirty());
            assertEquals(0, c.value);
            assertThrows(AtomicCommand.Failure.class, history::redo);
            assertEquals(1, c.value);
            assertEquals(1, a.value);
            assertEquals(0, b.value);
        }
        assertEquals(5, history.getRecoveryFailures());
        assertEquals(List.of("future"), discarded);
    }

    @Test
    public void failedReleaseAndListenerDoNotMaskPublicationOrSplitTheStacks() {
        var releases = new ArrayList<Integer>();
        history.execute(edit("First", a));
        history.onRedoDiscard(() -> {
            releases.add(1);
            throw new IllegalStateException("release");
        });
        history.execute(edit("Second", b));
        history.onRedoDiscard(() -> releases.add(2));
        history.undo();
        history.undo();
        history.setListener((u, r, label, next, dirty) -> {
            assertEquals(1, u);
            assertEquals(0, r);
            assertThrows(IllegalStateException.class, history::undo);
            throw new IllegalStateException("listener");
        });
        var change = new AtomicCommand("Change", List.of(c), (ok, undo, first) -> {
            if (first) {
                throw new IllegalStateException("primary");
            }
        });
        var failed = assertThrows(AtomicCommand.Failure.class, () -> history.execute(change));
        assertEquals("primary", failed.getCause().getMessage());
        assertEquals("release", failed.getSuppressed()[0].getMessage());
        assertEquals("listener", failed.getSuppressed()[1].getMessage());
        assertEquals(List.of(1, 2), releases);
        assertSame(change, history.undoHead());
        assertFalse(history.canRedo());
        history.setListener(null);
        history.undo();
        assertEquals(0, a.value + b.value + c.value);
        history.redo();
        assertEquals(1, c.value);
        assertEquals(7, history.getMutationRevision());
        assertEquals(List.of(1, 2), releases);
    }

    @Test
    public void partialTransitionIsolatesBothOldDirectionsButAllowsNewHistory() {
        var witness = edit("Witness", a);
        history.execute(witness);
        history.markSaved();
        history.execute(edit("Future", b));
        var releases = new ArrayList<String>();
        history.onRedoDiscard(() -> releases.add("future"));
        history.undo();
        c.fault = Fault.PARTIAL;
        var broken = new AtomicCommand("Broken", List.of(c), (ok, undo, first) -> {
            assertFalse(ok);
            throw new IllegalStateException("uncertain cleanup");
        });
        assertThrows(AtomicCommand.Failure.class, () -> history.execute(broken));
        assertTrue(releases.isEmpty());
        assertTrue(history.isDirty());
        assertFalse(history.canUndo());
        assertFalse(history.canRedo());
        history.undo();
        history.redo();
        assertEquals(1, a.value);
        assertEquals(0, b.value);
        assertEquals(1, history.getCursor());
        assertEquals(3, history.getMutationRevision());
        history.execute(edit("New", c));
        assertEquals(List.of("future"), releases);
        history.undo();
        assertFalse(history.canUndo());
        assertTrue(history.canRedo());
        history.redo();
        assertEquals(1, c.value);
        history.undo();
        history.undo();
        assertEquals(1, history.getCursor());
        assertEquals(7, history.getMutationRevision());
        assertTrue(history.isDirty());
        history.clear();
        history.execute(edit("After reload", b));
        history.undo();
        assertFalse(history.isDirty());
    }

    @Test
    public void groupedNavigationFinishesSiblingsWhenOnePublicationFails() {
        var change = new AtomicCommand("Middle", List.of(b), (ok, undo, first) -> {
            if (!first) {
                throw new IllegalStateException("late");
            }
        });
        history.withGroup("Group", () -> {
            history.execute(edit("First", a));
            history.execute(change);
            history.execute(edit("Last", c));
        });
        assertThrows(AtomicCommand.Failure.class, history::undo);
        assertEquals(0, a.value + b.value + c.value);
        assertEquals(0, history.getCursor());
        assertEquals("Group", history.peekRedoLabel());
        assertThrows(AtomicCommand.Failure.class, history::redo);
        assertEquals(3, a.value + b.value + c.value);
        assertEquals(1, history.getCursor());
        assertEquals(5, history.getMutationRevision());
    }

    @Test
    public void failedPublicationStillHonoursCapacityAndTheOldestReachableSave() {
        var limited = new HistoryManager(1);
        limited.execute(edit("First", a));
        limited.markSaved();
        var change = new AtomicCommand("Next", List.of(b), (ok, undo, first) -> {
            if (first) {
                throw new IllegalStateException("late");
            }
        });
        assertThrows(AtomicCommand.Failure.class, () -> limited.execute(change));
        limited.undo();
        assertFalse(limited.canUndo());
        assertFalse(limited.isDirty());
        limited.redo();
        limited.execute(edit("Last", c));
        limited.undo();
        assertTrue(limited.isDirty());
        assertFalse(limited.canUndo());
    }

    @Test
    public void failedCompensationKeepsBothCausesAndAttemptsOtherInverses() {
        var breakUndo = new AtomicCommand.Step() {
            public boolean matches(boolean after) {
                return c.matches(after);
            }

            public Command command() {
                b.fault = Fault.PARTIAL;
                return c;
            }

            public int index() {
                return 3;
            }
        };
        c.fault = Fault.PARTIAL;
        var broken = new AtomicCommand("Failure", List.of(a, b, breakUndo), (ok, undo, first) -> assertFalse(ok));
        var failure = assertThrows(AtomicCommand.Failure.class, () -> history.execute(broken));
        assertTrue(failure.recoveryFailed);
        assertEquals("partial", failure.getCause().getMessage());
        assertEquals("partial", failure.getCause().getSuppressed()[0].getCause().getMessage());
        assertEquals(0, a.value);
        assertEquals(99, b.value);
        assertEquals(0, history.getMutationRevision());
    }
}
