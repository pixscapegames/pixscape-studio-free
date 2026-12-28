package games.pixscape.studio.service.hud;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.runtime.hud.HudScreenAssetId;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.event.Notifications;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.Command;

import java.util.List;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * One history-backed mutation seam for a Scene's authored default HUD association.
 */
public final class SceneHudAssociationService {
    private final Supplier<FileHandle> projectDir;
    private final Supplier<ProjectConfig> configuration;
    private final HudDocumentPersistenceService persistence;
    private final Consumer<String> invalidateScene;
    private final BiConsumer<String, String> associationChanged;

    public SceneHudAssociationService(Supplier<FileHandle> projectDir,
                                      Supplier<ProjectConfig> configuration,
                                      HudDocumentPersistenceService persistence,
                                      Consumer<String> invalidateScene,
                                      BiConsumer<String, String> associationChanged) {
        this.projectDir = Objects.requireNonNull(projectDir);
        this.configuration = Objects.requireNonNull(configuration);
        this.persistence = Objects.requireNonNull(persistence);
        this.invalidateScene = Objects.requireNonNull(invalidateScene);
        this.associationChanged = Objects.requireNonNull(associationChanged);
    }

    public boolean canAssociate(SceneEditorDocument document, String screenId) {
        return target(document) != null && resolveValidScreenId(screenId) != null;
    }

    public boolean associate(SceneEditorDocument document, String screenId) {
        return screenId != null && apply(prepare(document, screenId)) != null;
    }

    public boolean remove(SceneEditorDocument document) {
        return apply(prepare(document, null)) != null;
    }

    /** Detached projection. Keep the raw value for conflict checks and exact native Undo. */
    public record Change(String before, String after) {
        public String canonicalBefore() {
            try {
                return HudScreenAssetId.normalizeOptional(before);
            } catch (IllegalArgumentException malformed) {
                return null;
            }
        }

        public boolean effective() {
            return after == null ? before != null && !before.isBlank() : !after.equals(canonicalBefore());
        }
    }

    /** UI-thread binding. Only the detached change may outlive a preparation pass. */
    public static final class Prepared {
        private final SceneEditorDocument document;
        private final Target target;
        private final Change change;
        private final long revision;

        private Prepared(SceneEditorDocument document, Target target, String after) {
            this.document = document;
            this.target = target;
            this.change = new Change(target.scene.defaultHudScreenId, after);
            this.revision = document.context().historyManager().getMutationRevision();
        }

        public Change change() {
            return change;
        }
    }

    /** Native drag and drop requires only an admissible descriptor. */
    public Prepared prepare(SceneEditorDocument document, String screenId) {
        String canonical = screenId == null ? null : resolveValidScreenId(screenId);
        return screenId != null && canonical == null ? null : bind(document, canonical);
    }

    public Prepared prepareVerified(SceneEditorDocument document, SceneHudSource.Proof proof) {
        FileHandle root = projectDir.get();
        if (root == null || !root.file().toPath().toAbsolutePath().normalize().equals(proof.source().directory())
                || !proof.current()) {
            return null;
        }
        return bind(document, proof.source().screenId());
    }

    private Prepared bind(SceneEditorDocument document, String screenId) {
        Target target = target(document);
        if (target == null) {
            return null;
        }
        return new Prepared(document, target, screenId);
    }

    public Command apply(Prepared plan) {
        return apply(plan, () -> {});
    }

    public Command apply(Prepared plan, Runnable check) {
        if (plan == null || !plan.change.effective() || !plan.target.equals(target(plan.document))) {
            return null;
        }
        var history = plan.document.context().historyManager();
        var step = new Assignment(plan.target.scene, plan.change);
        if (history.getMutationRevision() != plan.revision || !step.matches(false)) {
            return null;
        }
        String tag = plan.target.sceneTag;
        Change change = plan.change;
        var command = new AtomicCommand(step.label(), List.of(step), (committed, undo, first) -> {
            if (committed) {
                present(tag, undo ? change.before : change.after);
            }
        });
        check.run();
        try {
            history.execute(command);
        } catch (IllegalStateException observer) {
            if (history.undoHead() != command || history.getMutationRevision() != plan.revision + 1
                    || !step.matches(true)) {
                throw observer;
            }
        }
        return command.failure() == null ? command : null;
    }

    private void present(String tag, String value) {
        var notices = new Notifications();
        notices.run(() -> invalidateScene.accept(tag));
        notices.run(() -> associationChanged.accept(tag, value));
        if (notices.failure() != null) {
            System.getLogger(SceneHudAssociationService.class.getName()).log(
                    System.Logger.Level.WARNING, "Scene HUD changed but refresh failed", notices.failure());
        }
    }

    private String resolveValidScreenId(String screenId) {
        try {
            String canonical = HudScreenAssetId.normalize(screenId);
            FileHandle root = projectDir.get();
            if (root == null) {
                return null;
            }
            persistence.loadAsset(root, canonical);
            return canonical;
        } catch (RuntimeException failure) {
            return null;
        }
    }

    private Target target(SceneEditorDocument document) {
        if (document == null || document.isClosed() || document.context().isDisposed()) {
            return null;
        }
        ProjectConfig cfg = configuration.get();
        String id = document.key().domainId();
        if (cfg == null || !Objects.equals(id, document.context().sceneIdentity())) {
            return null;
        }
        SceneMeta current = cfg.getCurrentSceneMeta();
        if (id.equals(cfg.canonicalSceneTagFor(current))) {
            return new Target(current, id);
        }
        // A drop can also be bound to a non-current Scene tab.
        for (String name : cfg.getSceneNames()) {
            SceneMeta scene = cfg.getSceneMeta(name);
            if (id.equals(cfg.canonicalSceneTagFor(scene))) {
                return new Target(scene, id);
            }
        }
        return null;
    }

    private record Target(SceneMeta scene, String sceneTag) {
    }

    private record Assignment(SceneMeta scene, Change change) implements AtomicCommand.Step, Command {
        @Override
        public int index() {
            return 0;
        }

        @Override
        public Command command() {
            return this;
        }

        @Override
        public boolean matches(boolean after) {
            return Objects.equals(scene.defaultHudScreenId, after ? change.after : change.before);
        }

        @Override
        public String label() {
            return change.after == null ? "Remove Scene HUD" : "Set Scene HUD";
        }

        @Override
        public void redo() {
            scene.defaultHudScreenId = change.after;
        }

        @Override
        public void undo() {
            scene.defaultHudScreenId = change.before;
        }
    }
}
