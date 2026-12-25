package games.pixscape.studio.history.commands;

/** A command exception can report an unverified rollback without claiming an applied edit. */
public interface RecoveryStatus {
    boolean recoveryFailed();
}
