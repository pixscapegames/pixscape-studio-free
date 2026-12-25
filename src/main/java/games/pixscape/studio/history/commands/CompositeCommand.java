package games.pixscape.studio.history.commands;

import games.pixscape.studio.event.Notifications;

import java.util.ArrayList;
import java.util.List;

/**
 * Groups commands and rolls completed children back in reverse order when a later child fails.
 *
 * <p>Every child command must provide strong exception safety: its {@link #redo()} either
 * succeeds completely or restores its own partial state before throwing. The composite never
 * advances the ECS world to finish a rollback.</p>
 */
public final class CompositeCommand implements Command, PreExecutionNoopCommand {

    private final String label;
    private final List<Command> commands;

    public CompositeCommand(String label, List<Command> commands) {
        this.label = label;
        this.commands = new ArrayList<>();
        if (commands != null) {
            for (Command cmd : commands) {
                if (cmd != null) {
                    this.commands.add(cmd);
                }
            }
        }
    }

    @Override
    public String label() {
        if (label == null || label.isBlank()) {
            return "Grouped Command";
        }
        return label;
    }

    @Override
    public boolean isNoop() {
        return commands.isEmpty();
    }

    @Override
    public boolean selectsLegacyBeforeLights() {
        return !commands.isEmpty() && commands.get(0).selectsLegacyBeforeLights();
    }

    @Override
    public int additionalActiveLights() {
        int count = 0;
        for (Command command : commands) count += command.additionalActiveLights();
        return count;
    }

    @Override
    public void redo() {
        apply(commands, false);
    }

    @Override
    public void undo() {
        apply(commands.reversed(), true);
    }

    private void apply(List<Command> order, boolean undo) {
        var publications = new Notifications();
        for (int i = 0; i < order.size(); i++) {
            try {
                invoke(order.get(i), undo);
            } catch (Throwable problem) {
                if (problem instanceof RecoveryStatus status && status.applied()) {
                    publications.record(problem);
                    continue;
                }
                var failure = new CompositeFailure("Composite command '" + label() + "' failed at child " + i, problem);
                if (publications.failure() != null) {
                    failure.addSuppressed(publications.failure());
                }
                for (int j = i - 1; j >= 0; j--) {
                    try {
                        invoke(order.get(j), !undo);
                    } catch (Throwable rollback) {
                        if (!(rollback instanceof RecoveryStatus status && status.applied())) {
                            failure.incomplete = true;
                        }
                        failure.addSuppressed(new IllegalStateException("Rollback failed for child " + j
                                + " ('" + safeLabel(order.get(j)) + "').", rollback));
                    }
                }
                throw failure;
            }
        }
        publications.check();
    }

    private static void invoke(Command command, boolean undo) {
        if (undo) {
            command.undo();
        } else {
            command.redo();
        }
    }

    private static String safeLabel(Command command) {
        try {
            String value = command != null ? command.label() : null;
            return value != null ? value : "unnamed";
        } catch (Throwable ignored) {
            return "unavailable";
        }
    }
}

final class CompositeFailure extends IllegalStateException implements RecoveryStatus {
    boolean incomplete;

    CompositeFailure(String message, Throwable cause) {
        super(message, cause);
        incomplete = cause instanceof RecoveryStatus status && status.recoveryFailed();
    }

    @Override
    public boolean applied() {
        return false;
    }

    @Override
    public boolean recoveryFailed() {
        return incomplete;
    }
}
