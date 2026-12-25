package games.pixscape.studio.history.commands;

/** A completed transition with failed publication is distinct from an unverified rollback. */
public interface RecoveryStatus {
    boolean applied();

    boolean recoveryFailed();
}
