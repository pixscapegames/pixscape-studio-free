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
