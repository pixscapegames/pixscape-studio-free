package games.pixscape.studio.service.entitygraph;

/** Limits shared by standalone duplication, graph capture and scene batches. */
public final class DuplicationLimits {
    public static final int MAX_COPIES = 32;
    public static final int MAX_TARGET_VISITS = 256;
    public static final int MAX_CONTENT = 2048;

    private DuplicationLimits() {}
}
