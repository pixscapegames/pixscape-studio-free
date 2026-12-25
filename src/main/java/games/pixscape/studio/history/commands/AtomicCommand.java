package games.pixscape.studio.history.commands;

import games.pixscape.studio.event.EventFlow;

import java.util.List;
import java.util.Objects;

/**
 * One history entry. Only effective steps belong here. Each inverse must also repair
 * a partial write of its own step. The two predicates describe disjoint states.
 * No child may call HistoryManager or publish irreversible side effects.
 */
public final class AtomicCommand implements Command, OutcomeAwareCommand {
    public interface Step {
        int index();
        boolean matches(boolean after);
        Command command();

        /** Prove or restore the local pre-attempt state while its resources are still owned. */
        default boolean repair(boolean applied) {
            return false;
        }
    }

    /** Settle native resources before running any fallible presentation callbacks. */
    @FunctionalInterface
    public interface Completion {
        /** On success only publish derived work. On rejection release staged resources. */
        void finish(boolean committed, boolean undo, boolean first);

        /** All steps have passed. Retire detached entities and settle selection and activation. */
        default void settle(boolean undo) {
        }

        /** Reproject restored handles only after the failed mutation's events have been discarded. */
        default void afterRejection() {
        }
    }

    public static final class Failure extends IllegalStateException implements RecoveryStatus {
        public final int index;
        public final boolean refused;
        public final boolean recoveryFailed;
        private final boolean applied;

        @Override
        public boolean applied() {
            return applied;
        }

        @Override
        public boolean recoveryFailed() {
            return recoveryFailed;
        }

        private Failure(int index, boolean refused, boolean recoveryFailed, boolean applied, Throwable cause) {
            super("Transaction failed at operation " + index, cause);
            this.index = index;
            this.refused = refused;
            this.recoveryFailed = recoveryFailed;
            this.applied = applied;
        }
    }

    private final String label;
    private final List<Step> steps;
    private final Completion completion;
    private Failure failure;

    public AtomicCommand(String label, List<? extends Step> steps, Completion completion) {
        this.label = Objects.requireNonNull(label);
        this.steps = List.copyOf(steps);
        this.completion = Objects.requireNonNull(completion);
    }

    @Override
    public String label() {
        return label;
    }

    public Failure failure() {
        return failure;
    }

    @Override
    public CommandOutcome executeOutcome() {
        return transition(false, true);
    }

    @Override
    public CommandOutcome undoOutcome() {
        return transition(true, false);
    }

    @Override
    public CommandOutcome redoOutcome() {
        return transition(false, false);
    }

    @Override
    public void redo() {
        redoOutcome();
        requireSuccess();
    }

    @Override
    public void undo() {
        undoOutcome();
        requireSuccess();
    }

    private void requireSuccess() {
        if (failure != null) {
            throw failure;
        }
    }

    private CommandOutcome transition(boolean undo, boolean first) {
        failure = null;
        if (steps.isEmpty()) {
            return CommandOutcome.NO_CHANGE;
        }
        var result = EventFlow.i().publishApplied(() -> apply(undo ? steps.reversed() : steps, undo, first),
                CommandOutcome.APPLIED);
        if (result == CommandOutcome.REJECTED) {
            completion.afterRejection();
        }
        return result;
    }

    private CommandOutcome apply(List<Step> order, boolean undo, boolean first) {
        for (int i = 0; i < order.size(); i++) {
            Step step = order.get(i);
            boolean started = false;
            boolean refused = false;
            try {
                if (!step.matches(undo)) {
                    refused = true;
                    throw new IllegalStateException("Transaction precondition changed");
                }
                started = true;
                var outcome = CommandOutcomeExecution.apply(step.command(), undo, first);
                refused = outcome == CommandOutcome.REJECTED;
                if (outcome != CommandOutcome.APPLIED || !step.matches(!undo)) {
                    throw new IllegalStateException("Unexpected child outcome or state: " + outcome);
                }
            } catch (Throwable problem) {
                boolean recoveryFailed = false;
                for (int j = started ? i : i - 1; j >= 0; j--) {
                    Step previous = order.get(j);
                    try {
                        if (!previous.matches(undo)) {
                            if (CommandOutcomeExecution.apply(previous.command(), !undo, false) != CommandOutcome.APPLIED
                                    || !previous.matches(undo)) {
                                throw new IllegalStateException("Inverse did not restore the expected state");
                            }
                        }
                    } catch (Throwable recovery) {
                        var diagnostic = new IllegalStateException(
                                "Compensation failed at operation " + previous.index(), recovery);
                        problem.addSuppressed(diagnostic);
                        try {
                            // Check here, before earlier steps supersede this step's input.
                            if (recovery instanceof Error || !previous.repair(undo) || !previous.matches(undo)) {
                                recoveryFailed = true;
                            }
                        } catch (Throwable repair) {
                            diagnostic.addSuppressed(repair);
                            recoveryFailed = true;
                        }
                    }
                }
                try {
                    completion.finish(false, undo, first);
                } catch (Throwable cleanup) {
                    recoveryFailed = true;
                    problem.addSuppressed(new IllegalStateException("Transaction cleanup failed", cleanup));
                }
                failure = new Failure(step.index(), refused, recoveryFailed, false, problem);
                if (failure.recoveryFailed || problem instanceof Error) {
                    throw failure;
                }
                return CommandOutcome.REJECTED;
            }
        }
        // Detachment may now be irreversible. Never run rejection cleanup twice.
        try {
            completion.settle(undo);
        } catch (Throwable incomplete) {
            failure = new Failure(order.getLast().index(), false, true, false, incomplete);
            throw failure;
        }
        // Every step and its inverse are ready. Later steps may supersede earlier postconditions.
        try {
            completion.finish(true, undo, first);
        } catch (Throwable publication) {
            failure = new Failure(order.getLast().index(), false, true, true, publication);
            throw failure;
        }
        return CommandOutcome.APPLIED;
    }
}
