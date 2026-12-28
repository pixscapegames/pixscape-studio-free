package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.hud.document.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Per-document transaction, history, and save-baseline authority for one authored HUD.
 * Live preview resources remain owned by {@link HudEditorSession}.
 */
public final class HudDocumentEditSession implements AutoCloseable {
    public enum HistoryNavigation {UNDO, REDO}

    public record HistoryNavigationEvent(HistoryNavigation navigation,
                                         long fromRevision, long toRevision) {
    }

    @FunctionalInterface
    public interface Mutation {
        /**
         * Receives an isolated current-format candidate and returns the candidate to publish.
         */
        HudDocumentV1 apply(HudDocumentV1 candidate);
    }

    @FunctionalInterface
    public interface ActivePreview {
        /**
         * Validates current resources, materializes, and installs before model publication.
         * The structural validation refers to the document to publish and must stay read-only.
         */
        void installCandidate(HudScreenAsset candidateAsset, HudDocumentV1 candidate,
                              HudValidationResult structuralValidation);
    }

    /**
     * Observes a successfully published authored document state, after history has advanced.
     */
    @FunctionalInterface
    public interface AuthoredPublicationListener {
        void authoredDocumentPublished(HudDocumentEditSession session);
    }

    /**
     * Observes a completed undo/redo transition after its document has been published.
     */
    @FunctionalInterface
    public interface HistoryNavigationListener {
        void historyNavigated(HistoryNavigationEvent event);
    }

    // Applies to the transition in either direction, never a snapshot of a past selection.
    record Selection(boolean preserveRange, String survivingParent, String fallbackCell, String undoCell) {
        static final Selection NATIVE = new Selection(false, null, null, null);
        static final Selection PRESERVE = new Selection(true, null, null, null);

        Selection inverse() {
            return undoCell == null ? this : new Selection(true, null, undoCell, fallbackCell);
        }
    }

    private record State(long revision, String label, String serializedDocument, String skinId, Selection selection) {
    }

    private final HudDocumentCodec codec = new HudDocumentCodec();
    private final HudDocumentValidator validator = new HudDocumentValidator();
    private final HudScreenAsset asset;
    private final List<State> states = new ArrayList<>();
    private final List<Runnable> listeners = new ArrayList<>();
    private final List<AuthoredPublicationListener> publicationListeners = new ArrayList<>();
    private final List<HistoryNavigationListener> historyNavigationListeners = new ArrayList<>();
    private ValidatedHudDocument authoredDocument;
    private int cursor;
    private long nextRevision = 1L;
    private long savedRevision;
    private long publicationGeneration;

    /** Increases on every published edit or navigation, independently of the history cursor. */
    public long publicationGeneration() {
        ensureOpen();
        return publicationGeneration;
    }

    public boolean isClosed() {
        return closed;
    }
    private ActivePreview activePreview;
    private boolean closed;
    private boolean busy;
    private boolean installing;
    private Runnable afterPublication;
    private Runnable guard;
    private Selection selection = Selection.NATIVE;

    public boolean busy() {
        return busy;
    }

    /** Revision identifiers are unique within this instance even after branching. */
    public long previousRevision() {
        ensureOpen();
        return canUndo() ? states.get(cursor - 1).revision : -1;
    }

    private <T> T transaction(Runnable check, java.util.function.Supplier<T> action) {
        ensureOpen();
        if (busy) {
            throw new HudEditRejectedException("HUD transaction already in progress.");
        }
        busy = true;
        guard = check;
        try {
            return action.get();
        } finally {
            busy = false;
            afterPublication = null;
            guard = null;
        }
    }

    void checkInstall() {
        if (guard != null) {
            guard.run();
        }
    }

    Selection selectionPolicy() {
        return selection;
    }

    void afterPublication(Runnable observer) {
        if (installing) {
            afterPublication = observer;
        } else {
            observer.run();
        }
    }

    private void published() {
        publicationGeneration++;
        if (afterPublication != null) {
            try {
                afterPublication.run();
            } catch (RuntimeException failure) {
                if (com.badlogic.gdx.Gdx.app != null) {
                    com.badlogic.gdx.Gdx.app.error("HudDocumentEditSession", "HUD refresh failed", failure);
                }
            }
        }
        notifyListeners();
        notifyAuthoredPublicationListeners();
    }

    public HudDocumentEditSession(HudScreenAsset asset, HudDocumentV1 initialDocument) {
        this.asset = copyAsset(Objects.requireNonNull(asset, "asset"));
        this.asset.validate();
        HudDocumentV1 isolated = copy(Objects.requireNonNull(initialDocument, "initialDocument"));
        authoredDocument = validateStructural(isolated).validatedDocument();
        states.add(new State(0L, "Initial", serialize(isolated), this.asset.skinId, Selection.NATIVE));
        savedRevision = 0L;
    }

    /**
     * Returns defensive metadata so callers cannot mutate persisted state out of band.
     */
    public HudScreenAsset asset() {
        return copyAsset(asset);
    }

    /**
     * Returns a defensive document snapshot; all changes must use {@link #edit(String, Mutation)}.
     */
    public HudDocumentV1 document() {
        return copy(requirePublished().document());
    }

    /**
     * Checks structural membership in this tab's published document.
     * Uses the current validation index in O(1) average time.
     *
     * @throws IllegalArgumentException if the session has been closed
     * @throws IllegalStateException while a preview is being installed
     */
    public boolean containsPublishedNode(String nodeId) {
        return requirePublished().node(nodeId) != null;
    }

    /** Project only the published state. The private DTO never leaves the edit session. */
    public HudInspection inspect() {
        ensureOpen();
        return new HudInspection(requirePublished().document());
    }

    String authoredRootId() {
        ensureOpen();
        return requirePublished().document().root.id;
    }

    public boolean isDirty() {
        return currentState().revision() != savedRevision;
    }

    public boolean canUndo() {
        return cursor > 0;
    }

    public boolean canRedo() {
        return cursor + 1 < states.size();
    }

    public int historySize() {
        return Math.max(0, states.size() - 1);
    }

    public void addListener(Runnable listener) {
        ensureOpen();
        listeners.add(Objects.requireNonNull(listener, "listener"));
    }

    /**
     * Adds an observer for authored edit/undo/redo publication only.
     */
    public void addAuthoredPublicationListener(AuthoredPublicationListener listener) {
        ensureOpen();
        publicationListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    public void removeAuthoredPublicationListener(AuthoredPublicationListener listener) {
        publicationListeners.remove(listener);
    }

    public void addHistoryNavigationListener(HistoryNavigationListener listener) {
        ensureOpen();
        historyNavigationListeners.add(Objects.requireNonNull(listener, "listener"));
    }

    public void removeHistoryNavigationListener(HistoryNavigationListener listener) {
        historyNavigationListeners.remove(listener);
    }

    /**
     * Binds the one active authoring preview. Inactive documents have no binding or GL ownership.
     */
    public void bindActivePreview(ActivePreview preview) {
        ensureOpen();
        activePreview = Objects.requireNonNull(preview, "preview");
    }

    public void unbindActivePreview(ActivePreview preview) {
        if (activePreview == preview) activePreview = null;
    }

    public void edit(String label, Mutation mutation) {
        edit(label, mutation, null);
    }

    /**
     * Applies one isolated logical edit. A supplied catalog adds Runtime resource-aware validation;
     * the active authoring preview materializes its own candidate before publication.
     */
    public void edit(String label, Mutation mutation, HudResourceCatalog resources) {
        transaction(null, () -> {
            Prepared prepared = prepare(label, mutation, resources);
            if (prepared.changed) {
                commit(label, prepared, Selection.NATIVE);
            }
            return null;
        });
    }

    HudPropertyEdit.Plan properties(String label, HudPropertyEdit edit,
                                    java.util.function.BiConsumer<HudDocumentV1, HudValidationResult> validate,
                                    long resources, boolean preview, HudPropertyEdit.Plan expected, Runnable check) {
        return transaction(check, () -> {
            var differences = new ArrayList<HudPropertyEdit.Difference>();
            Prepared prepared = prepare(label, candidate -> {
                differences.addAll(edit.apply(candidate));
                return candidate;
            }, null);
            if (validate != null) {
                validate.accept(prepared.candidate, prepared.structural);
            }
            var plan = new HudPropertyEdit.Plan(edit, differences, prepared.changed, publicationGeneration,
                    resources, fingerprint(prepared.serialized));
            if (expected != null && !plan.equals(expected)) {
                throw new HudEditRejectedException("HUD proposal no longer matches.");
            }
            if (check != null) {
                for (var value : differences) {
                    if (value.before() instanceof String oldText && oldText.length() > 4096
                            || value.after() instanceof String newText && newText.length() > 4096) {
                        throw new HudEditRejectedException("HUD text exceeds the proposal limit.");
                    }
                }
            }
            checkInstall();
            if (!preview && prepared.changed) {
                commit(label, prepared, Selection.PRESERVE);
            }
            return plan;
        });
    }

    HudStructureEdit.Plan structure(HudStructureEdit edit, HudResourceCatalog catalog, long resources,
                                    HudStructureEdit.Plan expected, Runnable check,
                                    java.util.function.BiConsumer<HudDocumentV1, HudValidationResult> validate,
                                    java.util.function.Function<HudDocumentV1, HudStructureEdit.Change> mutation) {
        return transaction(check, () -> {
            String label = switch (edit) {
                case HudStructureEdit.WindowAction ignored -> "Edit HUD window action";
                case HudStructureEdit.DialogResult ignored -> "Edit HUD dialog result";
                case HudStructureEdit.Create ignored -> "Create HUD widget";
                case HudStructureEdit.Remove ignored -> "Remove HUD widget";
                case HudStructureEdit.Table ignored -> "Edit HUD table structure";
                case HudStructureEdit.Transfer transfer -> transfer.swap()
                        ? "Swap HUD cell contents" : "Move HUD cell content";
            };
            // A new REGION is not in the installed catalog. Validate all existing dependencies plus the
            // sole addition (checked by the image guard). Installation validates the complete new catalog.
            boolean image = edit instanceof HudStructureEdit.Create create && create.image() != null;
            if (image) {
                validateResources(authoredDocument.document(), catalog);
            }
            boolean resourcePatch = edit instanceof HudStructureEdit.DialogResult resultEdit
                    && resultEdit.patch().stream().anyMatch(a -> a.field().resource());
            HudStructureEdit.Change[] result = new HudStructureEdit.Change[1];
            Prepared prepared = prepare(label, candidate -> {
                result[0] = mutation.apply(candidate);
                return candidate;
            }, image || resourcePatch ? null : catalog);
            if (resourcePatch && expected == null) {
                validate.accept(prepared.candidate, prepared.structural);
            }
            var change = result[0];
            var plan = new HudStructureEdit.Plan(edit, change, publicationGeneration, resources,
                    fingerprint(prepared.serialized), !(edit instanceof HudStructureEdit.Create)
                    ? fingerprint(currentState().serializedDocument()) : null);
            if (!prepared.changed && !(edit instanceof HudStructureEdit.DialogResult)
                    && !(edit instanceof HudStructureEdit.WindowAction) || expected != null && !plan.equals(expected)) {
                throw new HudEditRejectedException("HUD structure proposal no longer matches.");
            }
            checkInstall();
            if (expected != null && prepared.changed) {
                var policy = edit instanceof HudStructureEdit.Grid grid
                        ? new Selection(true, null, change.grid().nativeChoice(), grid.cellId())
                        : new Selection(true, change.parentId(), null, null);
                commit(label, prepared, policy);
            }
            return plan;
        });
    }

    private static String fingerprint(String serialized) {
        try {
            var bytes = serialized.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record Prepared(HudDocumentV1 candidate, HudValidationResult structural, String serialized,
                            boolean changed) {
    }

    private Prepared prepare(String label, Mutation mutation, HudResourceCatalog resources) {
        if (label == null || label.isBlank()) throw new IllegalArgumentException("HUD edit label is required.");
        Objects.requireNonNull(mutation, "mutation");
        HudDocumentV1 candidate;
        try {
            // The current history snapshot already encodes the published document.
            candidate = mutation.apply(deserialize(currentState().serializedDocument()));
        } catch (HudEditRejectedException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new HudEditRejectedException("HUD edit '" + label + "' failed.", failure);
        }
        if (candidate == null) {
            throw new HudEditRejectedException("HUD edit '" + label + "' must return a document.");
        }
        candidate = copy(candidate);
        HudValidationResult structural = validateStructural(candidate);
        if (resources != null) validateResources(candidate, resources);

        String serialized = serialize(candidate);
        return new Prepared(candidate, structural, serialized, !serialized.equals(currentState().serializedDocument()));
    }

    private void commit(String label, Prepared prepared, Selection policy) {
        State next = new State(nextRevision, label.trim(), prepared.serialized, asset.skinId, policy);
        installPreview(asset, next, prepared.structural, policy);
        nextRevision++;
        while (states.size() > cursor + 1) states.remove(states.size() - 1);
        states.add(next);
        cursor = states.size() - 1;
        authoredDocument = prepared.structural.validatedDocument();
        published();
    }

    /**
     * Changes the HUD Screen Skin through the same atomic preview and history boundary.
     */
    public void editSkin(String label, String skinId) {
        editSkin(label, skinId, null, null);
    }

    void editSkin(String label, String skinId, Runnable check,
                  java.util.function.BiConsumer<HudDocumentV1, HudValidationResult> preview) {
        transaction(check, () -> {
            changeSkin(label, skinId, preview);
            return null;
        });
    }

    private void changeSkin(String label, String skinId,
                            java.util.function.BiConsumer<HudDocumentV1, HudValidationResult> preview) {
        ensureOpen();
        if (label == null || label.isBlank()) throw new IllegalArgumentException("HUD edit label is required.");
        HudScreenAsset candidateAsset = copyAsset(asset);
        candidateAsset.skinId = skinId;
        try {
            candidateAsset.validate();
        } catch (IllegalArgumentException failure) {
            throw new HudEditRejectedException("The HUD Screen Skin reference is invalid: "
                    + message(failure), failure);
        }
        if (Objects.equals(candidateAsset.skinId, asset.skinId)) {
            return;
        }

        HudDocumentV1 candidateDocument = copy(authoredDocument.document());
        HudValidationResult structural = validateStructural(candidateDocument);
        if (preview != null) {
            preview.accept(candidateDocument, structural);
            checkInstall();
            return;
        }
        Selection policy = guard == null ? Selection.NATIVE : Selection.PRESERVE;
        State next = new State(nextRevision, label.trim(), serialize(candidateDocument), candidateAsset.skinId, policy);
        installPreview(candidateAsset, next, structural, policy);
        nextRevision++;
        while (states.size() > cursor + 1) {
            states.remove(states.size() - 1);
        }
        states.add(next);
        cursor = states.size() - 1;
        asset.skinId = candidateAsset.skinId;
        authoredDocument = structural.validatedDocument();
        published();
    }

    public boolean undo() {
        return undo(null);
    }

    boolean undo(Runnable guard) {
        return transaction(guard, () -> canUndo() && moveTo(cursor - 1, HistoryNavigation.UNDO));
    }

    public boolean redo() {
        return transaction(null, () -> canRedo() && moveTo(cursor + 1, HistoryNavigation.REDO));
    }

    /**
     * Stable only within this edit session; useful for UI state coupled to one authored revision.
     */
    public long currentRevision() {
        ensureOpen();
        return currentState().revision();
    }

    /**
     * Advances the baseline only after persistence has succeeded.
     */
    public void markSaved() {
        ensureOpen();
        requirePublished();
        long previous = savedRevision;
        savedRevision = currentState().revision();
        if (previous != savedRevision) notifyListeners();
    }

    private boolean moveTo(int nextCursor, HistoryNavigation navigation) {
        long previousRevision = currentState().revision();
        State nextState = states.get(nextCursor);
        HudDocumentV1 candidate = deserialize(nextState.serializedDocument());
        HudScreenAsset candidateAsset = copyAsset(asset);
        candidateAsset.skinId = nextState.skinId();
        HudValidationResult structural = validateStructural(candidate);
        installPreview(candidateAsset, nextState, structural,
                navigation == HistoryNavigation.UNDO ? currentState().selection.inverse() : nextState.selection);
        cursor = nextCursor;
        asset.skinId = candidateAsset.skinId;
        authoredDocument = structural.validatedDocument();
        published();
        notifyHistoryNavigation(new HistoryNavigationEvent(navigation, previousRevision,
                currentState().revision()));
        return true;
    }

    private void installPreview(HudScreenAsset candidateAsset, State target,
                                HudValidationResult structural, Selection policy) {
        if (activePreview == null) {
            if (guard != null) {
                throw new HudEditRejectedException("Active HUD preview required.");
            }
            return;
        }
        selection = policy;
        installing = true;
        try {
            // The installer may retain its own mutable copy, including on rejected navigation.
            activePreview.installCandidate(copyAsset(candidateAsset), deserialize(target.serializedDocument()), structural);
        } catch (HudEditRejectedException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new HudEditRejectedException("HUD preview rejected the candidate: "
                    + message(failure), failure);
        } finally {
            installing = false;
            selection = Selection.NATIVE;
        }
    }

    private HudValidationResult validateStructural(HudDocumentV1 candidate) {
        HudValidationResult result = validator.validate(candidate);
        if (!result.isValid()) throw new HudEditRejectedException(validationMessage(result));
        return result;
    }

    private void validateResources(HudDocumentV1 candidate, HudResourceCatalog resources) {
        HudValidationResult result = validator.validate(candidate, resources);
        if (!result.isValid()) throw new HudEditRejectedException(validationMessage(result));
    }

    private State currentState() {
        return states.get(cursor);
    }

    private String serialize(HudDocumentV1 document) {
        return codec.write(document);
    }

    private HudDocumentV1 deserialize(String serialized) {
        return codec.read(serialized);
    }

    private HudDocumentV1 copy(HudDocumentV1 document) {
        return codec.read(codec.write(document));
    }

    private static HudScreenAsset copyAsset(HudScreenAsset source) {
        HudScreenAsset copy = new HudScreenAsset();
        copy.schemaVersion = source.schemaVersion;
        copy.documentId = source.documentId;
        copy.skinId = source.skinId;
        copy.atlasId = source.atlasId;
        copy.textureProfileId = source.textureProfileId;
        return copy;
    }

    private static String validationMessage(HudValidationResult result) {
        StringBuilder out = new StringBuilder("HUD candidate validation failed:");
        result.issues().forEach(issue -> out.append("\n").append(issue.code())
                .append(" at ").append(issue.path()).append(": ").append(issue.message()));
        return out.toString();
    }

    private static String message(Throwable failure) {
        return failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
    }

    private void notifyListeners() {
        for (Runnable listener : List.copyOf(listeners)) {
            try {
                listener.run();
            } catch (RuntimeException failure) {
                if (com.badlogic.gdx.Gdx.app != null)
                    com.badlogic.gdx.Gdx.app.error("HudDocumentEditSession", "HUD edit observer failed after publication", failure);
            }
        }
    }

    private void notifyAuthoredPublicationListeners() {
        for (AuthoredPublicationListener listener : List.copyOf(publicationListeners)) {
            try {
                listener.authoredDocumentPublished(this);
            } catch (RuntimeException failure) {
                if (com.badlogic.gdx.Gdx.app != null)
                    com.badlogic.gdx.Gdx.app.error("HudDocumentEditSession",
                            "HUD authored-publication observer failed after publication", failure);
            }
        }
    }

    private void notifyHistoryNavigation(HistoryNavigationEvent event) {
        for (HistoryNavigationListener listener : List.copyOf(historyNavigationListeners)) {
            try {
                listener.historyNavigated(event);
            } catch (RuntimeException failure) {
                if (com.badlogic.gdx.Gdx.app != null)
                    com.badlogic.gdx.Gdx.app.error("HudDocumentEditSession",
                            "HUD history-navigation observer failed after publication", failure);
            }
        }
    }

    private ValidatedHudDocument requirePublished() {
        if (installing) {
            throw new IllegalStateException("HUD preview installation in progress.");
        }
        if (authoredDocument == null) {
            // Preserve the codec's rejection of snapshot reads after close.
            throw new IllegalArgumentException("HUD document is required.");
        }
        return authoredDocument;
    }

    private void ensureOpen() {
        if (closed) throw new IllegalStateException("HUD edit session is closed.");
    }

    @Override
    public void close() {
        if (closed) return;
        if (busy) {
            throw new IllegalStateException("HUD transaction in progress.");
        }
        closed = true;
        activePreview = null;
        listeners.clear();
        publicationListeners.clear();
        historyNavigationListeners.clear();
        states.clear();
        authoredDocument = null;
    }
}
