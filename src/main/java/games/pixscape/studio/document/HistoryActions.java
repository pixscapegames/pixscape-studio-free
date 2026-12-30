package games.pixscape.studio.document;

/** The single Undo/Redo target shared by the Edit menu and keyboard shortcuts. */
public interface HistoryActions {
    boolean canUndo();

    boolean canRedo();

    boolean undo();

    boolean redo();
}
