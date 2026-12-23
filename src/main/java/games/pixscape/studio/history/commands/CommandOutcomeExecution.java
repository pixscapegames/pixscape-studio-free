package games.pixscape.studio.history.commands;

/**
 * Internal bridge that keeps optional command outcomes out of the public command contract.
 */
public final class CommandOutcomeExecution {
    private CommandOutcomeExecution() {
    }

    public static boolean executeApplied(Command command) {
        return apply(command, false, true) == CommandOutcome.APPLIED;
    }

    public static boolean undoApplied(Command command) {
        return apply(command, true, false) == CommandOutcome.APPLIED;
    }

    public static boolean redoApplied(Command command) {
        return apply(command, false, false) == CommandOutcome.APPLIED;
    }

    static CommandOutcome apply(Command command, boolean undo, boolean first) {
        if (command instanceof OutcomeAwareCommand aware) {
            return first ? aware.executeOutcome() : undo ? aware.undoOutcome() : aware.redoOutcome();
        }
        if (first && command instanceof PreExecutionNoopCommand noop && noop.isNoop()) {
            return CommandOutcome.NO_CHANGE;
        }
        if (undo) {
            command.undo();
        } else {
            command.redo();
        }
        return CommandOutcome.APPLIED;
    }
}

enum CommandOutcome {
    APPLIED,
    REJECTED,
    NO_CHANGE
}

interface OutcomeAwareCommand {
    CommandOutcome executeOutcome();

    CommandOutcome undoOutcome();

    CommandOutcome redoOutcome();
}

interface PreExecutionNoopCommand extends games.pixscape.studio.history.HistoryManager.SupportsNoop {
}
