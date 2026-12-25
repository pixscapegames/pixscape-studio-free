package games.pixscape.studio.history;

import com.badlogic.gdx.Gdx;
import games.pixscape.studio.event.Notifications;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.CommandOutcomeExecution;
import games.pixscape.studio.history.commands.CompositeCommand;
import games.pixscape.studio.history.commands.RecoveryStatus;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.function.Consumer;

/**
 * HistoryManager : moteur d’historique unique (undo/redo + capture drag).
 */
public final class HistoryManager {

    private static final String DEBUG_HISTORY_PROP = "pixscape.debug.history";

    public interface Listener {
        void onChanged(int undoSize, int redoSize, String undoLabel, String redoLabel, boolean dirty);
    }

    /**
     * Optional hint for coalesced commands: avoids stacking no-ops.
     */
    public interface SupportsNoop {
        boolean isNoop();
    }

    private final Deque<Command> undo = new ArrayDeque<>();
    private final Deque<Command> redo = new ArrayDeque<>();
    private final int maxSize;
    private final HistoryIdRegistry historyIds = new HistoryIdRegistry();

    private Listener listener;
    private com.artemis.World lightingWorld;
    private games.pixscape.studio.configuration.SceneMeta lightingScene;
    private Consumer<Runnable> confirmLegacy;
    private int activeLightCount;
    private boolean confirmedLegacyCreation;

    public boolean requiresLegacyCreation(int additional) {
        return !confirmedLegacyCreation && exceedsForwardLimit(lightingWorld, lightingScene, additional);
    }

    public boolean exceedsForwardLimit(com.artemis.World world,
                                       games.pixscape.studio.configuration.SceneMeta scene, int additional) {
        if (scene == null || !scene.lightingEnabled || !scene.forwardLighting || additional <= 0) {
            return false;
        }
        // Include pending commands as well as loaded lights without an assigned history identity.
        return historyIds.activeLightCount(world) + additional > 1
                || games.pixscape.runtime.render.lighting.ActiveLights.count(world) + additional > 1;
    }

    /** Used after a single prompt that explicitly includes switching to Legacy. */
    public Command withLegacySwitch(Command creation) {
        return new CompositeCommand(creation.label(), java.util.Arrays.asList(
                new games.pixscape.studio.history.commands.SetSceneRendererCommand(
                        lightingWorld, historyIds, lightingScene, false), creation));
    }

    /**
     * Ask before a creation reserves persistent identities. The retry publishes one command.
     */
    public boolean prepareLightCreation(int additional, Runnable retry) {
        if (!requiresLegacyCreation(additional)) return true;
        if (confirmLegacy == null)
            throw new IllegalStateException("Forward rendering supports at most one active light. Switch to Legacy to activate another light.");
        long revision = mutationRevision;
        confirmLegacy.accept(() -> {
            if (mutationRevision != revision) return;
            confirmedLegacyCreation = true;
            try {
                retry.run();
            } finally {
                confirmedLegacyCreation = false;
            }
        });
        return false;
    }

    /**
     * Per-document command boundary, including prepared graph creation and light activation.
     */
    public void configureSceneLighting(com.artemis.World world, games.pixscape.studio.configuration.SceneMeta scene,
                                       Consumer<Runnable> confirmation) {
        lightingWorld = world;
        lightingScene = scene;
        confirmLegacy = confirmation;
        refreshSceneLighting();
    }

    public int activeLightCount() {
        return activeLightCount;
    }

    public void refreshSceneLighting() {
        if (lightingWorld == null || lightingScene == null) return;
        activeLightCount = historyIds.activeLightCount(lightingWorld);
        games.pixscape.studio.event.EventFlow.i().publish(new games.pixscape.studio.event.EventFlow.SceneRendererChanged(
                lightingScene, games.pixscape.studio.event.EventFlow.tag(this)));
    }

    private int opDepth = 0;
    private int cursor = 0;
    private int savedCursor = 0;
    // The same absolute position can be reached on a different branch.
    private boolean savedCursorValid = true;
    private boolean groupHasChanges;
    private long mutationRevision;
    private long recoveryFailures;
    // Preserve both stacks at an unverified boundary. Later edits can still be undone to it.
    private int undoFloor;
    private boolean redoBlocked;
    private final IdentityHashMap<Command, Runnable> redoDiscard = new IdentityHashMap<>();

    /** Keep creation handles restorable until this entry actually loses its Redo path. */
    public void onRedoDiscard(Runnable release) {
        Command head = undoHead();
        if (head != null) {
            redoDiscard.put(head, release);
        }
    }

    private void discardRedo(Notifications notifications) {
        redoBlocked = false;
        while (!redo.isEmpty()) {
            Runnable release = redoDiscard.remove(redo.pop());
            if (release != null) {
                notifications.run(release);
            }
        }
    }

    /** A failed recovery may have changed the model without applying a history entry. */
    public long getRecoveryFailures() {
        return recoveryFailures;
    }

    /**
     * Applied mutations only; independent of stack position, grouping and saved state.
     */
    public long getMutationRevision() {
        return mutationRevision;
    }

    // Commande en cours de capture (drag gizmo, etc.)
    private Command capturing = null;

    private static final class GroupFrame {
        private final String label;
        private final List<Command> commands = new ArrayList<>();

        private GroupFrame(String label) {
            this.label = label;
        }
    }

    private final Deque<GroupFrame> groupStack = new ArrayDeque<>();

    public HistoryManager(int maxSize) {
        this.maxSize = Math.max(1, maxSize);
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public HistoryIdRegistry historyIds() {
        return historyIds;
    }

    public void clear() {
        reset(false);
    }

    public void resetAfterIrreversibleChange() {
        reset(true);
    }

    private void reset(boolean irreversible) {
        enterOp(irreversible ? "resetAfterIrreversibleChange" : "clear");
        try {
            var notifications = new Notifications();
            undo.clear();
            capturing = null;
            groupStack.clear();
            groupHasChanges = false;
            undoFloor = 0;
            cursor = irreversible ? 1 : 0;
            savedCursor = 0;
            savedCursorValid = !irreversible;
            if (irreversible) {
                mutationRevision++;
            }
            discardRedo(notifications);
            redoDiscard.clear();
            notifyChanged(notifications);
            notifications.check();
        } finally {
            exitOp();
        }
    }

    public boolean canUndo() {
        return groupHasChanges || cursor > undoFloor && !undo.isEmpty();
    }

    public boolean canRedo() {
        return !redoBlocked && !redo.isEmpty();
    }

    public boolean isDirty() {
        return !savedCursorValid || cursor != savedCursor || groupHasChanges;
    }

    public int getCursor() {
        return cursor;
    }

    public boolean isIdle() {
        return opDepth == 0 && capturing == null && groupStack.isEmpty();
    }

    /** Identity of the applied command, only observable at a stable command boundary. */
    public Command undoHead() {
        return isIdle() && canUndo() ? undo.peek() : null;
    }

    /** Last saved position, even if discarded. Use isDirty() to check the current state. */
    public int getSavedCursor() {
        return savedCursor;
    }

    public void markSaved() {
        ensureNotInOp("markSaved");
        // Later edits in an open group must remain undoable back to this exact prefix.
        flushPendingGroups();
        savedCursor = cursor;
        savedCursorValid = true;
        fireChanged();
    }

    public String peekUndoLabel() {
        if (groupHasChanges) {
            return groupStack.getLast().label;
        }
        return canUndo() ? safeLabel(undo.peek()) : null;
    }

    public String peekRedoLabel() {
        return canRedo() ? safeLabel(redo.peek()) : null;
    }

    private static String safeLabel(Command c) {
        try {
            return c != null ? c.label() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // --- executing a new command ---

    /**
     * Executes a new command and clears the redo stack.
     */
    public void execute(Command c) {
        if (c == null) return;
        if (confirmedLegacyCreation) {
            confirmedLegacyCreation = false;
            c = withLegacySwitch(c);
        }
        if (lightingScene != null && lightingScene.lightingEnabled && lightingScene.forwardLighting
                && !c.selectsLegacyBeforeLights() && requiresLegacyCreation(c.additionalActiveLights())) {
            if (confirmLegacy == null)
                throw new IllegalStateException("Forward rendering supports at most one active light. Switch to Legacy to activate another light.");
            long revision = mutationRevision;
            Command requested = c;
            confirmLegacy.accept(() -> {
                // A modal confirmation never replays an intent against a different document state.
                if (mutationRevision != revision) return;
                execute(new CompositeCommand(requested.label(), java.util.Arrays.asList(
                        new games.pixscape.studio.history.commands.SetSceneRendererCommand(lightingWorld, historyIds, lightingScene, false), requested)));
            });
            return;
        }
        transition(c, null);
    }

    // --- groupes de commandes ---

    public void beginGroup(String label) {
        ensureNotInOp("beginGroup");
        groupStack.push(new GroupFrame(label));
    }

    public void endGroup() {
        ensureNotInOp("endGroup");
        if (groupStack.isEmpty()) return;

        GroupFrame frame = groupStack.pop();
        if (frame.commands.isEmpty()) {
            return;
        }

        CompositeCommand grouped = new CompositeCommand(frame.label, frame.commands);
        if (!groupStack.isEmpty()) {
            groupStack.peek().commands.add(grouped);
            return;
        }

        pushUndo(grouped);
        fireChanged();
        debug("endGroup label=" + frame.label + " count=" + frame.commands.size());
    }

    public void withGroup(String label, Runnable action) {
        ensureNotInOp("withGroup");
        beginGroup(label);
        try {
            if (action != null) {
                action.run();
            }
        } finally {
            endGroup();
        }
    }

    // --- Undo/Redo classiques ---

    public void undo() {
        transition(null, undo);
    }

    public void redo() {
        transition(null, redo);
    }

    /** A new edit has no source stack. Only a proven transition may move the cursor. */
    private void transition(Command command, Deque<Command> source) {
        String operation = source == null ? "execute" : source == undo ? "undo" : "redo";
        enterOp(operation);
        try {
            if (source == undo) {
                flushPendingGroups();
                if (!canUndo()) {
                    return;
                }
                command = undo.peek();
            } else if (source == redo) {
                if (!canRedo()) {
                    return;
                }
                command = redo.peek();
            }

            var notifications = new Notifications();
            boolean applied;
            try {
                applied = source == null ? CommandOutcomeExecution.executeApplied(command)
                        : source == undo ? CommandOutcomeExecution.undoApplied(command)
                        : CommandOutcomeExecution.redoApplied(command);
                if (!applied) {
                    return;
                }
            } catch (Throwable problem) {
                applied = problem instanceof RecoveryStatus status && status.applied();
                if (problem instanceof RecoveryStatus status && status.recoveryFailed()) {
                    recoveryFailures++;
                    if (!applied) {
                        flushPendingGroups();
                        undoFloor = cursor;
                        redoBlocked = true;
                        savedCursorValid = false;
                    }
                }
                notifications.record(problem);
            }

            if (applied) {
                mutationRevision++;
                if (source == null) {
                    if (!redo.isEmpty() && savedCursor > cursor) {
                        savedCursorValid = false;
                    }
                    if (groupStack.isEmpty()) {
                        pushUndo(command);
                    } else {
                        groupStack.peek().commands.add(command);
                        groupHasChanges = true;
                    }
                    discardRedo(notifications);
                } else {
                    source.pop();
                    if (source == undo) {
                        redo.push(command);
                        cursor--;
                    } else {
                        undo.push(command);
                        cursor++;
                    }
                }
            }
            notifyChanged(notifications);
            notifications.check();
        } catch (Throwable problem) {
            logError("History." + operation + " failed on: " + safeLabel(command), problem);
            throw problem;
        } finally {
            exitOp();
        }
    }

    private void pushUndo(Command command) {
        undo.push(command);
        cursor++;
        groupHasChanges = false;
        if (undo.size() > maxSize) {
            redoDiscard.remove(undo.removeLast());
            // The state before the oldest retained command is still reachable.
            if (savedCursor < cursor - undo.size()) {
                savedCursorValid = false;
            }
        }
    }

    private void flushPendingGroups() {
        if (!groupHasChanges) {
            return;
        }
        // Drain inner groups first, leaving each scope open for subsequent edits.
        Command pending = null;
        for (GroupFrame frame : groupStack) {
            if (pending != null) {
                frame.commands.add(pending);
            }
            if (!frame.commands.isEmpty()) {
                pending = new CompositeCommand(frame.label, frame.commands);
                frame.commands.clear();
            }
        }
        pushUndo(pending);
    }

    // --- capture for drags (coalescing) ---

    /**
     * Starts a capture, such as a gizmo drag. Does not call redo() here.
     */
    public void beginCapture(Command c) {
        ensureNotInOp("beginCapture");
        capturing = c;
    }

    /**
     * Allows mutating the captured command during drag (for example, updating "after" values).
     * Do not touch history until commitCapture has been called.
     */
    public void updateCapture(Consumer<Command> mutator) {
        if (capturing != null && mutator != null) {
            mutator.accept(capturing);
        }
    }

    /**
     * Ends capture: pushes the command if it is not a no-op.
     * On appelle execute(capturing), qui fait redo() + push + clean redo.
     */
    public void commitCapture() {
        ensureNotInOp("commitCapture");
        if (capturing == null) return;

        if (capturing instanceof SupportsNoop
                && ((SupportsNoop) capturing).isNoop()) {
            capturing = null;
            return;
        }

        execute(capturing);
        capturing = null;
    }

    public void cancelCapture() {
        ensureNotInOp("cancelCapture");
        capturing = null;
    }

    // --- internals ---

    private void fireChanged() {
        var notifications = new Notifications();
        notifyChanged(notifications);
        notifications.check();
    }

    private void notifyChanged(Notifications notifications) {
        notifications.run(this::refreshSceneLighting);
        if (listener != null) {
            notifications.run(() -> listener.onChanged(Math.min(undo.size(), cursor - undoFloor),
                    canRedo() ? redo.size() : 0, peekUndoLabel(), peekRedoLabel(), isDirty()));
        }
    }

    private void enterOp(String opName) {
        if (opDepth > 0) {
            throw new IllegalStateException("History reentrance: " + opName + " while another history op is running");
        }
        opDepth = 1;
    }

    private void exitOp() {
        opDepth = 0;
    }

    private void ensureNotInOp(String opName) {
        if (opDepth > 0) {
            throw new IllegalStateException("History reentrance: " + opName + " while another history op is running");
        }
    }


    private static boolean debugEnabled() {
        return Boolean.getBoolean(DEBUG_HISTORY_PROP);
    }

    private static void debug(String msg) {
        if (!debugEnabled()) return;
        try {
            Gdx.app.log("History", msg);
        } catch (Throwable ignored) {
            System.out.println("[History] " + msg);
        }
    }

    private static void logError(String msg, Throwable t) {
        try {
            // If Gdx is available (desktop), this appears in the console
            Gdx.app.error("History", msg, t);
        } catch (Throwable ignored) {
            // Fallback if Gdx.app is not available in this context
            System.err.println("[History] " + msg);
            t.printStackTrace(System.err);
        }
    }
}
