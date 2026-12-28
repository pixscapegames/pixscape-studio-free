package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.glutils.ShaderProgram;
import com.badlogic.gdx.math.Rectangle;
import games.pixscape.runtime.configuration.AtlasFilter;
import games.pixscape.runtime.helper.RuntimeFs;
import games.pixscape.runtime.hud.*;
import games.pixscape.runtime.hud.document.HudDocumentV1;
import games.pixscape.runtime.hud.document.HudDocumentValidator;
import games.pixscape.runtime.hud.document.HudValidationResult;
import games.pixscape.runtime.service.ShaderRegistry;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.SceneMeta;
import games.pixscape.studio.service.hud.HudEditRejectedException;
import games.pixscape.studio.service.runtimeavailability.SceneHudEnvironmentPaths;
import games.pixscape.studio.service.runtimeavailability.SceneHudRuntimePreparationService;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Non-interactive Runtime-style HUD composition drawn over the active Studio Scene canvas.
 */
public final class SceneHudCompositionRenderer implements AutoCloseable {
    record Association(String projectRoot, String sceneTag, String screenId) {
    }

    interface PreparationAccess {
        String requestPreview(String sceneTag, String screenId);

        long previewGeneration(String sceneTag, String screenId);

        long resourceGeneration(String sceneTag);
    }

    interface View extends AutoCloseable {
        void resize(int screenX, int screenY, int width, int height);

        void act(float delta);

        void draw();

        default void applyFilter(AtlasFilter.Pair filter) {
        }

        default boolean recompose(Association association) {
            return false;
        }

        @Override
        void close();
    }

    @FunctionalInterface
    interface AssociationResolver {
        Association resolve(String sceneIdentity);
    }

    @FunctionalInterface
    interface ViewFactory {
        View create(Association association);
    }

    private final AssociationResolver associationResolver;
    private final PreparationAccess preparation;
    private final ViewFactory viewFactory;
    private final Consumer<RuntimeException> errorHandler;
    private final Set<Association> hiddenAssociations = new HashSet<>();
    // One owner per environment, shared by tabs using the same presentation root.
    // Keep at most the current view and two recently displayed ones.
    private static final int MAX_VIEWS = 3;
    private static final class Presentation {
        final Association source;
        final Set<String> scenes = new HashSet<>();
        View view;
        long installedGeneration;
        long resourceGeneration;

        Presentation(Association source) {
            this.source = source;
        }
    }

    private final LinkedHashMap<Association, Presentation> presentations = new LinkedHashMap<>(4, .75f, true);
    private String selectedScene;
    private Association association;
    private Presentation active;
    private long attemptedGeneration;
    private boolean drawnSinceSelection;
    private int screenX = Integer.MIN_VALUE;
    private int screenY = Integer.MIN_VALUE;
    private int screenWidth = -1;
    private int screenHeight = -1;
    private boolean closed;

    public SceneHudCompositionRenderer(Supplier<FileHandle> projectDir,
                                       Supplier<ProjectConfig> configuration,
                                       SceneHudRuntimePreparationService preparation) {
        Objects.requireNonNull(projectDir, "projectDir");
        Objects.requireNonNull(configuration, "configuration");
        Objects.requireNonNull(preparation, "preparation");
        this.associationResolver = sceneIdentity -> resolveAssociation(
                projectDir.get(), configuration.get(), sceneIdentity);
        this.preparation = new PreparationAccess() {
            @Override
            public String requestPreview(String sceneTag, String screenId) {
                return preparation.requestPreview(sceneTag, screenId);
            }

            @Override
            public long previewGeneration(String sceneTag, String screenId) {
                return preparation.previewGeneration(sceneTag, screenId);
            }

            @Override
            public long resourceGeneration(String sceneTag) {
                return preparation.resourceGeneration(sceneTag);
            }
        };
        this.viewFactory = next -> createRuntimeView(next, preparation, configuration.get().hudFilters());
        this.errorHandler = failure -> {
            if (Gdx.app != null) {
                Gdx.app.error("SceneHudComposition", failure.getMessage(), failure);
            }
        };
    }

    SceneHudCompositionRenderer(AssociationResolver associationResolver,
                                PreparationAccess preparation,
                                ViewFactory viewFactory,
                                Consumer<RuntimeException> errorHandler) {
        this.associationResolver = Objects.requireNonNull(associationResolver);
        this.preparation = Objects.requireNonNull(preparation);
        this.viewFactory = Objects.requireNonNull(viewFactory);
        this.errorHandler = Objects.requireNonNull(errorHandler);
    }

    public void render(String sceneIdentity, Rectangle canvasBounds, float delta) {
        if (closed || canvasBounds == null) return;
        // Association edits explicitly invalidate this selection, including a formerly empty slot.
        if (!Objects.equals(selectedScene, sceneIdentity)) {
            select(associationResolver.resolve(sceneIdentity));
            selectedScene = sceneIdentity;
        }
        if (active == null) {
            return;
        }

        Association source = active.source;
        long generation = preparation.previewGeneration(source.sceneTag(), source.screenId());
        if (generation > 0L && generation != attemptedGeneration) {
            attemptedGeneration = generation;
            long resources = preparation.resourceGeneration(source.sceneTag());
            try {
                if (active.view == null || resources != active.resourceGeneration || !active.view.recompose(source)) {
                    installCandidate(source, resources);
                }
                active.installedGeneration = generation;
            } catch (RuntimeException failure) {
                errorHandler.accept(failure);
            }
        }
        View activeView = active.view;
        // A failed refresh can keep the last good frame of the same visible HUD.
        // Never introduce an outdated composition on entry to a different tab.
        if (!drawnSinceSelection && (generation == 0L || generation != active.installedGeneration)) {
            return;
        }
        if (activeView == null || hiddenAssociations.contains(association)) {
            return;
        }

        int x = Math.round(canvasBounds.x);
        int y = Math.round(canvasBounds.y);
        int width = Math.round(canvasBounds.width);
        int height = Math.round(canvasBounds.height);
        if (width <= 0 || height <= 0) return;
        try {
            if (x != screenX || y != screenY || width != screenWidth || height != screenHeight) {
                activeView.resize(x, y, width, height);
                screenX = x;
                screenY = y;
                screenWidth = width;
                screenHeight = height;
            }
            activeView.act(delta);
            activeView.draw();
            drawnSinceSelection = true;
        } catch (RuntimeException failure) {
            try {
                clearView(active);
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            errorHandler.accept(failure);
        }
    }

    private void select(Association next) {
        drawnSinceSelection = false;
        association = next;
        active = null;
        resetBounds();
        if (next == null) {
            return;
        }
        String tag = preparation.requestPreview(next.sceneTag(), next.screenId());
        Association source = tag.equals(next.sceneTag()) ? next : new Association(next.projectRoot(), tag, next.screenId());
        active = presentations.computeIfAbsent(source, Presentation::new);
        active.scenes.add(next.sceneTag());
        attemptedGeneration = active.view == null ? 0L : active.installedGeneration;
        if (presentations.size() > MAX_VIEWS) {
            clearView(presentations.pollFirstEntry().getValue());
        }
    }

    void suspend() {
        selectedScene = null;
        association = null;
        active = null;
    }

    void associationChanged(String sceneTag) {
        releaseScene(sceneTag, true);
    }

    void releaseScene(String sceneTag) {
        releaseScene(sceneTag, false);
    }

    private void releaseScene(String sceneTag, boolean changedRoot) {
        if (sceneTag.equals(selectedScene)) {
            suspend();
        }
        var entries = presentations.values().iterator();
        while (entries.hasNext()) {
            Presentation entry = entries.next();
            // Replacing an atlas owner's root also invalidates any borrowing tabs.
            entry.scenes.remove(sceneTag);
            if (entry.scenes.isEmpty() || changedRoot && entry.source.sceneTag().equals(sceneTag)) {
                entries.remove();
                if (active == entry) {
                    suspend();
                }
                clearView(entry);
            }
        }
    }

    public void onProjectChanging() {
        suspend();
        for (Presentation entry : presentations.values()) {
            try {
                clearView(entry);
            } catch (RuntimeException failure) {
                errorHandler.accept(failure);
            }
        }
        presentations.clear();
        hiddenAssociations.clear();
    }

    public boolean isVisible(String sceneIdentity) {
        Association target = associationResolver.resolve(sceneIdentity);
        return target == null || visible(target);
    }

    boolean visible(Association target) {
        return !hiddenAssociations.contains(target);
    }

    public void setVisible(String sceneIdentity, boolean visible) {
        if (closed) return;
        Association target = associationResolver.resolve(sceneIdentity);
        if (target == null) return;
        if (visible) hiddenAssociations.remove(target);
        else hiddenAssociations.add(target);
    }

    public void applyFilter(AtlasFilter.Pair filter) {
        for (Presentation entry : presentations.values()) {
            if (entry.view != null) {
                entry.view.applyFilter(filter);
            }
        }
    }

    private void installCandidate(Association next, long resources) {
        View candidate = viewFactory.create(next);
        View previous = active.view;
        active.view = candidate;
        active.resourceGeneration = resources;
        resetBounds();
        if (previous != null) {
            previous.close();
        }
    }

    private static View createRuntimeView(Association association,
                                          SceneHudRuntimePreparationService preparation,
                                          AtlasFilter.Pair filter) {
        FileHandle project = new FileHandle(association.projectRoot());
        var loaded = preparation.previewDocument(association.sceneTag(), association.screenId());
        HudScreenAsset asset = loaded.asset();
        HudDocumentV1 document = loaded.document();
        asset.validate();

        HudDocumentValidator validator = new HudDocumentValidator();
        HudValidationResult structural = validator.validate(document);
        requireValid(HudDocumentValidationException.Phase.STRUCTURAL,
                asset.documentId, structural);
        HudResourceRequirements requirements =
                HudResourceRequirements.from(structural.validatedDocument());
        String skinId = requirements.requiresSkin()
                ? requireSkinId(asset, association.screenId()) : null;

        HudResources resources = null;
        HudSession session = null;
        try {
            if (requirements.bitmapFontAssetIds().isEmpty()) {
                resources = HudResources.prepareEnvironment(
                        project,
                        SceneHudEnvironmentPaths.atlasId(association.sceneTag()),
                        HudTextureProfile.DEFAULT_ID,
                        skinId == null ? List.of() : List.of(skinId));
            } else {
                resources = HudResources.prepareEnvironmentWithFonts(
                        project,
                        SceneHudEnvironmentPaths.atlasId(association.sceneTag()),
                        HudTextureProfile.DEFAULT_ID,
                        skinId == null ? List.of() : List.of(skinId),
                        preparation.previewFonts(association.sceneTag()));
            }
            resources.setAtlasFilter(filter);
            HudSelectedResources selected = resources.select(skinId);
            HudValidationResult resourceAware = validator.validate(document, selected);
            requireValid(HudDocumentValidationException.Phase.RESOURCE_AWARE,
                    asset.documentId, resourceAware);
            ShaderProgram shader = ShaderRegistry.get(RuntimeFs.HUD_TEXTURE_ARRAY);
            if (shader == null) {
                throw new IllegalStateException("Runtime HUD shader is unavailable.");
            }
            session = HudSession.create(asset, resources, shader);
            session.install(new HudMaterializer().materialize(
                    resourceAware.validatedDocument(), selected));
            return new RuntimeView(resources, session, preparation);
        } catch (RuntimeException failure) {
            if (session != null) session.dispose();
            if (resources != null) resources.dispose();
            throw failure;
        }
    }

    static Association resolveAssociation(FileHandle project,
                                          ProjectConfig configuration,
                                          String sceneIdentity) {
        if (project == null || configuration == null || sceneIdentity == null) return null;
        for (String sceneName : configuration.getSceneNames()) {
            SceneMeta scene = configuration.getSceneMeta(sceneName);
            String sceneTag = configuration.canonicalSceneTagFor(scene);
            if (!Objects.equals(sceneIdentity, sceneTag)) continue;
            String screenId;
            try {
                screenId = HudScreenAssetId.normalizeOptional(scene.defaultHudScreenId);
            } catch (RuntimeException failure) {
                return null;
            }
            return screenId == null ? null
                    : new Association(project.path(), sceneTag, screenId);
        }
        return null;
    }

    private static String requireSkinId(HudScreenAsset asset, String screenId) {
        String skinId = asset.skinId == null || asset.skinId.isBlank()
                ? null : asset.skinId.trim().replace('\\', '/');
        if (skinId == null) {
            throw new IllegalArgumentException("HUD " + screenId + " requires skinId.");
        }
        return skinId;
    }

    private static void requireValid(HudDocumentValidationException.Phase phase,
                                     String documentId,
                                     HudValidationResult validation) {
        if (!validation.isValid()) {
            throw new HudEditRejectedException("HUD document validation failed during "
                    + phase + " for " + documentId + ": " + validation.issues());
        }
    }

    private static void clearView(Presentation entry) {
        View previous = entry.view;
        entry.view = null;
        if (previous != null) {
            previous.close();
        }
    }

    private void resetBounds() {
        screenX = Integer.MIN_VALUE;
        screenY = Integer.MIN_VALUE;
        screenWidth = -1;
        screenHeight = -1;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        onProjectChanging();
    }

    private static final class RuntimeView implements View {
        private HudResources resources;
        private HudSession session;
        private final SceneHudRuntimePreparationService preparation;

        private RuntimeView(HudResources resources, HudSession session,
                            SceneHudRuntimePreparationService preparation) {
            this.resources = resources;
            this.session = session;
            this.preparation = preparation;
        }

        @Override
        public boolean recompose(Association association) {
            var loaded = preparation.previewDocument(association.sceneTag(), association.screenId());
            loaded.asset().validate();
            var validator = new HudDocumentValidator();
            var structural = validator.validate(loaded.document());
            requireValid(HudDocumentValidationException.Phase.STRUCTURAL,
                    loaded.asset().documentId, structural);
            var requirements = HudResourceRequirements.from(structural.validatedDocument());
            String skinId = requirements.requiresSkin()
                    ? requireSkinId(loaded.asset(), association.screenId()) : null;
            HudSelectedResources selected = resources.select(skinId);
            var validated = validator.validate(loaded.document(), selected);
            requireValid(HudDocumentValidationException.Phase.RESOURCE_AWARE,
                    loaded.asset().documentId, validated);
            MaterializedHud materialized = new HudMaterializer().materialize(
                    validated.validatedDocument(), selected);
            try {
                session.install(materialized);
            } catch (RuntimeException failure) {
                // install may have adopted the candidate before old-content disposal failed.
                // Only a still-detached candidate remains ours to release.
                if (materialized.root().getParent() == null) materialized.dispose();
                throw failure;
            }
            return true;
        }

        @Override
        public void resize(int screenX, int screenY, int width, int height) {
            if (session != null) session.resizeUnscaled(screenX, screenY, width, height);
        }

        @Override
        public void act(float delta) {
            if (session != null) session.act(delta);
        }

        @Override
        public void applyFilter(AtlasFilter.Pair filter) {
            resources.setAtlasFilter(filter);
        }

        @Override
        public void draw() {
            if (session != null) session.draw();
        }

        @Override
        public void close() {
            RuntimeException failure = null;
            if (session != null) {
                try {
                    session.dispose();
                } catch (RuntimeException disposalFailure) {
                    failure = disposalFailure;
                }
            }
            if (resources != null) {
                try {
                    resources.dispose();
                } catch (RuntimeException disposalFailure) {
                    if (failure == null) failure = disposalFailure;
                }
            }
            session = null;
            resources = null;
            if (failure != null) throw failure;
        }
    }
}
