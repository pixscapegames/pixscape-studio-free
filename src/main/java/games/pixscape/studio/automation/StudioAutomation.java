package games.pixscape.studio.automation;

import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.studio.service.physics.PhysicsJointPropertyService;
import games.pixscape.studio.service.physics.PhysicsJointEditService;
import games.pixscape.studio.service.physics.PhysicsBodyLifecycleService;
import games.pixscape.studio.service.physics.PhysicsShapeEditService;
import games.pixscape.studio.service.physics.PhysicsShapePropertyService;
import games.pixscape.studio.service.physics.PhysicsBodyPropertyService;
import games.pixscape.studio.service.physics.ScenePhysicsSettingsService;
import games.pixscape.studio.history.commands.EditSpatialFootprintCommand;
import games.pixscape.studio.history.commands.EditActorSpatialRectangleCommand;
import games.pixscape.studio.service.property.SpatialActorProperties;
import games.pixscape.studio.service.property.EntityPropertyService;
import com.artemis.Aspect;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.SpatialActorTransition;
import games.pixscape.studio.history.commands.SpatialLayerTransition;
import games.pixscape.studio.history.commands.SpatialActorTransition.Action;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.ItemMove;
import games.pixscape.studio.history.commands.GroupCreation;
import games.pixscape.studio.history.commands.CreateEntityCommand;
import games.pixscape.studio.history.commands.GizmoTransformCommand;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.ops.EditorOps;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.property.LayerPropertyService.Patch;
import games.pixscape.studio.service.property.SceneBatch;
import games.pixscape.studio.service.CanvasView;
import games.pixscape.studio.service.EntityEditMode;
import games.pixscape.studio.service.LayerService;
import games.pixscape.studio.service.SceneService;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.studio.service.asset.GameObjectPublication;
import games.pixscape.studio.service.asset.ModelResources;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationResult;
import games.pixscape.studio.service.gameobject.GameObjectAssetService;
import games.pixscape.studio.service.gameobject.GameObjectCatalog;
import games.pixscape.studio.service.gameobject.GameObjectIndex;
import games.pixscape.studio.service.gameobject.InstancePlan;
import games.pixscape.studio.service.gameobject.InstanceState;
import games.pixscape.studio.service.gameobject.GameObjectInspection;
import games.pixscape.studio.service.gameobject.GameObjectModel;
import games.pixscape.studio.service.hud.HudDocumentPersistenceService;
import games.pixscape.studio.service.hud.HudEditorSession;
import games.pixscape.studio.service.hud.HudScreenCatalog;
import games.pixscape.studio.service.hud.HudScreenPublication;
import games.pixscape.studio.service.hud.SceneHudAssociationService;
import games.pixscape.studio.service.hud.SceneHudSource;
import games.pixscape.studio.service.asset.AnimationImportService;
import games.pixscape.studio.service.asset.PlacementSource;
import games.pixscape.studio.service.asset.ImageImportService;
import games.pixscape.studio.service.asset.ImageImportSource;
import games.pixscape.studio.service.asset.ParticleImportService;
import games.pixscape.studio.service.property.EntityPropertyService.Key;
import games.pixscape.studio.service.property.EntityPropertyService.Status;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** One client session. All calls, including reads and reference resolution, run on the Studio thread. */
public final class StudioAutomation {
    public record Position(float x, float y) {
        public Position {
            require(Float.isFinite(x) && Float.isFinite(y), "INVALID_COORDINATES");
        }
    }

    public record Page(int offset, int limit) {
        public Page {
            require(offset >= 0 && limit > 0 && limit <= 100, "INVALID_PAGE");
        }

        boolean includes(int index) {
            return index >= offset && index - offset < limit;
        }
    }

    public record Sprite(String entityRef, Position position) {}
    public record Layer(String layerRef, String type, boolean locked) {}
    public record Scene(String name, String sceneRef, long revision, Layer activeLayer, List<Sprite> sprites,
                        int offset, int limit, int total, int cursor, boolean dirty,
                        int entityTotal, int layerTotal, String editingMode, boolean viewportAvailable) {}
    public record Read(String sceneRef, Long expectedRevision) {}
    public record Filter(String layerRef, String kind, String nameContains) {}
    public record Placeable(String assetRef, String assetType, String name) {}
    public record Catalogue(List<Placeable> assets, int offset, int limit, int total) {}
    public record Asset(String assetRef, String name) {}
    public record Assets(List<Asset> images, int offset, int limit, int total) {}
    public record Edit(String sceneRef, String layerRef, long expectedRevision, Position position) {}
    public record Change(String entityRef, Position before, Position position, boolean changed,
                         long revision, String undoToken) {}
    public sealed interface UndoResult permits Undone, LayerUndone, SceneUndone {
        boolean exists();
        long revision();

        default Position position() {
            return null;
        }
    }

    public record Undone(String entityRef, boolean exists, Position position, long revision) implements UndoResult {
    }

    public record LayerUndone(String layerRef, boolean exists, long revision) implements UndoResult {
    }

    public record SceneUndone(String sceneRef, boolean exists, long revision) implements UndoResult {
    }

    public static sealed class Failure extends RuntimeException {
        public final String key;
        public final String domain;
        public final Double missingSpace;

        public Failure(String code) {
            this(code, null);
        }

        Failure(String code, String key) {
            this(code, key, null);
        }

        Failure(String code, String key, String domain) {
            this(code, key, domain, null);
        }

        Failure(String code, String key, String domain, Double missingSpace) {
            super(code);
            this.missingSpace = missingSpace;
            this.key = key;
            this.domain = domain;
        }
    }

    public static final class BatchFailure extends Failure {
        public final int index;
        public final String operation;
        public final String phase;

        BatchFailure(String code, int index, String operation, String phase) {
            this(code, index, operation, phase, null);
        }

        BatchFailure(String code, int index, String operation, String phase, Double missingSpace) {
            super(code, null, null, missingSpace);
            this.index = index;
            this.operation = operation;
            this.phase = phase;
        }
    }

    private record Created(int stable, long historyId) {}
    sealed interface EditProof permits AssociationProof, GroupProof, MoveProof, InstanceProof, JointProof, BodyProof, PhysicsProof, PlacementProof, SpriteProof, PropertyProof, SceneStructure.Proof, BatchRequest.Proof,
            SceneLayers.Proof, SceneLayerDeletion.Proof {}
    private record PlacementProof(String layerRef, Created key, StudioImages.Item source,
                                  PlacementState state) implements EditProof {}
    private record SpriteProof(String layerRef, Position before, Position after) implements EditProof {}
    private record PropertyProof(int layerStable, long historyId, List<Key<?>> keys,
                                 Map<String, Object> before, Map<String, Object> after,
                                 SpatialActorProperties source, SpatialActorProperties applied) implements EditProof {
        boolean matchesSpatial(Command command, EntityPropertyService.Target target, boolean edited) {
            if (source == null) {
                return true;
            }
            return (edited ? applied : source).equals(target.spatialIdentity())
                    && (command instanceof EditSpatialFootprintCommand circle && circle.matchesState(edited)
                    || command instanceof EditActorSpatialRectangleCommand visual && visual.matchesState(edited));
        }
    }
    private record Undo(String token, long revision, int cursor, WeakReference<Command> head,
                        String ref, EditProof edit, SceneSpatial.Proof spatial, TiledDepthPlan.Proof depth,
                        VolumeProposal.Proof volume) {
        Undo {
            if ((edit == null ? 0 : 1) + (spatial == null ? 0 : 1) + (depth == null ? 0 : 1)
                    + (volume == null ? 0 : 1) != 1) {
                throw new IllegalArgumentException("Exactly one undo proof is required.");
            }
        }
    }

    private final EditorDocumentManager documents;
    private final Predicate<SceneEditorContext> ready;
    private final Supplier<EditorOps> ops;
    private final BooleanSupplier undoActive;
    private final StudioImages images;
    private final SceneService scenes;
    private ImportRequest pendingImport;
    private AnimationRequest pendingAnimation;
    private String animationToken;
    private ParticleRequest pendingParticle;
    private static final long IMPORT_TTL = java.time.Duration.ofMinutes(2).toNanos();
    private final BooleanSupplier normal;
    private final BooleanSupplier viewport;
    private final BooleanSupplier interactionIdle;
    private final CanvasView canvas;
    private final BooleanSupplier panning;
    private final SceneProperties propertiesCodec = new SceneProperties();
    private GameObjectReads gameObjects = new GameObjectReads();
    private SceneReferences entityRefs;
    private SceneReferences layerRefs;
    private final Map<String, Created> created = new HashMap<>();
    private WeakReference<SceneEditorDocument> owner = new WeakReference<>(null);
    private long generation;
    private int attachment;
    private String sceneRef;
    private int layerStable;
    private long layerRevision;
    private long recoveryFailures;
    private Undo last;
    private SceneStructure.Preview preview;
    private SceneLayerDeletion.Preview layerPreview;
    private BodyPreview bodyPreview;
    private JointPreview jointPreview;
    private ShapePreview shapePreview;
    private PhysicsPreview physicsPreview;
    private SceneSpatial.Preview spatialPreview;
    private final Map<String, PhysicsShapeReferences> physicsShapes = new java.util.LinkedHashMap<>(8, .75f, true);
    private final Map<List<?>, List<?>> physicsPages = new java.util.LinkedHashMap<>(16, .75f, true);
    private final Map<String, TiledVolumes> tiledVolumes = new java.util.LinkedHashMap<>(8, .75f, true);
    private final Map<List<?>, List<?>> tiledPages = new java.util.LinkedHashMap<>(64, .75f, true);

    public StudioAutomation(EditorDocumentManager documents, Predicate<SceneEditorContext> ready,
                            Supplier<EditorOps> ops, BooleanSupplier undoActive, SceneService scenes) {
        this(documents, ready, ops, undoActive, scenes, () -> true, () -> false, () -> true);
    }

    public StudioAutomation(EditorDocumentManager documents, Predicate<SceneEditorContext> ready,
                            Supplier<EditorOps> ops, BooleanSupplier undoActive, SceneService scenes,
                            BooleanSupplier normal, BooleanSupplier viewport, BooleanSupplier interactionIdle) {
        this(documents, ready, ops, undoActive, scenes, normal, viewport, interactionIdle, null, () -> false);
    }

    public StudioAutomation(EditorDocumentManager documents, Predicate<SceneEditorContext> ready,
                            Supplier<EditorOps> ops, BooleanSupplier undoActive, SceneService scenes,
                            BooleanSupplier normal, BooleanSupplier viewport, BooleanSupplier interactionIdle,
                            CanvasView canvas, BooleanSupplier panning) {
        this.canvas = canvas;
        this.panning = panning;
        this.interactionIdle = interactionIdle;
        this.normal = normal;
        this.viewport = viewport;
        this.documents = documents;
        this.ready = ready;
        this.ops = ops;
        this.undoActive = undoActive;
        this.scenes = scenes;
        this.images = new StudioImages(() -> scenes == null ? null : scenes.activeAssetMetaDatabase());
    }

    private SceneHudAssociationService associations;
    private BiPredicate<String, String> hudVisible;
    private HudCatalogSession catalog;
    private java.util.function.Consumer<String> hudCreated;

    public StudioAutomation withSceneHuds(SceneHudAssociationService service, BiPredicate<String, String> visible,
                                          java.util.function.Consumer<String> created) {
        associations = service;
        hudVisible = visible;
        hudCreated = created;
        return this;
    }

    private BooleanSupplier canOpenHud;
    private java.util.function.BiFunction<String, HudDocumentPersistenceService.Loaded, HudEditorSession.Status> openHud;
    private OpeningOffer openingOffer;
    private long openingTicket;

    public StudioAutomation withHudOpening(BooleanSupplier idle,
            java.util.function.BiFunction<String, HudDocumentPersistenceService.Loaded, HudEditorSession.Status> activate) {
        canOpenHud = idle;
        openHud = activate;
        return this;
    }

    public record HudDestination(String project, long activation, String screenRef, String id,
                              String instance, boolean active, SceneHudSource source) {
    }

    public record OpeningOffer(String ref, long expires, HudDestination target, SceneHudSource.Proof proof) {
    }

    public record Opening(long ticket, HudDestination target, OpeningOffer expected) {
    }

    private HudDestination destination(String ref) {
        var current = currentCatalog();
        String id = current.resolve(ref);
        require(id != null, "INVALID_REFERENCE");
        require(canOpenHud != null && canOpenHud.getAsBoolean() && interactionIdle.getAsBoolean()
                && !panning.getAsBoolean(), "BUSY");
        var tab = current.open(id);
        return new HudDestination(current.identity, documents.activationGeneration(), ref, id, current.instance(tab),
                tab != null && documents.activeDocument() == tab,
                tab == null ? SceneHudSource.capture(current.root, id, null) : null);
    }

    public Opening beginHudOpening(String ref, String confirmation) {
        var previous = openingOffer;
        openingOffer = null;
        long ticket = ++openingTicket;
        var target = destination(ref);
        if (confirmation != null) {
            require(previous != null && previous.ref.equals(confirmation)
                    && System.nanoTime() - previous.expires < 0, "PREVIEW_REQUIRED");
            require(previous.target.equals(target), "IMPACT_MISMATCH");
        }
        return new Opening(ticket, target, confirmation == null ? null : previous);
    }

    public Map<String, Object> finishHudOpening(Opening request, SceneHudSource.Verified verified, Runnable check) {
        check.run();
        var target = request.target;
        require(request.ticket == openingTicket && target.equals(destination(target.screenRef)), "IMPACT_MISMATCH");
        var proof = verified == null ? null : verified.proof();
        require(proof == null || proof.current(), "INVALID_HUD_SOURCE");
        var result = new LinkedHashMap<String, Object>();
        result.put("screenRef", target.screenRef);
        result.put("previewOnly", request.expected == null);
        result.put("effect", target.active ? "none" : target.instance == null ? "open" : "reactivate");
        result.put("activated", false);
        if (request.expected == null) {
            if (!target.active) {
                openingOffer = new OpeningOffer(reference(), System.nanoTime() + IMPORT_TTL, target, proof);
                result.put("previewRef", openingOffer.ref);
            }
            return result;
        }
        require(java.util.Objects.equals(request.expected.proof, proof), "IMPACT_MISMATCH");
        require(System.nanoTime() - request.expected.expires < 0, "PREVIEW_REQUIRED");
        check.run();
        try {
            var status = openHud.apply(target.id, verified == null ? null : verified.loaded());
            result.put("activated", true);
            result.put("status", status.name());
            return result;
        } catch (RuntimeException failed) {
            throw new Failure("ACTIVATION_FAILED");
        }
    }

    private record CreationOffer(String project, String ref, long expires, HudScreenPublication.Plan plan) {
    }

    public record Creation(String project, long ticket, java.nio.file.Path root, String name,
                           HudScreenPublication.Plan expected, long expires, HudScreenCatalog previous) {
    }

    private CreationOffer creationOffer;
    private long creationTicket;

    public Creation beginHudCreation(String name, String confirmation) {
        var previous = creationOffer;
        creationOffer = null;
        long ticket = ++creationTicket;
        var current = currentCatalog();
        if (confirmation != null) {
            require(previous != null && current.identity.equals(previous.project) && previous.ref.equals(confirmation)
                    && System.nanoTime() - previous.expires < 0, "PREVIEW_REQUIRED");
            require(name.equals(previous.plan.name()), "IMPACT_MISMATCH");
        }
        var request = new Creation(current.identity, ticket, current.root, name,
                confirmation == null ? null : previous.plan, confirmation == null ? 0L : previous.expires,
                current.listing);
        checkHudCreation(request);
        return request;
    }

    public void checkHudCreation(Creation request) {
        var current = currentCatalog();
        require(request.ticket == creationTicket && current.identity.equals(request.project), "INVALID_REFERENCE");
        require(request.expected == null || System.nanoTime() - request.expires < 0, "PREVIEW_REQUIRED");
        require(scenes == null || !scenes.isTilesetImportInProgress(), "BUSY");
        try {
            HudScreenPublication.checkOpen(request.name, documents.documents());
        } catch (HudScreenPublication.Conflict occupied) {
            throw new Failure(occupied.issue().name());
        }
    }

    public String offerHudCreation(Creation request, HudScreenPublication.Plan plan) {
        checkHudCreation(request);
        creationOffer = new CreationOffer(request.project, reference(), System.nanoTime() + IMPORT_TTL, plan);
        return creationOffer.ref;
    }

    public Map<String, Object> finishHudCreation(Creation request, HudScreenCatalog listing) {
        var current = currentCatalog();
        require(request.project.equals(current.identity), "OUTCOME_UNKNOWN");
        var result = new LinkedHashMap<String, Object>();
        if (listing != null && listing.contains(request.name) && current.listing == request.previous) {
            current.publish(listing);
            result.put("screenRef", current.row(request.name).get("screenRef"));
        }
        boolean pending = result.isEmpty();
        try {
            hudCreated.accept(request.name);
        } catch (RuntimeException late) {
            pending = true;
        }
        result.put("refreshPending", pending);
        return result;
    }

    public record CatalogQuery(Read scene, Page page) {
    }

    public record CatalogRead(String identity, long activation, java.nio.file.Path root,
                              HudScreenCatalog previous) {
    }

    private HudCatalogSession currentCatalog() {
        var config = ProjectConfig.getInstance();
        require(associations != null && config != null && config.projectDirectoryPath != null
                && !config.projectDirectoryPath.isBlank(), "NO_PROJECT");
        require(scenes == null || !scenes.isOpeningProject(), "BUSY");
        var root = java.nio.file.Path.of(config.projectDirectoryPath).toAbsolutePath().normalize();
        if (catalog == null || !catalog.matches(config, root)) {
            catalog = new HudCatalogSession(documents, StudioAutomation::reference, config, root);
        }
        return catalog;
    }

    public CatalogRead beginCatalog(CatalogQuery query) {
        var current = currentCatalog();
        if (query.scene != null) {
            checked(query.scene);
        }
        var page = query.page;
        if (page.offset != 0) {
            require(current.nextOffset == page.offset && current.limit == page.limit
                    && java.util.Objects.equals(current.scene, query.scene == null ? null : query.scene.sceneRef),
                    "RESTART_PAGINATION");
        }
        return new CatalogRead(current.identity, documents.activationGeneration(), current.root, current.listing);
    }

    public Map<String, Object> finishCatalog(CatalogQuery query, CatalogRead request, HudScreenCatalog listing) {
        var current = currentCatalog();
        require(request.identity.equals(current.identity) && request.activation == documents.activationGeneration()
                && request.previous == current.listing, "RESTART_PAGINATION");
        var context = query.scene == null ? null : checked(query.scene);
        current.publish(listing);
        var page = query.page;
        require(page.offset == 0 || request.previous == listing && page.offset == current.nextOffset,
                "RESTART_PAGINATION");
        int total = listing.names().size();
        int end = page.offset + Math.min(total - page.offset, page.limit);
        var result = new LinkedHashMap<String, Object>();
        result.put("view", "catalog");
        result.put("offset", page.offset);
        result.put("limit", page.limit);
        result.put("total", total);
        result.put("rows", listing.names().subList(page.offset, end).stream().map(current::row).toList());
        if (context != null) {
            var plan = associations.prepare((SceneEditorDocument) documents.activeDocument(), null);
            require(plan != null, "INVALID_REFERENCE");
            var change = plan.change();
            result.put("sceneRef", sceneRef);
            result.put("revision", context.historyManager().getMutationRevision());
            result.put("association", sceneAssociation(change.before(), change.canonicalBefore(), context));
        }
        current.scene = query.scene == null ? null : query.scene.sceneRef;
        current.limit = page.limit;
        current.nextOffset = end == total ? 0 : end;
        if (end < total) {
            result.put("nextOffset", end);
        }
        return result;
    }

    private Map<String, Object> sceneAssociation(String raw, String canonical, SceneEditorContext context) {
        if (raw == null || raw.isBlank()) {
            return Map.of("state", "none");
        }
        if (canonical == null) {
            return Map.of("state", "unresolved", "reason", "malformed");
        }
        String name = games.pixscape.runtime.hud.HudScreenAssetId.assetName(canonical);
        boolean visible = hudVisible.test(context.sceneIdentity(), canonical);
        if (!catalog.listing.contains(name)) {
            return Map.of("state", "unresolved", "reason", "missing", "locallyVisible", visible);
        }
        return Map.of("state", "resolved", "screen", catalog.row(name), "locallyVisible", visible);
    }

    private HudReads hud;

    public StudioAutomation withHud(Supplier<HudEditorSession> preview) {
        hud = new HudReads(documents, preview, StudioAutomation::reference, Failure::new);
        return this;
    }

    public HudReads hud() {
        require(hud != null, "NO_ACTIVE_HUD");
        return hud;
    }

    private SceneEditorDocument active(boolean inspection) {
        if (!(documents.activeDocument() instanceof SceneEditorDocument document) || document.isClosed()) {
            throw new Failure("NO_ACTIVE_SCENE");
        }
        var context = document.context();
        require(!context.isDisposed() && context.isInitialized() && context.isActive()
                && ready.test(context) && (inspection || normal.getAsBoolean())
                && context.historyManager().isIdle(), "BUSY");
        boolean changedScene = owner.get() != document || generation != context.generation()
                || attachment != context.attachCount();
        if (changedScene) {
            owner = new WeakReference<>(document);
            generation = context.generation();
            attachment = context.attachCount();
            sceneRef = reference();
            layerStable = -1;
            tiledVolumes.clear();
            tiledPages.clear();
            physicsShapes.clear();
            physicsPages.clear();
            gameObjects = new GameObjectReads();
            entityRefs = new SceneReferences(context, ref -> {
                tiledVolumes.remove(ref);
                physicsShapes.remove(ref);
                created.remove(ref);
                propertiesCodec.forget(ref);
            });
            layerRefs = new SceneReferences(context);
            created.clear();
            images.clear();
            pendingImport = null;
            pendingAnimation = null;
            pendingParticle = null;
            propertiesCodec.clear();
        }
        // Native Undo and Redo can also fail while the head and applied revision stay unchanged.
        long failures = context.historyManager().getRecoveryFailures();
        if (changedScene || recoveryFailures != failures) {
            recoveryFailures = failures;
            last = null;
            associationPreview = null;
            physicsPreview = null;
            bodyPreview = null;
            shapePreview = null;
            jointPreview = null;
            pendingDrop = null;
            pendingPublication = null;
            pendingMove = null;
            preview = null;
            layerPreview = null;
            spatialPreview = null;
        }
        return document;
    }

    private SceneEditorContext active(String requested) {
        var context = active(false).context();
        require(sceneRef.equals(requested), "INVALID_REFERENCE");
        return context;
    }

    private Layer activeLayer(SceneEditorContext context) {
        var selection = context.selectionService();
        if (layerRevision != selection.activeLayerRevision()) {
            layerRefs.remove(layerStable);
            layerRevision = selection.activeLayerRevision();
            layerStable = -1;
        }
        int id = selection.getActivelayerId();
        int stable = SceneReferences.stable(context, id);
        if (stable <= 0 || context.identityRegistry().findByStableId(stable) != id
                || !context.layerService().isLayerEntity(id)
                || context.layerService().getLayerEntity(selection.getActiveLayerIndex()) != id) {
            return null;
        }
        layerStable = stable;
        String layerRef = layerRefs.issueLayer(context, stable);
        var meta = context.world().getMapper(LayerMetaComponent.class).getSafe(id, null);
        var layer = context.world().getMapper(LayerComponent.class).get(id);
        String type = LayerService.isSpatialActorLayer(layer) ? "SPATIAL" : "CLASSIC";
        return new Layer(layerRef, type, meta != null && meta.locked);
    }

    private void checkWrite(SceneEditorContext context, String layer, long revision) {
        require(context.historyManager().getMutationRevision() == revision, "STALE_REVISION");
        var current = activeLayer(context);
        require(current != null && current.layerRef.equals(layer), "INVALID_REFERENCE");
        require(!current.locked, "LAYER_LOCKED");
        require("CLASSIC".equals(current.type), "INCOMPATIBLE_LAYER");
    }

    /** Explicit cold enumeration. Only root sprites have a local transform in world coordinates. */
    public Scene scene(Page page) {
        var document = active(false);
        var context = document.context();
        var history = context.historyManager();
        var world = context.world();
        var entities = world.getAspectSubscriptionManager().get(Aspect.all(EntityMetaComponent.class,
                TransformComponent.class).exclude(GameObjectMemberComponent.class)).getEntities();
        var sprites = new ArrayList<Sprite>();
        int count = 0;
        for (int i = 0; i < entities.size(); i++) {
            int id = entities.get(i);
            if (world.getMapper(EntityMetaComponent.class).get(id).kind != EntityKind.SPRITE) {
                continue;
            }
            int stable = context.identityRegistry().getStableId(id);
            if (stable <= 0 || context.identityRegistry().findByStableId(stable) != id) {
                continue;
            }
            if (page.includes(count++)) {
                sprites.add(new Sprite(entityRefs.issue(stable), position(context, id)));
            }
        }
        String title = document.title().replace('\\', '/');
        var inspection = inspection(context);
        return new Scene(title.substring(title.lastIndexOf('/') + 1), sceneRef, history.getMutationRevision(),
                inspection.active(), List.copyOf(sprites), page.offset, page.limit, count,
                history.getCursor(), document.isDirty(), inspection.total(),
                context.layerService().getLayerUIs().size, context.sceneSubmode().name(), viewport.getAsBoolean());
    }

    private SceneEditorContext checked(Read read) {
        var context = active(true).context();
        require(sceneRef.equals(read.sceneRef), "INVALID_REFERENCE");
        require(read.expectedRevision == null || read.expectedRevision == context.historyManager().getMutationRevision(),
                "STALE_REVISION");
        return context;
    }

    private SceneInspection inspection(SceneEditorContext context) {
        return new SceneInspection(context, sceneRef, activeLayer(context), entityRefs, layerRefs, images);
    }

    public Map<String, Object> layers(Read read, Page page) {
        return layers(read, page, false);
    }

    public Map<String, Object> layers(Read read, Page page, boolean includeProperties) {
        return inspection(checked(read)).layers(page, includeProperties);
    }

    public Map<String, Object> createLayer(String scene, long revision, String name, String above, String below) {
        return layerEdit(scene, revision, layers -> layers.create(name, above, below));
    }

    public Map<String, Object> setActiveLayer(String scene, long revision, String ref) {
        return layerEdit(scene, revision, layers -> layers.activate(ref));
    }

    public static Patch layerPatch(Map<?, ?> values) {
        return SceneLayers.decode(values);
    }

    public Map<String, Object> setLayerProperties(String scene, long revision, String ref, Patch patch) {
        return layerEdit(scene, revision, layers -> layers.edit(ref, patch));
    }

    public Map<String, Object> reorderLayer(String scene, long revision, String ref, String above, String below) {
        return layerEdit(scene, revision, layers -> layers.reorder(ref, above, below));
    }

    private static Failure rejectedEdit(HistoryManager history, long revision, RuntimeException rejected, String code) {
        boolean unknown = history.getMutationRevision() != revision
                || rejected instanceof AtomicCommand.Failure failed && failed.recoveryFailed;
        return new Failure(unknown ? "OUTCOME_UNKNOWN" : code);
    }

    private Map<String, Object> layerEdit(String scene, long revision, Function<SceneLayers, SceneLayers.Result> edit) {
        var context = active(scene);
        checkInteraction(context, revision);
        activeLayer(context); // Revoke the previous active handle before resolving any input.
        var history = context.historyManager();
        SceneLayers.Result result;
        try {
            result = edit.apply(new SceneLayers(context, layerRefs));
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            throw rejectedEdit(history, revision, rejected, "LAYER_REJECTED");
        }
        var active = activeLayer(context);
        int id = result.entity();
        String ref = layerRefs.issueLayer(context, SceneReferences.stable(context, id));
        var state = context.layerProperties().read(context.layerProperties().target(id));
        require(state != null, "OUTCOME_UNKNOWN");
        var response = new HashMap<String, Object>();
        response.put("sceneRef", scene);
        response.put("layerRef", ref);
        response.put("revision", history.getMutationRevision());
        response.put("changed", result.changed());
        response.put("active", active != null && active.layerRef.equals(ref));
        response.put("visible", state.visible());
        response.put("locked", state.locked());
        response.put("index", context.world().getMapper(LayerComponent.class).get(id).layerIndex);
        if (result.previousIndex() != null) {
            response.put("previousIndex", result.previousIndex());
        }
        if (result.proof() != null) {
            remember(history, ref, result.proof());
            if (result.proof().before() == null) {
                trackCreations(context, List.of(result.proof().stableId()));
            }
            response.put("undoToken", last.token);
        }
        return Map.copyOf(response);
    }

    public Map<String, Object> entities(Read read, Filter filter, Page page) {
        return inspection(checked(read)).entities(filter, page);
    }

    private record ShapePreview(String ref, long deadline, Map<String, Object> request,
                                PhysicsShapeEditService.Plan plan, Map<String, Object> impact) {}

    private static String shapeArgument(Map<String, Object> args, String key) {
        require(args.get(key) instanceof String value && !value.isBlank() && value.length() <= 64, "INVALID_REQUEST");
        return (String) args.get(key);
    }

    private static Map<String, Object> shapeValues(games.pixscape.runtime.physics.PhysicsShapeData shape, float ppm) {
        return shape == null ? Map.of("present", false) : PhysicsInspection.shape(shape, null, ppm, null);
    }

    public Map<String, Object> editPhysicsShape(Map<String, Object> args) {
        var previous = shapePreview;
        shapePreview = null;
        jointPreview = null;
        String scene = shapeArgument(args, "sceneRef");
        String ref = shapeArgument(args, "entityRef");
        String action = shapeArgument(args, "action");
        boolean add = "add".equals(action);
        boolean update = "update".equals(action);
        boolean duplicate = "duplicate".equals(action);
        boolean remove = "remove".equals(action);
        boolean autoSize = "auto_size".equals(action);
        require((add || update || duplicate || remove || autoSize) && args.get("expectedRevision") instanceof Number
                && args.getOrDefault("previewOnly", true) instanceof Boolean, "INVALID_REQUEST");
        long revision;
        try {
            revision = new java.math.BigDecimal(args.get("expectedRevision").toString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw new Failure("INVALID_REQUEST");
        }
        var context = active(scene);
        checkInteraction(context, revision);
        var service = context.shapes();
        require(!panning.getAsBoolean() && service != null && !context.physicsSelectionService().hasSelectedShape(), "BUSY");
        int entity = inspection(context).resolveEntity(ref);
        boolean preview = !Boolean.FALSE.equals(args.get("previewOnly"));
        String target = add ? null : shapeArgument(args, "shapeRef");
        String key = add ? "shape" : "patch";
        var allowed = new java.util.HashSet<>(List.of("sceneRef", "entityRef", "expectedRevision", "action", "previewOnly", "previewRef"));
        if (!add) {
            allowed.add("shapeRef");
        }
        var patch = new LinkedHashMap<String, Object>();
        if (add || update) {
            allowed.add(key);
            require(args.get(key) instanceof Map<?, ?>, "INVALID_PATCH");
            var fields = (Map<?, ?>) args.get(key);
            require(!fields.isEmpty() && fields.size() <= 13, "INVALID_PATCH");
            for (var entry : fields.entrySet()) {
                var value = entry.getValue();
                require(entry.getKey() instanceof String name && name.length() <= 16
                        && (value instanceof Boolean || "kind".equals(name)
                        && ("BOX".equals(value) || "CIRCLE".equals(value) || "POLYGON".equals(value))
                        || "vertices".equals(name) && value instanceof List<?>
                        || value instanceof Number number && number.toString().length() <= 64), "INVALID_PATCH");
                patch.put((String) entry.getKey(), value);
            }
        }
        require(args.size() <= allowed.size() && allowed.containsAll(args.keySet()), "INVALID_REQUEST");
        var request = new HashMap<>(args);
        request.remove("previewRef");
        request.remove("previewOnly");
        Map<String, ?> frozen = Map.of();
        if (!patch.isEmpty()) {
            try {
                frozen = PhysicsShapePropertyService.freeze(patch);
                request.put(key, frozen);
            } catch (IllegalArgumentException invalid) {
                throw new Failure("INVALID_PATCH");
            }
        }
        if (preview) {
            require(!args.containsKey("previewRef"), "INVALID_CONFIRMATION");
        } else {
            require(previous != null && previous.ref.equals(shapeArgument(args, "previewRef"))
                    && System.nanoTime() - previous.deadline < 0, "PREVIEW_REQUIRED");
            require(previous.request.equals(request), "IMPACT_MISMATCH");
        }
        int id = 0;
        if (!add) {
            var sources = context.world().getMapper(games.pixscape.runtime.component.physics.PhysicsShapesComponent.class)
                    .getSafe(entity, null);
            var index = physicsShapes.get(ref);
            require(sources != null && sources.shapes != null && sources.shapes.size <= 100
                    && index != null && index.matches(sources), "STALE_SHAPE");
            var source = index.resolve(sources, target);
            require(source != null, "STALE_SHAPE");
            id = source.physicsShapeId;
        }
        PhysicsShapeEditService.Plan plan;
        try {
            plan = service.prepare(entity, PhysicsShapeEditService.Action.valueOf(action.toUpperCase(java.util.Locale.ROOT)), id, frozen);
        } catch (IllegalArgumentException rejected) {
            throw new Failure("INVALID_PATCH");
        } catch (IllegalStateException rejected) {
            String message = rejected.getMessage();
            throw new Failure(message != null && message.matches("[A-Z_]+") ? message : "INVALID_PHYSICS");
        }
        // Budget compact JSON before publication. Reserve the envelope, scalars and undo references,
        // two UUID orders, up to 64 characters per input number and float pairs in both states.
        var order = inspection(context).shapeRefs(entity, ref, physicsShapes);
        var before = plan.before();
        var after = plan.after();
        int submitted = frozen.get("vertices") instanceof List<?> points ? points.size() : 0;
        int returned = (before == null ? 0 : before.geometry.polygonVertexCount)
                + (after == null ? 0 : after.geometry.polygonVertexCount);
        require(8192L + 80L * order.size() + 144L * submitted + 64L * returned <= 65536, "DATA_LIMIT");
        var surviving = new ArrayList<>(order);
        if (remove) {
            surviving.remove(plan.index());
        }
        var impact = new LinkedHashMap<String, Object>();
        impact.put("entityRef", ref);
        impact.put("pixelsPerMeter", plan.ppm());
        impact.put("units", "localWorldUnits");
        if (plan.sprite() != null) {
            var sprite = plan.sprite();
            impact.put("sprite", Map.of("width", sprite.width(), "height", sprite.height(),
                    "scaleX", sprite.scaleX(), "scaleY", sprite.scaleY()));
        }
        impact.put("beforeShapeRefs", order);
        impact.put("survivingShapeRefs", List.copyOf(surviving));
        impact.put("afterCount", surviving.size() + (add || duplicate ? 1 : 0));
        if ((add || duplicate) && plan.index() > 0) {
            impact.put("insertAfterShapeRef", order.get(plan.index() - 1));
        }
        if (!add) {
            impact.put("targetShapeRef", target);
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("action", action);
        result.put("sceneRef", scene);
        result.put("entityRef", ref);
        result.put("previewOnly", preview);
        result.put("wouldChange", plan.changed());
        result.put("before", shapeValues(before, plan.ppm()));
        result.put("after", shapeValues(after, plan.ppm()));
        result.put("impact", Map.copyOf(impact));
        if (preview) {
            if (plan.changed()) {
                shapePreview = new ShapePreview(reference(), System.nanoTime() + IMPORT_TTL,
                        Map.copyOf(request), plan, Map.copyOf(impact));
                result.put("previewRef", shapePreview.ref);
            }
        } else {
            require(plan.changed() && previous.plan.sameRequest(plan) && previous.impact.equals(impact), "IMPACT_MISMATCH");
            try {
                require(service.apply(plan), "OUTCOME_UNKNOWN");
                remember(context.historyManager(), ref, new BodyProof());
                result.put("undoToken", last.token);
                if (!remove) {
                    result.put("shapeRef", inspection(context).shapeRefs(entity, ref, physicsShapes).get(plan.index()));
                }
            } catch (AtomicCommand.Failure failed) {
                throw new Failure(failed.applied() || failed.recoveryFailed() ? "OUTCOME_UNKNOWN" : "EDIT_REJECTED");
            } catch (RuntimeException uncertain) {
                throw new Failure("OUTCOME_UNKNOWN");
            }
        }
        result.put("changed", !preview);
        result.put("revision", context.historyManager().getMutationRevision());
        return Map.copyOf(result);
    }

    private record JointPreview(String ref, long deadline, Map<String, Object> request,
                                PhysicsJointEditService.Plan plan) {}

    private record JointProof() implements EditProof {}

    private void checkJointInteraction(SceneEditorContext context, long revision) {
        checkInteraction(context, revision);
        require(!panning.getAsBoolean() && context.joints() != null
                && !context.physicsSelectionService().hasSelectedShape(), "BUSY");
    }

    private PhysicsJointEditService.Plan jointPlan(SceneEditorContext context, Map<String, Object> args,
                                                   String action) {
        var allowed = new java.util.HashSet<>(List.of("sceneRef", "expectedRevision", "action", "previewOnly", "previewRef"));
        var service = context.joints();
        if ("add".equals(action)) {
            allowed.addAll(List.of("type", "bodyARef", "bodyBRef"));
            int type = switch (shapeArgument(args, "type")) {
                case "DISTANCE" -> PhysicsJointComponent.TYPE_DISTANCE;
                case "REVOLUTE" -> PhysicsJointComponent.TYPE_REVOLUTE;
                case "PRISMATIC" -> PhysicsJointComponent.TYPE_PRISMATIC;
                case "WHEEL" -> PhysicsJointComponent.TYPE_WHEEL;
                case "WELD" -> PhysicsJointComponent.TYPE_WELD;
                default -> throw new Failure("UNSUPPORTED_JOINT");
            };
            PhysicsJointPropertyService.Point pivot = null;
            if (type != PhysicsJointComponent.TYPE_DISTANCE) {
                allowed.add("pivotWorld");
                pivot = PhysicsJointPropertyService.Point.read(args.get("pivotWorld"));
            }
            require(allowed.containsAll(args.keySet()), "INVALID_REQUEST");
            var view = inspection(context);
            return service.add(type, view.resolveEntity(shapeArgument(args, "bodyARef")),
                    view.resolveEntity(shapeArgument(args, "bodyBRef")), pivot);
        }
        allowed.add("jointRef");
        var fields = new LinkedHashMap<String, Object>();
        boolean update = "update".equals(action);
        if (update) {
            allowed.add("patch");
            require(args.get("patch") instanceof Map<?, ?> map && !map.isEmpty()
                    && map.size() <= PhysicsJointPropertyService.MAX_PATCH_FIELDS, "INVALID_PATCH");
            for (var entry : ((Map<?, ?>) args.get("patch")).entrySet()) {
                require(entry.getKey() instanceof String, "INVALID_PATCH");
                fields.put((String) entry.getKey(), entry.getValue());
            }
        }
        require((update || "remove".equals(action)) && allowed.containsAll(args.keySet()), "INVALID_REQUEST");
        int id = entityRefs.resolveJoint(context, shapeArgument(args, "jointRef"));
        return service.edit(update ? PhysicsJointEditService.Action.UPDATE : PhysicsJointEditService.Action.REMOVE, id, fields);
    }

    public Map<String, Object> editPhysicsJoint(Map<String, Object> args) {
        var previous = jointPreview;
        jointPreview = null;
        String scene = shapeArgument(args, "sceneRef");
        String action = shapeArgument(args, "action");
        require(args.get("expectedRevision") instanceof Number && args.getOrDefault("previewOnly", true) instanceof Boolean,
                "INVALID_REQUEST");
        long revision;
        try {
            revision = new java.math.BigDecimal(args.get("expectedRevision").toString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw new Failure("INVALID_REQUEST");
        }
        var context = active(scene);
        checkJointInteraction(context, revision);
        boolean preview = !Boolean.FALSE.equals(args.get("previewOnly"));
        var request = new HashMap<>(args);
        request.remove("previewRef");
        request.remove("previewOnly");
        if (preview) {
            require(!args.containsKey("previewRef"), "INVALID_CONFIRMATION");
        } else {
            require(previous != null && previous.ref.equals(shapeArgument(args, "previewRef"))
                    && System.nanoTime() - previous.deadline < 0, "PREVIEW_REQUIRED");
            require(previous.request.equals(request), "IMPACT_MISMATCH");
        }
        PhysicsJointEditService.Plan plan;
        try {
            plan = jointPlan(context, args, action);
        } catch (IllegalArgumentException rejected) {
            throw new Failure("INVALID_PATCH");
        } catch (IllegalStateException rejected) {
            String message = rejected.getMessage();
            throw new Failure(message != null && message.matches("[A-Z_]+") ? message : "INVALID_PHYSICS");
        }
        float ppm = plan.a().ppm();
        var result = new LinkedHashMap<String, Object>();
        result.put("action", action);
        result.put("sceneRef", scene);
        result.put("previewOnly", preview);
        result.put("wouldChange", plan.changed());
        result.put("before", plan.before() == null ? Map.of("present", false) : plan.before().values(ppm));
        result.put("after", plan.after() == null ? Map.of("present", false) : plan.after().values(ppm));
        result.put("bodyARef", entityRefs.issue(SceneReferences.stable(context, plan.a().entity())));
        result.put("bodyBRef", entityRefs.issue(SceneReferences.stable(context, plan.b().entity())));
        var impact = new LinkedHashMap<String, Object>();
        impact.put("pixelsPerMeter", ppm);
        impact.put("units", jointUnits(plan.type()));
        impact.put("removedJointRefs", plan.after() == null ? List.of(args.get("jointRef")) : List.of());
        impact.put("jointCountDelta", plan.before() == null ? 1 : plan.after() == null ? -1 : 0);
        if (plan.before() != null) {
            impact.put("targetJointRef", args.get("jointRef"));
        }
        result.put("impact", Map.copyOf(impact));
        if (preview) {
            if (plan.changed()) {
                if (plan.pivot() != null) {
                    request.put("pivotWorld", Map.copyOf((Map<?, ?>) args.get("pivotWorld")));
                }
                if (!plan.patch().isEmpty()) {
                    request.put("patch", plan.patch());
                }
                jointPreview = new JointPreview(reference(), System.nanoTime() + IMPORT_TTL, Map.copyOf(request), plan);
                result.put("previewRef", jointPreview.ref);
            }
        } else {
            require(plan.changed() && previous.plan.sameRequest(plan), "IMPACT_MISMATCH");
            try {
                int id = context.joints().apply(plan);
                remember(context.historyManager(), scene, new JointProof());
                result.put("undoToken", last.token);
                if (plan.after() != null) {
                    result.put("jointRef", entityRefs.issueJoint(context, id));
                }
            } catch (AtomicCommand.Failure failed) {
                throw new Failure(failed.applied() || failed.recoveryFailed() ? "OUTCOME_UNKNOWN" : "EDIT_REJECTED");
            } catch (RuntimeException uncertain) {
                throw new Failure("OUTCOME_UNKNOWN");
            }
        }
        result.put("changed", !preview);
        result.put("revision", context.historyManager().getMutationRevision());
        return Map.copyOf(result);
    }

    public static Map<String, String> jointUnits(int type) {
        return switch (type) {
            case PhysicsJointComponent.TYPE_PRISMATIC -> Map.of("anchors", "localWorldUnits", "pivot", "worldUnits",
                    "axis", "unitless", "translation", "m", "motorSpeed", "m/s", "maxMotorForce", "N");
            case PhysicsJointComponent.TYPE_WHEEL -> Map.of("anchors", "localWorldUnits", "pivot", "worldUnits",
                    "axis", "unitless", "frequency", "Hz", "motorSpeed", "rad/s", "maxMotorTorque", "N*m");
            case PhysicsJointComponent.TYPE_WELD -> Map.of("anchors", "localWorldUnits", "pivot", "worldUnits",
                    "angles", "rad", "frequency", "Hz");
            case PhysicsJointComponent.TYPE_DISTANCE, PhysicsJointComponent.TYPE_REVOLUTE ->
                    Map.of("anchors", "localWorldUnits", "pivot", "worldUnits", "length", "m",
                            "angles", "rad", "motorSpeed", "rad/s", "maxMotorTorque", "N*m", "frequency", "Hz");
            default -> throw new Failure("UNSUPPORTED_JOINT");
        };
    }

    private record BodyProof() implements EditProof {}

    private record BodyPreview(String ref, long deadline, Map<String, Object> request,
                               PhysicsBodyLifecycleService.Plan plan, Map<String, Object> impact) {}

    private static Map<String, Object> bodyValues(PhysicsBodyLifecycleService.Body body) {
        if (body == null) {
            return Map.of("present", false);
        }
        var values = body.properties();
        return Map.of("present", true, "type", PhysicsBodyPropertyService.typeName(values.type()),
                "gravityScale", values.gravityScale(), "fixedRotation", values.fixedRotation(),
                "linearDamping", values.linearDamping(), "angularDamping", values.angularDamping(),
                "bullet", values.bullet(), "allowSleep", values.allowSleep(), "awake", body.awake());
    }

    private Map<String, Object> bodyImpact(SceneEditorContext context, String ref,
                                            PhysicsBodyLifecycleService.Plan plan) {
        var out = new LinkedHashMap<String, Object>();
        out.put("createsTransform", plan.createsTransform());
        out.put("pixelsPerMeter", plan.ppm());
        out.put("childRefs", plan.children().stream().map(entityRefs::issue).toList());
        if (plan.before() == null) {
            var box = plan.sources().getFirst().copy().geometry;
            out.put("defaultBox", Map.of("widthM", box.halfWidth * 2, "heightM", box.halfHeight * 2,
                    "width", box.halfWidth * 2 * plan.ppm(), "height", box.halfHeight * 2 * plan.ppm()));
            out.put("shapeRefs", List.of());
        } else {
            out.put("shapeRefs", inspection(context).shapeRefs(plan.entity(), ref, physicsShapes));
        }
        boolean remove = plan.after() == null;
        out.put("removedShapeRefs", remove ? out.get("shapeRefs") : List.of());
        out.put("removedJointRefs", remove ? plan.graph().joints().stream().filter(j -> j.affected())
                .map(j -> entityRefs.issueJoint(context, j.entity())).toList() : List.of());
        out.put("joints", plan.graph().joints().stream().map(j -> Map.of(
                "removed", remove && j.affected(),
                "jointRef", entityRefs.issueJoint(context, j.entity()), "type", j.values().get("type"),
                "relation", j.direct() ? "direct" : j.affected() ? "indirect" : "source")).toList());
        out.put("preservedBodyRefs", plan.graph().endpoints().keySet().stream()
                .filter(id -> id != plan.entity()).map(id -> entityRefs.issue(SceneReferences.stable(context, id)))
                .sorted().toList());
        return Map.copyOf(out);
    }

    public Map<String, Object> editPhysicsBody(Map<String, Object> args) {
        long revision;
        require(args.get("expectedRevision") instanceof Number, "INVALID_REQUEST");
        try {
            revision = new java.math.BigDecimal(args.get("expectedRevision").toString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw new Failure("INVALID_REQUEST");
        }
        require(args.get("sceneRef") instanceof String && args.get("entityRef") instanceof String
                && args.get("action") instanceof String && args.getOrDefault("previewOnly", true) instanceof Boolean
                && (!args.containsKey("previewRef") || args.get("previewRef") instanceof String)
                && java.util.Set.of("sceneRef", "entityRef", "expectedRevision", "action", "type", "patch",
                        "previewOnly", "previewRef").containsAll(args.keySet()), "INVALID_REQUEST");
        var scene = (String) args.get("sceneRef");
        var ref = (String) args.get("entityRef");
        var action = (String) args.get("action");
        var context = active(scene);
        var previous = bodyPreview;
        bodyPreview = null;
        shapePreview = null;
        jointPreview = null;
        checkInteraction(context, revision);
        var bodies = context.bodies();
        require(!panning.getAsBoolean() && bodies != null && !context.physicsSelectionService().hasSelectedShape(), "BUSY");
        int entity = inspection(context).resolveEntity(ref);
        boolean preview = !Boolean.FALSE.equals(args.get("previewOnly"));
        boolean add = "add".equals(action);
        boolean remove = "remove".equals(action);
        require(add && !args.containsKey("patch") && args.getOrDefault("type", "DYNAMIC") instanceof String
                || remove && !args.containsKey("patch") && !args.containsKey("type")
                || "update".equals(action) && !args.containsKey("type") && args.get("patch") instanceof Map<?, ?>,
                "INVALID_REQUEST");
        var patch = new LinkedHashMap<String, Object>();
        if (args.get("patch") instanceof Map<?, ?> fields) {
            require(!fields.isEmpty() && fields.size() <= 7, "INVALID_PATCH");
            for (var entry : fields.entrySet()) {
                require(entry.getKey() instanceof String && entry.getValue() != null, "INVALID_PATCH");
                patch.put((String) entry.getKey(), entry.getValue());
            }
        }
        var request = new HashMap<>(args);
        request.remove("previewRef");
        request.remove("previewOnly");
        if (!patch.isEmpty()) {
            request.put("patch", Map.copyOf(patch));
        }
        if (preview) {
            require(!args.containsKey("previewRef"), "INVALID_CONFIRMATION");
        } else {
            require(previous != null && previous.ref.equals(args.get("previewRef"))
                    && System.nanoTime() - previous.deadline < 0, "PREVIEW_REQUIRED");
            require(previous.request.equals(request), "IMPACT_MISMATCH");
        }
        PhysicsBodyLifecycleService.Plan plan;
        try {
            plan = add ? bodies.prepareAdd(entity, PhysicsBodyPropertyService.type(args.getOrDefault("type", "DYNAMIC")))
                    : remove ? bodies.prepareRemove(entity) : bodies.prepareUpdate(entity, patch);
        } catch (IllegalArgumentException rejected) {
            throw new Failure("INVALID_PATCH");
        } catch (IllegalStateException rejected) {
            String message = rejected.getMessage();
            throw new Failure(message != null && message.matches("[A-Z_]+") ? message : "INVALID_PHYSICS");
        }
        var impact = bodyImpact(context, ref, plan);
        boolean change = !java.util.Objects.equals(plan.before(), plan.after());
        var result = new LinkedHashMap<String, Object>();
        result.put("action", action);
        result.put("sceneRef", scene);
        result.put("entityRef", ref);
        result.put("previewOnly", preview);
        result.put("wouldChange", change);
        result.put("before", bodyValues(plan.before()));
        result.put("after", bodyValues(plan.after()));
        result.put("impact", impact);
        if (preview) {
            if (change) {
                bodyPreview = new BodyPreview(reference(), System.nanoTime() + IMPORT_TTL, Map.copyOf(request), plan, impact);
                result.put("previewRef", bodyPreview.ref);
            }
        } else {
            require(change && previous.plan.sameRequest(plan) && previous.impact.equals(impact), "IMPACT_MISMATCH");
            try {
                require(add || remove ? bodies.apply(plan) : bodies.applyUpdate(plan, patch), "OUTCOME_UNKNOWN");
            } catch (AtomicCommand.Failure failed) {
                throw new Failure(failed.applied() || failed.recoveryFailed() ? "OUTCOME_UNKNOWN" : "EDIT_REJECTED");
            } catch (RuntimeException uncertain) {
                throw new Failure("OUTCOME_UNKNOWN");
            }
            remember(context.historyManager(), ref, new BodyProof());
            result.put("undoToken", last.token);
        }
        result.put("changed", !preview);
        result.put("revision", context.historyManager().getMutationRevision());
        return Map.copyOf(result);
    }

    private record AssociationProof(String project, SceneHudAssociationService.Change change) implements EditProof {
    }

    private record AssociationPreview(String ref, long deadline, AssociationIntent intent, SceneHudSource.Proof proof) {
    }

    private record AssociationIntent(String scene, long revision, String project, String screenRef, String instance,
                                     String before, SceneHudSource source) {
    }

    public record AssociationRead(long ticket, AssociationIntent intent, AssociationPreview previous) {
        public SceneHudSource source() {
            return intent.source;
        }
    }

    private AssociationPreview associationPreview;
    private long associationTicket;

    private SceneEditorContext associationContext(String scene, long revision) {
        var context = active(scene);
        checkInteraction(context, revision);
        require(!panning.getAsBoolean(), "BUSY");
        return context;
    }

    private SceneHudAssociationService.Change currentAssociation() {
        var current = associations.prepare((SceneEditorDocument) documents.activeDocument(), null);
        require(current != null, "INVALID_REFERENCE");
        return current.change();
    }

    public AssociationRead beginSceneHud(String scene, long revision, String screenRef, boolean preview,
                                         String confirmation, Runnable check) {
        check.run();
        var previous = associationPreview;
        associationPreview = null;
        long ticket = ++associationTicket;
        associationContext(scene, revision);
        var current = currentCatalog();
        if (!preview) {
            require(previous != null && previous.ref.equals(confirmation)
                    && System.nanoTime() - previous.deadline < 0, "PREVIEW_REQUIRED");
        }
        String id = screenRef == null ? null : current.resolve(screenRef);
        require(screenRef == null || id != null, "INVALID_REFERENCE");
        var tab = id == null ? null : current.open(id);
        SceneHudSource source;
        try {
            source = id == null ? null : SceneHudSource.capture(current.root, id, tab);
        } catch (RuntimeException invalid) {
            throw new Failure("INVALID_HUD_SOURCE");
        }
        var intent = new AssociationIntent(scene, revision, current.identity, screenRef,
                current.instance(tab), currentAssociation().before(), source);
        require(preview || previous.intent.equals(intent), "IMPACT_MISMATCH");
        return new AssociationRead(ticket, intent, preview ? null : previous);
    }

    private Map<String, Object> associationState(String tag, String raw, String canonical, String ref) {
        if (raw == null || raw.isBlank()) {
            return Map.of("state", "none");
        }
        if (canonical == null) {
            return Map.of("state", "malformed");
        }
        var state = new LinkedHashMap<String, Object>();
        state.put("state", "assigned");
        state.put("locallyVisible", hudVisible.test(tag, canonical));
        String name = games.pixscape.runtime.hud.HudScreenAssetId.assetName(canonical);
        if (catalog.listing != null && catalog.listing.contains(name)) {
            state.put("name", name);
        }
        if (ref != null) {
            state.put("screenRef", ref);
        }
        return state;
    }

    public Map<String, Object> finishSceneHud(AssociationRead request, SceneHudSource.Proof proof, Runnable check) {
        var intent = request.intent;
        var context = associationContext(intent.scene, intent.revision);
        var current = currentCatalog();
        require(request.ticket == associationTicket && current.identity.equals(intent.project), "INVALID_REFERENCE");
        boolean preview = request.previous == null;
        boolean remove = intent.source == null;
        if (!remove) {
            String id = current.resolve(intent.screenRef);
            require(intent.source.screenId().equals(id), "INVALID_REFERENCE");
            var tab = current.open(id);
            require(java.util.Objects.equals(intent.instance, current.instance(tab))
                    && (tab == null || !tab.editSession().isClosed()
                    && tab.editSession().publicationGeneration() == intent.source.publication())
                    && proof != null && proof.source().equals(intent.source), "IMPACT_MISMATCH");
        }
        var document = (SceneEditorDocument) documents.activeDocument();
        var plan = remove ? associations.prepare(document, null) : associations.prepareVerified(document, proof);
        require(plan != null && java.util.Objects.equals(plan.change().before(), intent.before), "IMPACT_MISMATCH");
        var change = plan.change();
        var result = new LinkedHashMap<String, Object>();
        boolean effective = change.effective();
        result.put("sceneRef", intent.scene);
        result.put("action", remove ? "remove" : "set");
        result.put("previewOnly", preview);
        result.put("wouldChange", effective);
        result.put("changed", !preview && effective);
        result.put("source", remove ? "none" : intent.instance == null ? "disk" : "open");
        result.put("effect", !effective ? "none" : remove ? "remove" : change.before() == null
                || change.before().isBlank() ? "associate" : "replace");
        result.put("presentation", !effective ? "unchanged" : remove ? "detach" : "invalidate");
        String tag = context.sceneIdentity();
        result.put("before", associationState(tag, change.before(), change.canonicalBefore(), null));
        result.put("after", associationState(tag, change.after(), change.after(), intent.screenRef));
        var history = context.historyManager();
        if (preview) {
            check.run();
            if (effective) {
                associationPreview = new AssociationPreview(reference(), System.nanoTime() + IMPORT_TTL, intent, proof);
                result.put("previewRef", associationPreview.ref);
            }
        } else {
            require(effective && java.util.Objects.equals(request.previous.proof, proof)
                    && System.nanoTime() - request.previous.deadline < 0, "IMPACT_MISMATCH");
            int cursor = history.getCursor();
            var command = associations.apply(plan, check);
            require(command != null && history.undoHead() == command && history.getCursor() == cursor + 1
                    && history.getMutationRevision() == intent.revision + 1
                    && java.util.Objects.equals(currentAssociation().before(), change.after()), "OUTCOME_UNKNOWN");
            remember(history, intent.scene, new AssociationProof(intent.project, change));
            result.put("undoToken", last.token);
        }
        result.put("revision", history.getMutationRevision());
        return result;
    }

    private record PhysicsProof(ScenePhysicsSettingsService.Settings before,
                                ScenePhysicsSettingsService.Settings after) implements EditProof {}

    private record PhysicsPreview(String ref, long deadline, ScenePhysicsSettingsService.Plan plan) {}

    private static Map<String, Object> physicsValues(ScenePhysicsSettingsService.Settings settings) {
        return Map.of("physicsEnabled", settings.enabled(), "gravity", new Position(settings.x(), settings.y()),
                "pixelsPerMeter", settings.ppm(), "doSleep", settings.sleep());
    }

    public Map<String, Object> configureScenePhysics(String scene, long revision, String action, Float x, Float y,
                                                      Float ppm, boolean previewOnly, String confirmation) {
        var context = active(scene);
        var previous = physicsPreview;
        physicsPreview = null;
        bodyPreview = null;
        shapePreview = null;
        jointPreview = null;
        checkInteraction(context, revision);
        require(!panning.getAsBoolean() && context.scenePhysics() != null, "BUSY");
        require("enable".equals(action) || "update".equals(action), "INVALID_SETTINGS");
        if (previewOnly) {
            require(confirmation == null, "INVALID_CONFIRMATION");
        } else {
            require(previous != null && previous.ref.equals(confirmation)
                    && System.nanoTime() - previous.deadline < 0, "PREVIEW_REQUIRED");
        }
        var settings = context.scenePhysics();
        ScenePhysicsSettingsService.Plan plan;
        try {
            plan = settings.prepare(new ScenePhysicsSettingsService.Request("enable".equals(action), x, y, ppm));
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            throw new Failure(rejected.getMessage());
        }
        var before = plan.before();
        var after = plan.after();
        var result = new LinkedHashMap<String, Object>();
        result.put("sceneRef", scene);
        result.put("action", action);
        result.put("previewOnly", previewOnly);
        result.put("wouldChange", plan.changed());
        result.put("before", physicsValues(before));
        result.put("units", Map.of("gravity", "m/s^2", "pixelsPerMeter", "px/m"));
        result.put("emptyPhysics", plan.empty());
        result.put("effect", !plan.changed() ? "none" : !before.enabled() ? "initialize"
                : before.ppm() != after.ppm() ? "synchronizeScale" : "setGravity");
        result.put("nativeVerificationPending", previewOnly && plan.changed());
        if (previewOnly) {
            if (plan.changed()) {
                physicsPreview = new PhysicsPreview(reference(), System.nanoTime() + IMPORT_TTL, plan);
                result.put("previewRef", physicsPreview.ref);
            }
        } else {
            require(plan.changed() && plan.equals(previous.plan), "IMPACT_MISMATCH");
            try {
                require(settings.apply(plan), "OUTCOME_UNKNOWN");
            } catch (AtomicCommand.Failure failed) {
                throw new Failure(failed.applied() || failed.recoveryFailed() ? "OUTCOME_UNKNOWN" : "EDIT_REJECTED");
            } catch (IllegalStateException uncertain) {
                throw new Failure("OUTCOME_UNKNOWN");
            }
            remember(context.historyManager(), scene, new PhysicsProof(before, after));
            result.put("undoToken", last.token);
        }
        result.put("changed", !previewOnly);
        result.put("revision", context.historyManager().getMutationRevision());
        result.put("after", physicsValues(previewOnly ? after : settings.current()));
        return Map.copyOf(result);
    }

    @FunctionalInterface
    public interface DropPublication {
        boolean finish(GameObjectAsset asset, String scene, EntityGraphInstantiationResult result);
    }

    public StudioAutomation withGameObjectDrops(Supplier<GameObjectAssetService> service, DropPublication finish) {
        this.drops = service;
        this.finishDrop = finish;
        return this;
    }

    public record Destination(String layer, String parent, float x, float y) {
        public Destination {
            require((layer == null) != (parent == null), "INVALID_DESTINATION");
        }
    }

    private record MoveProof(String project, ItemMove.Projection plan, Map<Integer, Long> bindings)
            implements EditProof {}

    private record PendingMove(String ref, long expires, String project, ItemMoves.Gesture gesture,
                               ItemMove.Projection plan) implements Proposal {}

    private sealed interface Proposal permits PendingMove, PendingGroup {
        String ref();
    }

    private Proposal pendingMove;
    private record PendingGroup(String ref, long expires, String project, GroupRequests.Gesture gesture,
                                GroupCreation.Projection plan) implements Proposal {}

    private record GroupProof(String project, GroupCreation.Projection plan, int key, int entity,
                              Map<Integer, Long> bindings) implements EditProof {}

    private static Map<Integer, Long> groupBindings(SceneEditorContext context, GroupCreation.Projection plan, int key) {
        var result = new java.util.HashMap<Integer, Long>();
        var ids = context.historyManager().historyIds();
        plan.guards().forEach((id, dep) -> result.put(id, ids.historyIdOfEntity(dep.entity())));
        result.put(key, ids.historyIdOfEntity(context.identityRegistry().findByStableId(key)));
        return Map.copyOf(result);
    }

    private Map<String, Object> createGroup(Map<String, Object> args, BooleanSupplier permitted) {
        GroupRequests.Request request;
        try {
            request = GroupRequests.parse(args);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new Failure("INVALID_REQUEST");
        }
        var gesture = request.gesture();
        var context = active(gesture.scene());
        var document = owner.get();
        var history = context.historyManager();
        var project = gameObjectProject();
        var previous = pendingMove instanceof PendingGroup pending ? pending : null;
        pendingMove = null;
        boolean preview = request.confirmation() == null;
        checkMove(context, gesture.revision());
        if (!preview) {
            require(previous != null && previous.ref.equals(request.confirmation())
                    && System.nanoTime() - previous.expires < 0, "PREVIEW_REQUIRED");
            require(previous.gesture.equals(gesture) && previous.project.equals(project), "IMPACT_MISMATCH");
        }
        int parent = moveKey(context, gesture.parent());
        int layer = gesture.layer() == null ? 0 : SceneReferences.stable(context, dropLayer(context, gesture.layer()));
        var sources = gesture.sources().stream().map(ref -> moveKey(context, ref)).toList();
        GroupCreation creation;
        try {
            creation = sources.isEmpty()
                    ? GroupCreation.empty(document, layer, parent, gesture.x().floatValue(), gesture.y().floatValue(), gesture.name())
                    : GroupCreation.group(document, sources, gesture.name());
        } catch (IllegalArgumentException | IllegalStateException incompatible) {
            throw new Failure(preview ? "INVALID_GROUP" : "IMPACT_MISMATCH");
        }
        var plan = creation.projection();
        require(plan.guards().size() + plan.joints().size() + 1 <= 100, "DATA_LIMIT");
        require(preview || previous.plan.equals(plan), "IMPACT_MISMATCH");
        var impact = GroupRequests.impact(plan, entityRefs::issue, layerRefs.issueLayer(context, plan.layer()));
        require(GroupRequests.cost(gesture, plan, impact) <= 65536L, "DATA_LIMIT");
        var result = new java.util.LinkedHashMap<String, Object>();
        result.put("sceneRef", sceneRef);
        result.put("action", gesture.action());
        result.put("impact", impact);
        result.put("previewOnly", preview);
        result.put("changed", true);
        require(permitted.getAsBoolean(), "ACCESS_DENIED");
        if (preview) {
            String ref = reference();
            pendingMove = new PendingGroup(ref, System.nanoTime() + IMPORT_TTL, project, gesture, plan);
            result.put("previewRef", ref);
        } else {
            int cursor = history.getCursor();
            var head = history.undoHead();
            boolean redo = history.canRedo();
            checkMove(context, gesture.revision());
            require(System.nanoTime() - previous.expires < 0, "PREVIEW_REQUIRED");
            require(permitted.getAsBoolean(), "ACCESS_DENIED");
            Command command = null;
            try {
                command = creation.command();
                history.execute(command);
            } catch (RuntimeException failure) {
                if (history.getMutationRevision() == gesture.revision()) {
                    require(cursor == history.getCursor() && history.undoHead() == head
                            && history.canRedo() == redo && plan.matches(document, 0, false), "OUTCOME_UNKNOWN");
                    throw new Failure("GROUP_FAILED");
                }
            }
            require(command != null && history.undoHead() == command && history.getCursor() == cursor + 1
                    && history.getMutationRevision() == gesture.revision() + 1, "OUTCOME_UNKNOWN");
            int entity = GroupCreation.createdEntityId(command);
            int key = context.identityRegistry().getStableId(entity);
            require(key > 0 && plan.matches(document, key, true), "OUTCOME_UNKNOWN");
            var ref = entityRefs.issue(key);
            remember(history, ref, new GroupProof(project, plan, key, entity, groupBindings(context, plan, key)));
            result.put("entityRef", ref);
            result.put("undoToken", last.token);
        }
        result.put("revision", history.getMutationRevision());
        return result;
    }

    private Undone undoGroup(SceneEditorContext context, long revision, Undo proof, GroupProof group) {
        checkMove(context, revision);
        var document = owner.get();
        var history = context.historyManager();
        require(group.project.equals(gameObjectProject()) && group.plan.matches(document, group.key, true)
                && context.identityRegistry().findByStableId(group.key) == group.entity
                && group.bindings.equals(groupBindings(context, group.plan, group.key)), "UNDO_CONFLICT");
        structure(context).requireNoSurvivingReferences(java.util.Set.of(group.key));
        try {
            undoActive.getAsBoolean();
        } catch (RuntimeException failure) {
            if (history.getMutationRevision() == revision) {
                require(history.getCursor() == proof.cursor && history.undoHead() == proof.head.get()
                        && group.plan.matches(document, group.key, true), "OUTCOME_UNKNOWN");
                throw new Failure("UNDO_CONFLICT");
            }
        }
        require(history.getCursor() == proof.cursor - 1 && history.getMutationRevision() == revision + 1
                && history.canRedo() && group.plan.matches(document, group.key, false), "OUTCOME_UNKNOWN");
        last = null;
        return new Undone(proof.ref, false, null, history.getMutationRevision());
    }



    private int moveKey(SceneEditorContext context, String ref) {
        return ref == null ? 0 : SceneReferences.stable(context, entityRefs.resolve(context, ref));
    }

    private void checkMove(SceneEditorContext context, long revision) {
        checkInteraction(context, revision);
        require(!panning.getAsBoolean() && !context.physicsSelectionService().hasSelectedShape(), "BUSY");
    }

    private static Map<Integer, Long> moveBindings(HistoryManager history, ItemMove.Projection plan) {
        var result = new java.util.HashMap<Integer, Long>();
        plan.dependencies().forEach((key, dep) ->
                result.put(key, history.historyIds().historyIdOfEntity(dep.entity())));
        return Map.copyOf(result);
    }

    public Map<String, Object> moveItems(Map<String, Object> args, BooleanSupplier permitted) {
        require(permitted.getAsBoolean(), "ACCESS_DENIED");
        if (args != null && ("create_empty".equals(args.get("action")) || "group".equals(args.get("action")))) {
            return createGroup(args, permitted);
        }
        ItemMoves.Request request;
        try {
            request = ItemMoves.parse(args);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new Failure("INVALID_REQUEST");
        }
        var gesture = request.gesture();
        var context = active(gesture.scene());
        var document = owner.get();
        var history = context.historyManager();
        var project = gameObjectProject();
        var previous = pendingMove instanceof PendingMove pending ? pending : null;
        pendingMove = null;
        boolean previewOnly = request.confirmation() == null;
        checkMove(context, gesture.revision());
        if (!previewOnly) {
            require(previous != null && previous.ref.equals(request.confirmation())
                    && System.nanoTime() - previous.expires < 0, "PREVIEW_REQUIRED");
            require(previous.gesture.equals(gesture) && previous.project.equals(project), "IMPACT_MISMATCH");
        }
        var sources = gesture.sources().stream().map(ref -> moveKey(context, ref)).toList();
        int parent = moveKey(context, gesture.parent());
        int layer = parent == 0 ? SceneReferences.stable(context, dropLayer(context, gesture.layer())) : 0;
        int anchor = moveKey(context, gesture.before() == null ? gesture.after() : gesture.before());
        ItemMove move;
        try {
            move = ItemMove.prepare(document, sources, layer, parent, anchor, gesture.after() != null);
        } catch (IllegalArgumentException | IllegalStateException incompatible) {
            throw new Failure(previewOnly ? "INVALID_MOVE" : "IMPACT_MISMATCH");
        }
        var plan = move.projection();
        require(plan.dependencies().size() <= 100, "DATA_LIMIT");
        require(previewOnly || previous.plan.equals(plan), "IMPACT_MISMATCH");
        var impact = ItemMoves.impact(plan, entityRefs::issue, key -> layerRefs.issueLayer(context, key));
        // Reserve both optional confirmation fields even in preview, so a valid proof always fits.
        long input = ItemMoves.units(gesture.sources()) + gesture.scene().length() + 256L;
        require(plan.withinBudget(65536L - input - ItemMoves.units(impact)), "DATA_LIMIT");
        boolean changed = !plan.changes().isEmpty();
        var result = new java.util.LinkedHashMap<String, Object>();
        result.put("sceneRef", sceneRef);
        result.put("action", "move");
        result.put("impact", impact);
        result.put("previewOnly", previewOnly);
        result.put("changed", changed);
        require(permitted.getAsBoolean(), "ACCESS_DENIED");
        if (previewOnly) {
            if (changed) {
                pendingMove = new PendingMove(reference(), System.nanoTime() + IMPORT_TTL, project, gesture, plan);
                result.put("previewRef", pendingMove.ref());
            }
        } else {
            require(changed && System.nanoTime() - previous.expires < 0, "PREVIEW_REQUIRED");
            int cursor = history.getCursor();
            var head = history.undoHead();
            boolean redo = history.canRedo();
            Command command = null;
            try {
                command = move.command();
                require(permitted.getAsBoolean(), "ACCESS_DENIED");
                history.execute(command);
            } catch (Failure denied) {
                throw denied;
            } catch (RuntimeException failure) {
                // Publication listeners can throw after the native transition has committed.
                if (history.getMutationRevision() == gesture.revision()) {
                    require(cursor == history.getCursor() && history.undoHead() == head
                            && history.canRedo() == redo && plan.matches(document, false), "OUTCOME_UNKNOWN");
                    throw new Failure("MOVE_FAILED");
                }
            }
            require(command != null && history.undoHead() == command && history.getCursor() == cursor + 1
                    && history.getMutationRevision() == gesture.revision() + 1
                    && plan.matches(document, true), "OUTCOME_UNKNOWN");
            remember(history, entityRefs.issue(plan.roots().getFirst()),
                    new MoveProof(project, plan, moveBindings(history, plan)));
            result.put("undoToken", last.token);
        }
        result.put("revision", history.getMutationRevision());
        return result;
    }

    private Undone undoMove(SceneEditorContext context, long revision, Undo proof, MoveProof move) {
        checkMove(context, revision);
        var document = owner.get();
        var history = context.historyManager();
        var plan = move.plan;
        require(move.project.equals(gameObjectProject()) && plan.matches(document, true)
                && move.bindings.equals(moveBindings(history, plan)), "UNDO_CONFLICT");
        try {
            undoActive.getAsBoolean();
        } catch (RuntimeException failure) {
            if (history.getMutationRevision() == revision) {
                require(history.getCursor() == proof.cursor && history.undoHead() == proof.head.get()
                        && plan.matches(document, true), "OUTCOME_UNKNOWN");
                throw new Failure("UNDO_CONFLICT");
            }
        }
        require(history.getCursor() == proof.cursor - 1 && history.getMutationRevision() == revision + 1
                && history.canRedo() && plan.matches(document, false)
                && move.bindings.equals(moveBindings(history, plan)), "OUTCOME_UNKNOWN");
        last = null;
        var state = plan.state(plan.roots().getFirst());
        Position restored = state.parentStableId() == 0 ? new Position(state.pose().x(), state.pose().y()) : null;
        return new Undone(proof.ref, true, restored, history.getMutationRevision());
    }

    private record PendingDrop(String ref, long expires, GameObjectReads.Request query, Destination destination,
                               long ticket, InstancePlan plan) {}

    public record DropRequest(GameObjectReads.Request query, Destination destination, long ticket,
                              long serial, PendingDrop approved) {}

    private record InstanceProof(String layer, InstanceState state) implements EditProof {}

    private Supplier<GameObjectAssetService> drops;
    private DropPublication finishDrop;
    private PendingDrop pendingDrop;
    private long dropSerial;

    public DropRequest beginDrop(Read read, String asset, Destination destination, String previewRef,
                                 boolean preview, GameObjectIndex models) {
        var previous = pendingDrop;
        pendingDrop = null;
        long serial = ++dropSerial;
        var context = active(read.sceneRef);
        checkInteraction(context, read.expectedRevision);
        require(drops != null && !panning.getAsBoolean() && !context.physicsSelectionService().hasSelectedShape(), "BUSY");
        require(Float.isFinite(destination.x) && Float.isFinite(destination.y), "INVALID_POSITION");
        var query = beginGameObjectRead(read, "asset", null, asset, new Page(0, 1));
        long ticket = models.bind(query.project());
        if (preview) {
            require(previewRef == null, "INVALID_QUERY");
        } else {
            require(previous != null && previous.ref.equals(previewRef)
                    && System.nanoTime() - previous.expires < 0, "PREVIEW_REQUIRED");
            require(previous.query.equals(query) && previous.destination.equals(destination)
                    && previous.ticket == ticket, "IMPACT_MISMATCH");
        }
        return new DropRequest(query, destination, ticket, serial, preview ? null : previous);
    }

    public ModelResources dropResources(DropRequest request, GameObjectModel model) {
        var context = recheck(request.query);
        require(request.serial == dropSerial, "PREVIEW_REQUIRED");
        try {
            return ModelResources.capture(scenes.getAssetMetaDatabase(), model, context.sceneIdentity());
        } catch (GameObjectInspection.Limit exceeded) {
            throw new Failure("DATA_LIMIT");
        } catch (RuntimeException unavailable) {
            throw new Failure("INVALID_ASSET");
        }
    }

    private int dropLayer(SceneEditorContext context, String ref) {
        activeLayer(context);
        int entity = layerRefs.resolveLayer(context, ref);
        var properties = context.layerProperties();
        var values = properties.read(properties.target(entity));
        require(values != null, "INVALID_REFERENCE");
        require(!values.locked(), "LAYER_LOCKED");
        return entity;
    }

    public Map<String, Object> finishDrop(DropRequest request, GameObjectModel.Decoded decoded,
                                           ModelResources resources, Map<String, ModelResources.FileProof> files,
                                           BooleanSupplier authorized) {
        var query = request.query;
        var context = active(query.scene());
        checkInteraction(context, query.revision());
        require(!panning.getAsBoolean() && !context.physicsSelectionService().hasSelectedShape(), "BUSY");
        require(resources.equals(dropResources(request, decoded.model())), "IMPACT_MISMATCH");
        require(query.asset().equals(gameObjects.resolve(query.project(), query.target())), "INVALID_REFERENCE");
        var destination = request.destination;
        int parent = -1;
        String layerRef = destination.layer;
        if (destination.parent != null) {
            parent = entityRefs.resolve(context, destination.parent);
            require(games.pixscape.studio.service.gameobject.GameObjectRole.of(context.world(), parent).composition(),
                    "INVALID_PARENT");
            int effective = context.layerService().getEffectiveLayerEntity(parent);
            require(effective >= 0, "INVALID_PARENT");
            activeLayer(context);
            layerRef = layerRefs.issueLayer(context, SceneReferences.stable(context, effective));
        }
        int layer = dropLayer(context, layerRef);
        var properties = context.layerProperties();
        int index = context.world().getMapper(LayerComponent.class).get(layer).layerIndex;
        var service = drops.get();
        InstancePlan plan;
        games.pixscape.studio.history.commands.SpatialInsertion insertion;
        try {
            insertion = parent < 0 ? null
                    : service.prepareInsertion(decoded.asset(), parent, destination.x, destination.y);
            plan = InstancePlan.prepare(context, service, decoded, query.asset(), resources, files, index,
                    properties.read(properties.target(layer)), destination.x, destination.y, insertion);
        } catch (GameObjectInspection.Limit exceeded) {
            throw new Failure("DATA_LIMIT");
        } catch (RuntimeException rejected) {
            throw new Failure(!context.sceneMeta().physicsEnabled && decoded.model().items().stream()
                    .anyMatch(item -> !item.body().equals("NONE")) ? "PHYSICS_DISABLED" : parent < 0 ? "INCOMPATIBLE_LAYER" : "INCOMPATIBLE_PARENT");
        }
        boolean preview = request.approved == null;
        if (!preview) {
            require(request.approved.plan.equals(plan), "IMPACT_MISMATCH");
        }
        // The worker has already parsed and decoded all inputs. Recheck targeted content after the
        // queue wait, including same-size replacements with deliberately restored timestamps.
        try {
            var root = java.nio.file.Path.of(query.project());
            new GameObjectCatalog(root).verify(query.asset());
            require(resources.check(root, false).equals(files), "INVALID_REFERENCE");
        } catch (java.io.IOException | RuntimeException changed) {
            throw new Failure("INVALID_REFERENCE");
        }
        require(authorized.getAsBoolean(), "INVALID_REFERENCE");
        var result = new LinkedHashMap<String, Object>();
        result.put("sceneRef", query.scene());
        result.put("assetRef", query.target());
        result.put("layerRef", layerRef);
        if (insertion != null) {
            var local = plan.insertion().local();
            result.put("parentRef", destination.parent);
            result.put("localPose", Map.of("x", local.x(), "y", local.y(), "originX", local.originX(),
                    "originY", local.originY(), "rotationRad", local.rotation(),
                    "scaleX", local.scaleX(), "scaleY", local.scaleY()));
        }
        result.put("pose", plan.pose());
        result.put("impact", plan.impact());
        result.put("previewOnly", preview);
        result.put("changed", !preview);
        var history = context.historyManager();
        if (preview) {
            pendingDrop = new PendingDrop(reference(), System.nanoTime() + IMPORT_TTL, query, destination,
                    request.ticket, plan);
            result.put("previewRef", pendingDrop.ref);
        } else {
            require(System.nanoTime() - request.approved.expires < 0, "PREVIEW_REQUIRED");
            int cursor = history.getCursor();
            EntityGraphInstantiationResult created;
            try {
                created = service.place(context, decoded.asset(), query.asset().name() + GameObjectAsset.EXTENSION,
                        index, destination.x, destination.y, insertion);
            } catch (RuntimeException failure) {
                throw rejectedEdit(history, query.revision(), failure, "CREATION_FAILED");
            }
            require(history.getMutationRevision() == query.revision() + 1 && history.getCursor() == cursor + 1
                    && history.undoHead() != null, "OUTCOME_UNKNOWN");
            int root = created.sourceToCreated().get(decoded.asset().rootSourceEntityId, -1);
            String ref = entityRefs.issue(SceneReferences.stable(context, root));
            boolean pending;
            try {
                pending = finishDrop.finish(decoded.asset(), resources.tag(), created);
            } catch (RuntimeException late) {
                pending = true;
            }
            remember(history, ref, new InstanceProof(layerRef, InstanceState.capture(context, created.createdIds())));
            result.put("entityRef", ref);
            result.put("undoToken", last.token);
            result.put("publicationPending", pending);
        }
        result.put("revision", history.getMutationRevision());
        return result;
    }

    /** Bound to the session's sceneRef, which rotates on document activation and world replacement. */
    public record ModelSource(String scene, long revision, String entity, String project, int stable, long history) {}

    /** A null asset permits exactly one return through the ordinary Studio queue. */
    public record ModelCapture(ModelSource source, long frame, GameObjectAsset asset) {}

    public ModelCapture captureModel(String scene, long revision, String entity, ModelCapture waiting,
                                     BooleanSupplier permitted) {
        var context = active(scene);
        checkMove(context, revision);
        require(permitted.getAsBoolean() && drops != null, "BUSY");
        int root = entityRefs.resolve(context, entity);
        var world = context.world();
        require(world.getMapper(GameObjectComponent.class).has(root)
                && !world.getMapper(GameObjectMemberComponent.class).has(root), "INVALID_REFERENCE");
        var source = new ModelSource(scene, revision, entity, gameObjectProject(), SceneReferences.stable(context, root),
                context.historyManager().historyIds().historyIdOfEntity(root));
        long frame = context.processedFrameCount();
        if (waiting != null) {
            require(source.equals(waiting.source), "INVALID_REFERENCE");
            require(waiting.asset == null && frame > waiting.frame && context.hasCurrentGeometry(), "BUSY");
        } else if (!context.hasCurrentGeometry()) {
            return new ModelCapture(source, frame, null);
        }
        try {
            return new ModelCapture(source, frame, drops.get().capturePublished(context, root, 100));
        } catch (GameObjectInspection.Limit exceeded) {
            throw new Failure("DATA_LIMIT");
        } catch (IllegalStateException unavailable) {
            throw new Failure("BUSY");
        } catch (RuntimeException unsupported) {
            throw new Failure("UNSUPPORTED_ENTITY");
        }
    }

    private Publication pendingPublication;

    public record Publication(String token, long expires, long ticket, ModelSource source,
                              GameObjectPublication.Proof proof) {}

    /** One admitted request. A confirmation consumes its proposal before any worker preparation. */
    public record PublicationRequest(String name, long ticket, ModelCapture capture, Publication expected) {}

    public PublicationRequest beginPublication(Map<String, Object> args, GameObjectIndex models,
                                                BooleanSupplier permitted) {
        String scene;
        String entity;
        long revision;
        String name;
        String token;
        try {
            var allowed = java.util.Set.of("sceneRef", "entityRef", "name", "expectedRevision", "previewOnly", "previewRef");
            if (!allowed.containsAll(args.keySet()) || !(args.get("name") instanceof String value)
                    || !(args.getOrDefault("previewOnly", true) instanceof Boolean preview)
                    || preview == args.containsKey("previewRef")) {
                throw new IllegalArgumentException();
            }
            name = value;
            GameObjectPublication.validateName(name);
            scene = ItemMoves.reference(args.get("sceneRef"));
            entity = ItemMoves.reference(args.get("entityRef"));
            revision = ItemMoves.revision(args);
            token = preview ? null : ItemMoves.reference(args.get("previewRef"));
        } catch (IllegalArgumentException | NullPointerException malformed) {
            throw new Failure("INVALID_REQUEST");
        }
        active(scene);
        Publication previous = pendingPublication;
        pendingPublication = null;
        if (token != null) {
            require(previous != null && previous.token.equals(token) && System.nanoTime() - previous.expires < 0,
                    "PREVIEW_REQUIRED");
        }
        var capture = captureModel(scene, revision, entity, null, permitted);
        long ticket = models.bind(capture.source.project);
        if (token != null) {
            require(previous.ticket == ticket && previous.source.equals(capture.source)
                    && previous.proof.name().equals(name), "IMPACT_MISMATCH");
        }
        return new PublicationRequest(name, ticket, capture, token == null ? null : previous);
    }

    private SceneEditorContext publicationContext(PublicationRequest request) {
        var source = request.capture.source;
        var context = active(source.scene);
        checkMove(context, source.revision);
        int root = entityRefs.resolve(context, source.entity);
        require(source.project.equals(gameObjectProject()) && source.stable == SceneReferences.stable(context, root)
                && source.history == context.historyManager().historyIds().historyIdOfEntity(root), "INVALID_REFERENCE");
        require(context.hasCurrentGeometry(), "BUSY");
        return context;
    }

    public ModelResources publicationResources(PublicationRequest request, GameObjectModel model) {
        var context = publicationContext(request);
        try {
            return ModelResources.capture(scenes.getAssetMetaDatabase(), model, context.sceneIdentity());
        } catch (GameObjectInspection.Limit exceeded) {
            throw new Failure("DATA_LIMIT");
        } catch (RuntimeException missing) {
            throw new Failure("MISSING_DEPENDENCY");
        }
    }

    public String proposePublication(PublicationRequest request, GameObjectPublication.Proof proof,
                                     GameObjectModel model) {
        require(proof.resources().equals(publicationResources(request, model)), "IMPACT_MISMATCH");
        var token = reference();
        pendingPublication = new Publication(token, System.nanoTime() + 120_000_000_000L,
                request.ticket, request.capture.source, proof);
        return token;
    }

    public String publishedModel(ModelSource source, GameObjectCatalog.Entry entry) {
        active(source.scene);
        require(source.project.equals(gameObjectProject()), "INVALID_REFERENCE");
        var file = new com.badlogic.gdx.files.FileHandle(java.nio.file.Path.of(source.project)
                .resolve(games.pixscape.runtime.gameobject.GameObjectAssetId.normalize(entry.name())).toFile());
        GameObjectAssetService.published(file);
        return gameObjects.published(source.project, entry, StudioAutomation::reference);
    }

    private static String gameObjectProject() {
        var path = ProjectConfig.getInstance().projectDirectoryPath;
        require(path != null && !path.isBlank(), "NO_ACTIVE_SCENE");
        return path;
    }

    private List<GameObjectInspection.Node> hierarchy(SceneEditorContext context, String target) {
        int entity = target == null ? -1 : entityRefs.resolve(context, target);
        try {
            var rows = GameObjectInspection.snapshot(context, entity);
            require(rows.size() <= 4096, "DATA_LIMIT");
            return rows;
        } catch (GameObjectInspection.Limit exceeded) {
            throw new Failure("DATA_LIMIT");
        } catch (IllegalStateException unavailable) {
            throw new Failure("BUSY");
        } catch (IllegalArgumentException unsupported) {
            throw new Failure("INVALID_REFERENCE");
        }
    }

    public GameObjectReads.Request beginGameObjectRead(Read read, String view, String entity, String asset, Page page) {
        require(switch (view) {
            case "hierarchy" -> asset == null;
            case "asset" -> entity == null && asset != null;
            case "catalog" -> entity == null && asset == null;
            default -> false;
        }, "INVALID_QUERY");
        var context = checked(read);
        String project = gameObjectProject();
        var entry = gameObjects.resolve(project, asset);
        require(asset == null || entry != null, "INVALID_REFERENCE");
        List<GameObjectInspection.Node> nodes = view.equals("hierarchy") ? hierarchy(context, entity) : List.of();
        require(page.offset < 8192 && (page.offset == 0 || read.expectedRevision != null)
                && (!view.equals("hierarchy") || page.offset == 0 || page.offset < nodes.size()), "RESTART_PAGINATION");
        return new GameObjectReads.Request(sceneRef, context.historyManager().getMutationRevision(), project, view,
                entity != null ? entity : asset, page.offset, page.limit, nodes, entry);
    }

    private SceneEditorContext recheck(GameObjectReads.Request request) {
        var context = checked(new Read(request.scene(), request.revision()));
        require(request.project().equals(gameObjectProject()), "INVALID_REFERENCE");
        return context;
    }

    public Map<Integer, GameObjectModel.Resource> gameObjectResources(GameObjectReads.Request request,
                                                                    GameObjectModel model) {
        recheck(request);
        var resources = model.resources(scenes == null ? null : scenes.getAssetMetaDatabase());
        require(resources.size() <= 4096, "DATA_LIMIT");
        return resources;
    }

    public Map<String, Object> finishGameObjectRead(GameObjectReads.Request request, GameObjectReads.FilesRead data,
                                                    Map<Integer, GameObjectModel.Resource> resources,
                                                    Map<Integer, Boolean> available) {
        var context = recheck(request);
        if (request.view().equals("hierarchy")) {
            require(request.nodes().equals(hierarchy(context, request.target())), "BUSY");
        }
        if (data.model() != null) {
            require(resources.equals(gameObjectResources(request, data.model())), "BUSY");
        }
        try {
            return gameObjects.page(request, data, resources, available, entityRefs::issue,
                    key -> layerRefs.issueLayer(context, key), StudioAutomation::reference);
        } catch (GameObjectReads.Rejected rejected) {
            throw new Failure(rejected.getMessage());
        }
    }

    public Map<String, Object> inspectPhysics(Read read, String view, String entityRef, String shapeRef,
                                               String jointRef, Page page) {
        return inspection(checked(read)).physics(view, entityRef, shapeRef, jointRef, page,
                physicsShapes, tiledVolumes, physicsPages);
    }

    public Map<String, Object> inspectTiledSpatial(Read read, String ref, String view, Map<?, ?> rect,
                                                    String volumeRef, Page page) {
        return inspection(checked(read)).tiled(ref, view, rect, volumeRef, page, tiledVolumes, tiledPages);
    }

    public Map<String, Object> entity(Read read, String ref) {
        return inspection(checked(read)).entity(ref);
    }

    public Map<String, Object> selection(Read read, Page page) {
        return inspection(checked(read)).selection(page);
    }

    public Map<String, Object> editableProperties(Read read, String ref) {
        var context = checked(read);
        var inspection = inspection(context);
        int id = inspection.resolveEntity(ref);
        var response = new HashMap<String, Object>();
        response.put("sceneRef", sceneRef);
        response.put("entityRef", ref);
        response.put("revision", context.historyManager().getMutationRevision());
        response.put("properties", propertiesCodec.describe(context, id));
        var spatial = propertiesCodec.spatial(context, inspection, id, ref);
        if (spatial != null) {
            response.put("spatial", spatial);
        }
        return Map.copyOf(response);
    }

    private void checkInteraction(SceneEditorContext context, long revision) {
        require(context.historyManager().getMutationRevision() == revision, "STALE_REVISION");
        var selection = context.selectionService();
        var physics = context.physicsSelectionService();
        require(interactionIdle.getAsBoolean() && selection.isEntityEditingContext()
                && selection.peekEntityEditMode() == EntityEditMode.TRANSFORM
                && selection.peekTiledMapEditingTarget() < 0 && selection.getInspectedFootprintOwner() < 0
                && !context.spatialTileSelectionService().isDragging()
                && context.spatialBlockSelectionService().getEditingMapEntityId() < 0
                && physics.getFocusedBodyEid() < 0 && !physics.hasSelectedJoint(), "BUSY");
    }

    public Map<String, Object> select(String scene, long revision, List<?> refs) {
        var context = active(scene);
        checkInteraction(context, revision);
        require(refs != null && refs.size() <= 100, "INVALID_SELECTION");
        var inspection = inspection(context);
        var ids = new IntArray(refs.size());
        var unique = new HashSet<String>();
        for (Object value : refs) {
            require(value instanceof String, "INVALID_REFERENCE");
            String ref = (String) value;
            require(unique.add(ref), "DUPLICATE_REFERENCE");
            ids.add(inspection.resolveEntity(ref));
        }
        require(context.selectionService().replaceTreeSelectionIfAllowed(ids), "SELECTION_REJECTED");
        return inspection.selection(new Page(0, 100));
    }

    public Map<String, Object> setProperties(String scene, String ref, long revision, Map<?, ?> properties) {
        return setProperties(scene, ref, revision, properties, null);
    }

    public Map<String, Object> setProperties(String scene, String ref, long revision, Map<?, ?> properties,
                                             String expectedSpatial) {
        var context = active(scene);
        checkInteraction(context, revision);
        int id = inspection(context).resolveEntity(ref);
        int layer = SceneProperties.writableLayer(context, id);
        var target = context.entityProperties().target(id);
        var values = propertiesCodec.decode(properties, true);
        boolean spatial = values.keySet().stream().anyMatch(EntityPropertyService::spatial);
        var source = spatial ? propertiesCodec.checkBinding(ref, expectedSpatial, target,
                SceneReferences.stable(context, layer)) : null;
        var before = propertiesCodec.values(target, values.keySet());
        var history = context.historyManager();
        EntityPropertyService.Result result;
        try {
            result = target.writeGroup(values);
        } catch (RuntimeException failed) {
            if (spatial) {
                throw new Failure("OUTCOME_UNKNOWN");
            }
            throw failed;
        }
        if (result.status() == Status.REFUSED) {
            var key = result.invalidKey();
            if (key == null) {
                throw new Failure(result.reason().name());
            }
            throw new Failure(result.reason().name(), key.id(), target.describe(key).constraint().domain);
        }
        Map<String, Object> after;
        try {
            after = propertiesCodec.values(target, values.keySet());
        } catch (Failure unavailable) {
            if (spatial && result.status() == Status.APPLIED) {
                throw new Failure("OUTCOME_UNKNOWN");
            }
            throw unavailable;
        }
        boolean changed = result.status() == Status.APPLIED;
        var response = new HashMap<String, Object>();
        response.put("sceneRef", sceneRef);
        response.put("entityRef", ref);
        response.put("revision", history.getMutationRevision());
        response.put("changed", changed);
        response.put("before", before);
        response.put("after", after);
        if (changed) {
            var proof = new PropertyProof(SceneReferences.stable(context, layer), history.historyIds().historyIdOfEntity(id),
                    List.copyOf(values.keySet()), before, after, source, spatial ? target.spatialIdentity() : null);
            require(!spatial || proof.applied != null && proof.matchesSpatial(history.undoHead(), target, true),
                    "OUTCOME_UNKNOWN");
            remember(history, ref, proof);
            response.put("undoToken", last.token);
        }
        return Map.copyOf(response);
    }

    public Map<String, Object> align(String scene, long revision, List<?> refs, String mode, String reference) {
        return align(scene, revision, refs, mode, reference, null);
    }

    public static Double gap(Map<?, ?> item) {
        if (!item.containsKey("gap")) {
            return null;
        }
        if (!(item.get("gap") instanceof Number number)) {
            throw new Failure("INVALID_GAP");
        }
        double value = number.doubleValue();
        require(Double.isFinite(value) && value >= 0 && value <= Float.MAX_VALUE, "INVALID_GAP");
        return value;
    }

    public Map<String, Object> align(String scene, long revision, List<?> refs, String mode, String reference, Double gap) {
        var context = active(scene);
        checkInteraction(context, revision);
        var request = new BatchRequest(context, inspection(context), propertiesCodec, layerRefs);
        var result = request.align(revision, refs, mode, reference, gap, ops.get().placement());
        return groupResponse(context, scene, request, result);
    }

    public Map<String, Object> transform(String scene, long revision, Map<String, Object> input) {
        var context = active(scene);
        checkInteraction(context, revision);
        var request = new BatchRequest(context, inspection(context), propertiesCodec, layerRefs);
        var result = request.transform(revision, input, ops.get().placement());
        return groupResponse(context, scene, request, result);
    }

    private Map<String, Object> groupResponse(SceneEditorContext context, String scene, BatchRequest request,
                                              SceneBatch.Result result) {
        var response = request.placement(0, result);
        response.put("sceneRef", scene);
        response.put("revision", context.historyManager().getMutationRevision());
        response.put("changed", result.changes().getFirst());
        if (!result.targets().isEmpty()) {
            remember(context.historyManager(), entityRefs.issue(result.targets().getFirst()), request.proof(result));
            response.put("undoToken", last.token);
        }
        return Map.copyOf(response);
    }

    public Map<String, Object> batch(String scene, long revision, String label, boolean dryRun, List<?> items) {
        long start = System.nanoTime();
        var context = active(scene);
        checkInteraction(context, revision);
        var request = new BatchRequest(context, inspection(context), propertiesCodec, layerRefs);
        var result = request.apply(owner.get(), items, label, revision, dryRun, graph -> ops.get().validateDuplicateAssets(graph));
        if (result.layerProof() != null) {
            activeLayer(context);
        }
        var response = request.response(result, entityRefs, dryRun);
        response.put("sceneRef", scene);
        if (result.layerProof() != null || !result.targets().isEmpty()) {
            var proof = request.proof(result);
            String representative = proof.representsLayer()
                    ? layerRefs.issueLayer(context, proof.layers().representative()) : entityRefs.issue(result.representative());
            remember(context.historyManager(), representative, proof);
            response.put("undoToken", last.token);
        }
        response.put("studioNanos", System.nanoTime() - start);
        return Map.copyOf(response);
    }

    public Map<String, Object> duplicate(String scene, String ref, long revision, Position offset) {
        return structure(scene, revision, edit -> edit.duplicate(List.of(ref), offset, false));
    }

    public Map<String, Object> duplicateEntities(String scene, List<?> refs, long revision, Position offset) {
        require(refs != null && !refs.isEmpty() && refs.size() <= SceneBatch.MAX_TARGET_VISITS, "COPY_LIMIT");
        return structure(scene, revision, edit -> edit.duplicate(refs, offset, true));
    }

    public Map<String, Object> moveToLayer(String scene, String ref, long revision, String layer) {
        return structure(scene, revision, edit -> edit.move(ref, layer));
    }

    private SceneSpatial.State inspectSpatial(SceneEditorContext context, int id, String action) {
        int layer = SceneProperties.writableLayer(context, id);
        require(context.layerService().admitsSpatialActor(id),
                "disable".equals(action) && context.world().getMapper(
                        games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).has(id)
                        ? "RETAINED_FOOTPRINT_OUTSIDE_SPATIAL_LAYER" : "INCOMPATIBLE_LAYER");
        Action request = switch (action) {
            case "enable" -> Action.ENABLE;
            case "make_own" -> Action.MAKE_OWN;
            case "inherit" -> Action.INHERIT;
            case "disable" -> Action.DISABLE;
            default -> throw new Failure("INVALID_ACTION");
        };
        SpatialActorTransition plan;
        try {
            plan = SpatialActorTransition.inspect(context.world(), context.layerService(), id, request);
        } catch (SpatialActorTransition.RootRequired root) {
            throw new Failure("SPATIAL_ROOT_REQUIRED", root.root > 0 ? entityRefs.issue(root.root) : null,
                    root.override ? "inherit" : null);
        } catch (IllegalStateException pending) {
            throw new Failure("BUSY");
        } catch (IllegalArgumentException invalid) {
            throw new Failure(SpatialActorTransition.USE_MAKE_OWN.equals(invalid.getMessage())
                    ? "USE_MAKE_OWN" : "UNREPRESENTABLE_IMPACT");
        }
        require(plan.dependencies().size() <= SceneStructure.IMPACT_LIMIT && plan.withinBudget(65536), "IMPACT_LIMIT");
        return new SceneSpatial.State(plan, null,
                layerRefs.issueLayer(context, SceneReferences.stable(context, layer)), null,
                spatialBindings(context, plan.dependencies()));
    }

    private SceneSpatial.State inspectSpatialLayer(SceneEditorContext context, String ref, String action) {
        int layer = layerRefs.resolveLayer(context, ref);
        var properties = context.layerProperties();
        var values = properties.read(properties.target(layer));
        require(values != null, "INVALID_REFERENCE");
        require(!values.locked(), "LAYER_LOCKED");
        require("enable".equals(action) || "disable".equals(action), "INVALID_ACTION");
        boolean enable = "enable".equals(action);
        int other = context.layerService().otherSpatialActorLayer(layer);
        if (enable && other >= 0) {
            throw new Failure("SPATIAL_LAYER_IN_USE",
                    layerRefs.issueLayer(context, SceneReferences.stable(context, other)));
        }
        try {
            var role = SpatialLayerTransition.inspect(context.world(), context.layerService(), layer, enable);
            long budget = 65536L - java.util.Objects.toString(values.name(), "").length()
                    - java.util.Objects.toString(values.description(), "").length();
            require(budget >= 0 && role.dependencies().size() <= SceneStructure.IMPACT_LIMIT
                    && role.withinBudget(budget), "IMPACT_LIMIT");
            return new SceneSpatial.State(null, role, ref, values, spatialBindings(context, role.dependencies()));
        } catch (IllegalStateException pending) {
            throw new Failure("BUSY");
        } catch (IllegalArgumentException invalid) {
            throw new Failure("UNREPRESENTABLE_IMPACT");
        }
    }

    private Map<Integer, SceneSpatial.Binding> spatialBindings(SceneEditorContext context,
                                                              Map<Integer, SpatialActorTransition.Dependency> dependencies) {
        var bindings = new HashMap<Integer, SceneSpatial.Binding>();
        var ids = context.historyManager().historyIds();
        dependencies.forEach((key, dep) -> bindings.put(key,
                new SceneSpatial.Binding(entityRefs.issue(key), ids.historyIdOfEntity(dep.entity()),
                        !context.layerService().isPublishedContentVisible(dep.entity()))));
        return Map.copyOf(bindings);
    }

    private SceneSpatial.Preview previewSpatial(SceneSpatial.State state, long revision, long deadline) {
        var refs = state.effects().keySet().stream().sorted().map(key -> state.bindings().get(key).ref()).toList();
        return new SceneSpatial.Preview(state.changed() ? reference() : null, revision, deadline, state, refs, null, null);
    }

    private static void confirmSpatial(SceneSpatial.Preview previous, String ref, long revision, List<?> expected) {
        require(previous != null && ref != null && ref.equals(previous.ref())
                && System.nanoTime() - previous.deadline() < 0 && expected != null, "PREVIEW_REQUIRED");
        require(previous.revision() == revision && expected.size() == previous.affected().size()
                && new HashSet<>(expected).equals(new HashSet<>(previous.affected())), "IMPACT_MISMATCH");
    }

    private SceneSpatial.Proof applySpatial(SceneEditorContext context, SceneSpatial.State state, long revision) {
        var history = context.historyManager();
        var plan = state.plan();
        int cursor = history.getCursor();
        var command = plan == null ? state.role().command(context.world(), context.layerService(), history)
                : plan.command(context.world(), context.layerService(), history);
        try {
            history.execute(command);
            require(history.undoHead() == command && history.getCursor() == cursor + 1
                    && history.getMutationRevision() == revision + 1, "OUTCOME_UNKNOWN");
            var result = readSpatialState(context, state);
            require(state.applied(result), "OUTCOME_UNKNOWN");
            return new SceneSpatial.Proof(state, result);
        } catch (RuntimeException uncertain) {
            throw new Failure("OUTCOME_UNKNOWN");
        }
    }

    private SceneSpatial.State readSpatialState(SceneEditorContext context, SceneSpatial.State state) {
        var plan = state.plan();
        return plan == null ? inspectSpatialLayer(context, state.layer(), state.action())
                : inspectSpatial(context, plan.dependencies().get(plan.target()).entity(), state.action());
    }

    private void verifySpatial(SceneEditorContext context, SceneSpatial.Proof proof, boolean restored) {
        var state = proof.before();
        try {
            // Restored components are readable immediately. Their footprint subscription is
            // published on the next ECS turn. Inspect the restored role without planning a removal.
            var current = restored && state.role() != null
                    ? inspectSpatialLayer(context, state.layer(), state.role().before() ? "enable" : "disable")
                    : readSpatialState(context, state);
            if (restored ? current.sameModel(state) : current.equals(proof.after())) {
                return;
            }
        } catch (RuntimeException unavailable) {
            // An invalidated dependency can no longer prove the head.
        }
        throw new Failure(restored ? "OUTCOME_UNKNOWN" : "UNDO_CONFLICT");
    }

    private TiledTarget depthTarget(SceneEditorContext context, String ref) {
        int id = inspection(context).resolveEntity(ref);
        try {
            var target = TiledTarget.resolve(context, id);
            require(!target.locked(), "LAYER_LOCKED");
            return target;
        } catch (IllegalArgumentException invalid) {
            throw new Failure("INVALID_TILE_LAYER");
        } catch (IllegalStateException pending) {
            throw new Failure("BUSY");
        }
    }

    private TiledDepthPlan.State depthState(SceneEditorContext context, TiledTarget target) {
        return depthState(context, target, false);
    }

    private TiledDepthPlan.State depthState(SceneEditorContext context, TiledTarget target, boolean volumeEdit) {
        return depthState(context, target, volumeEdit, 0, new TiledDepthPlan.Budget());
    }

    private TiledDepthPlan.State depthState(SceneEditorContext context, TiledTarget target,
                                             boolean volumeEdit, int creationArea, TiledDepthPlan.Budget budget) {
        try {
            return TiledDepthPlan.capture(context, target, id -> entityRefs.issue(SceneReferences.stable(context, id)),
                    id -> layerRefs.issueLayer(context, SceneReferences.stable(context, id)), SceneStructure.IMPACT_LIMIT,
                    volumeEdit, creationArea, budget);
        } catch (TiledDepthPlan.Limit limit) {
            throw new Failure("IMPACT_LIMIT");
        } catch (IllegalArgumentException | IllegalStateException pending) {
            throw new Failure("BUSY");
        }
    }

    private TiledDepthPlan inspectDepth(SceneEditorContext context, String ref, String action, Float altitude, Float height) {
        var target = depthTarget(context, ref);
        boolean defaults = "set_defaults".equals(action);
        require(defaults || "enable".equals(action) || "disable".equals(action), "INVALID_ACTION");
        require(defaults == (altitude != null || height != null)
                && (altitude == null || Float.isFinite(altitude))
                && (height == null || Float.isFinite(height) && height >= 0)
                && target.tiles().defaultTileHeight >= 0, "INVALID_DEFAULTS");
        require(!defaults || target.tiles().spatialEnabled, "DEPTH_DISABLED");
        var plan = TiledDepthPlan.create(target, ref, action, altitude, height, depthState(context, target));
        var dependencies = plan.before().dependencies();
        require(!defaults || !dependencies.linked() || dependencies.staticBody(), "EDIT_REJECTED");
        if (plan.after().spatialEnabled() && games.pixscape.runtime.service.SpatialScenePolicy
                .tiledActivationRejection(context.world(), target.entity()) != null) {
            int other = target.conflictingMap(context);
            throw new Failure("SPATIAL_DEPTH_IN_USE",
                    other < 0 ? null : entityRefs.issue(SceneReferences.stable(context, other)));
        }
        return plan;
    }

    private void verifyDepth(SceneEditorContext context, TiledDepthPlan.Proof proof, boolean restored, String error) {
        try {
            var plan = proof.plan();
            var target = depthTarget(context, plan.ref());
            var state = depthState(context, target);
            require(state.history() > 0 && state.history() == proof.history()
                    && context.historyManager().historyIds().entityOfHistoryId(proof.history()) == target.entity()
                    && state.values().equals(restored ? plan.before().values() : plan.after())
                    && state.dependencies().equals(plan.before().dependencies()), error);
        } catch (RuntimeException conflict) {
            throw new Failure(error);
        }
    }

    private TiledDepthPlan.Proof applyDepth(SceneEditorContext context, TiledDepthPlan plan, long revision) {
        var history = context.historyManager();
        var ids = history.historyIds();
        long recoveries = history.getRecoveryFailures();
        int id = plan.before().dependencies().id();
        int cursor = history.getCursor();
        try {
            var command = plan.command(context);
            history.execute(command);
            require(history.undoHead() == command && history.getCursor() == cursor + 1
                    && history.getMutationRevision() == revision + 1, "OUTCOME_UNKNOWN");
            var proof = new TiledDepthPlan.Proof(plan, ids.historyIdOfEntity(id));
            verifyDepth(context, proof, false, "OUTCOME_UNKNOWN");
            return proof;
        } catch (RuntimeException failure) {
            if (history.getMutationRevision() == revision && history.getCursor() == cursor
                    && history.getRecoveryFailures() == recoveries) {
                if (plan.before().history() <= 0) {
                    ids.unbindEntity(id);
                }
                TiledDepthPlan.State restored;
                try {
                    restored = depthState(context, depthTarget(context, plan.ref()));
                } catch (RuntimeException uncertain) {
                    throw new Failure("OUTCOME_UNKNOWN");
                }
                if (restored.equals(plan.before())) {
                    throw new Failure(failure instanceof Failure ? "EDIT_REJECTED" : "EDIT_ROLLED_BACK");
                }
            }
            throw new Failure("OUTCOME_UNKNOWN");
        }
    }

    public Map<String, Object> editSpatialVolume(String scene, String ref, long revision, String action,
                                                  String volume, Map<String, ?> patch, boolean previewOnly,
                                                  String confirmation, List<?> expected, List<?> expectedVolumes) {
        return editSpatialVolume(scene, ref, revision, action, volume, patch, null, null, previewOnly,
                confirmation, expected, expectedVolumes);
    }

    public Map<String, Object> editSpatialVolume(String scene, String ref, long revision, String action,
                                                  String volume, Map<String, ?> patch, Map<?, ?> rect, String axis,
                                                  boolean previewOnly, String confirmation, List<?> expected,
                                                  List<?> expectedVolumes) {
        var context = active(scene);
        var previous = beginSpatial(context, revision, previewOnly, confirmation, expected);
        boolean create = "create".equals(action);
        boolean delete = "delete".equals(action);
        require(create ? volume == null && patch == null && rect != null
                : volume != null && rect == null && axis == null
                && (delete ? patch == null : "update".equals(action) && patch != null && !patch.isEmpty()), "INVALID_QUERY");
        if (previewOnly) {
            require(expectedVolumes == null, "INVALID_CONFIRMATION");
        } else {
            require(previous.volume() != null && expectedVolumes != null, "PREVIEW_REQUIRED");
            var announced = previous.volume().affected();
            require(expectedVolumes.size() == announced.size()
                    && new HashSet<>(expectedVolumes).equals(new HashSet<>(announced)), "IMPACT_MISMATCH");
        }
        var target = depthTarget(context, ref);
        require(target.tiles().spatialEnabled, "DEPTH_DISABLED");
        require(games.pixscape.runtime.service.SpatialScenePolicy.tiledActivationRejection(
                context.world(), target.entity()) == null, "SPATIAL_DEPTH_IN_USE");
        Map<String, Integer> window = null;
        int area = 0;
        if (create) {
            var data = target.tiles().data;
            int x = SceneInspection.coordinate(rect, "x");
            int y = SceneInspection.coordinate(rect, "y");
            int width = SceneInspection.coordinate(rect, "width");
            int height = SceneInspection.coordinate(rect, "height");
            require(rect.size() == 4 && width > 0 && height > 0 && width <= data.mapWidth - x
                    && height <= data.mapHeight - y, "INVALID_RECT");
            require((long) width * height <= 65536, "IMPACT_LIMIT");
            area = width * height;
            window = Map.of("x", x, "y", y, "width", width, "height", height);
        }
        var budget = new TiledDepthPlan.Budget();
        var state = depthState(context, target, true, area, budget);
        if (create) {
            indexVolumes(context, ref);
        }
        var index = tiledVolumes.get(ref);
        require(create || index != null && target.blocks() != null && index.matches(target.blocks()), "INVALID_REFERENCE");
        if (delete) {
            int id;
            try {
                id = index.resolve(target.blocks(), volume);
            } catch (IllegalArgumentException | IllegalStateException stale) {
                throw new Failure("INVALID_REFERENCE");
            }
            var selection = context.spatialBlockSelectionService();
            require(selection == null || selection.getEditingMapEntityId() != target.entity()
                    || selection.getSelectedBlockId() != id, "BUSY");
            require(!games.pixscape.studio.history.commands.SpatialVolumeService.hasCollision(
                    context.world(), target.entity(), id), "LINKED_COLLISION");
        }
        require(!state.dependencies().linked() || state.dependencies().staticBody(), "EDIT_REJECTED");
        VolumeProposal proposal;
        try {
            proposal = VolumeProposal.prepare(context, target, index, ref, volume, patch, window, axis, state, budget);
        } catch (TiledDepthPlan.Limit limit) {
            throw new Failure("IMPACT_LIMIT");
        } catch (IllegalArgumentException | ClassCastException invalid) {
            throw new Failure("EDIT_REJECTED");
        } catch (IllegalStateException unavailable) {
            throw new Failure("INVALID_REFERENCE");
        }
        var result = proposal.response(scene, previewOnly ? revision : revision + 1, previewOnly);
        if (previewOnly) {
            if (proposal.change().changed()) {
                spatialPreview = new SceneSpatial.Preview(reference(), revision, System.nanoTime() + IMPORT_TTL,
                        null, List.of(ref), null, proposal);
                result.put("previewRef", spatialPreview.ref());
            }
        } else {
            require(proposal.change().changed() && proposal.matches(previous.volume()), "IMPACT_MISMATCH");
            var proof = applyVolume(context, proposal, revision);
            if (create) {
                indexVolumes(context, ref);
                var published = depthTarget(context, ref).blocks();
                result.put("createdVolumeRef", tiledVolumes.get(ref).reference(published, proposal.change().target()));
            }
            remember(context.historyManager(), ref, null, null, null, proof);
            result.put("undoToken", last.token);
        }
        return Map.copyOf(result);
    }

    private void indexVolumes(SceneEditorContext context, String ref) {
        inspection(context).tiled(ref, "volumes", null, null, new Page(0, 1), tiledVolumes, tiledPages);
    }

    private VolumeProposal.Proof applyVolume(SceneEditorContext context, VolumeProposal proposal, long revision) {
        var history = context.historyManager();
        var ids = history.historyIds();
        int id = proposal.state().dependencies().id();
        long recoveries = history.getRecoveryFailures();
        int cursor = history.getCursor();
        try {
            var command = proposal.command(context);
            history.execute(command);
            require(history.undoHead() == command && history.getCursor() == cursor + 1
                    && history.getMutationRevision() == revision + 1, "OUTCOME_UNKNOWN");
            var target = depthTarget(context, proposal.entity());
            var applied = depthState(context, target, true);
            require(target.entity() == id && applied.history() > 0 && ids.entityOfHistoryId(applied.history()) == id
                    && proposal.change().matches(context.world(), id, true), "OUTCOME_UNKNOWN");
            return new VolumeProposal.Proof(proposal.change(), applied);
        } catch (RuntimeException failure) {
            if (history.getMutationRevision() == revision && history.getCursor() == cursor
                    && history.getRecoveryFailures() == recoveries) {
                if (proposal.state().history() <= 0) {
                    ids.unbindEntity(id);
                }
                boolean restored;
                try {
                    restored = depthState(context, depthTarget(context, proposal.entity()), true).equals(proposal.state());
                } catch (RuntimeException uncertain) {
                    throw new Failure("OUTCOME_UNKNOWN");
                }
                if (restored) {
                    throw new Failure(failure instanceof Failure ? "EDIT_REJECTED" : "EDIT_ROLLED_BACK");
                }
            }
            throw new Failure("OUTCOME_UNKNOWN");
        }
    }

    public Map<String, Object> configureTiledDepth(String scene, String ref, long revision, String action,
                                                   Float altitude, Float height, boolean previewOnly,
                                                   String confirmation, List<?> expected) {
        var context = active(scene);
        var previous = beginSpatial(context, revision, previewOnly, confirmation, expected);
        var plan = inspectDepth(context, ref, action, altitude, height);
        if (previewOnly) {
            String proposal = plan.changed() ? reference() : null;
            if (proposal != null) {
                spatialPreview = new SceneSpatial.Preview(proposal, revision, System.nanoTime() + IMPORT_TTL,
                        null, List.of(ref), plan, null);
            }
            return Map.copyOf(plan.response(scene, revision, true, proposal));
        }
        require(plan.changed() && plan.equals(previous.tiled()), "IMPACT_MISMATCH");
        var proof = applyDepth(context, plan, revision);
        remember(context.historyManager(), ref, null, null, proof, null);
        var response = plan.response(scene, revision + 1, false, null);
        response.put("undoToken", last.token);
        return Map.copyOf(response);
    }

    private SceneSpatial.Preview beginSpatial(SceneEditorContext context, long revision, boolean previewOnly,
                                              String confirmation, List<?> expected) {
        var previous = spatialPreview;
        spatialPreview = null;
        checkInteraction(context, revision);
        require(!panning.getAsBoolean(), "BUSY");
        if (previewOnly) {
            require(confirmation == null && expected == null, "INVALID_CONFIRMATION");
        } else {
            confirmSpatial(previous, confirmation, revision, expected);
        }
        return previous;
    }

    public Map<String, Object> configureSpatialActor(String scene, String ref, long revision, String action,
                                                     boolean previewOnly, String confirmation, List<?> expected) {
        return configureSpatial(scene, ref, revision, action, previewOnly, confirmation, expected, false);
    }

    public Map<String, Object> configureSpatialLayer(String scene, String ref, long revision, String action,
                                                     boolean previewOnly, String confirmation, List<?> expected) {
        return configureSpatial(scene, ref, revision, action, previewOnly, confirmation, expected, true);
    }

    private Map<String, Object> configureSpatial(String scene, String ref, long revision, String action,
                                                 boolean previewOnly, String confirmation, List<?> expected,
                                                 boolean layer) {
        var context = active(scene);
        var previous = beginSpatial(context, revision, previewOnly, confirmation, expected);
        var state = layer ? inspectSpatialLayer(context, ref, action)
                : inspectSpatial(context, inspection(context).resolveEntity(ref), action);
        if (!previewOnly) {
            require(state.equals(previous.state()), "IMPACT_MISMATCH");
        }
        var preview = previewOnly ? previewSpatial(state, revision, System.nanoTime() + IMPORT_TTL) : previous;
        var response = SceneSpatial.response(scene, preview, previewOnly);
        if (previewOnly) {
            spatialPreview = preview.ref() == null ? null : preview;
        } else {
            var proof = applySpatial(context, state, revision);
            remember(context.historyManager(), ref, null, proof);
            response.put("undoToken", last.token);
        }
        return Map.copyOf(response);
    }

    public Map<String, Object> deleteLayer(String scene, String ref, long revision,
                                           boolean previewOnly, List<?> confirmed) {
        var context = active(scene);
        var previous = layerPreview;
        layerPreview = null;
        checkInteraction(context, revision);
        require(previewOnly ? confirmed == null : confirmed != null, "INVALID_CONFIRMATION");
        var deletion = new SceneLayerDeletion(context, layerRefs, entityRefs);
        var current = deletion.inspect(ref, revision, structure(context));
        var response = deletion.response(scene, current, previewOnly);
        if (previewOnly) {
            layerPreview = current;
        } else {
            var proof = deletion.execute(current, previous, confirmed, ops);
            var active = activeLayer(context);
            require(java.util.Objects.equals(current.resultingActive(), active == null ? null : active.layerRef()),
                    "OUTCOME_UNKNOWN");
            created.values().removeIf(value -> proof.before().parts().containsKey(value.stable));
            remember(context.historyManager(), ref, proof);
            response.put("undoToken", last.token);
        }
        return Map.copyOf(response);
    }

    public Map<String, Object> delete(String scene, String ref, long revision, boolean previewOnly, List<?> confirmed) {
        return structure(scene, revision, edit -> edit.delete(ref, previewOnly, confirmed, preview));
    }

    private SceneStructure structure(SceneEditorContext context) {
        return new SceneStructure(owner.get(), entityRefs, layerRefs, inspection(context), ops);
    }

    private Map<String, Object> structure(String scene, long revision,
                                          Function<SceneStructure, SceneStructure.Result> edit) {
        var context = active(scene);
        checkInteraction(context, revision);
        var history = context.historyManager();
        SceneStructure.Result result;
        try {
            result = edit.apply(structure(context));
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            // Native diagnostics can contain paths and raw IDs. Keep those inside Studio.
            throw rejectedEdit(history, revision, rejected, "STRUCTURE_REJECTED");
        }
        var response = new HashMap<>(result.fields());
        response.put("sceneRef", scene);
        response.put("entityRef", result.ref());
        response.put("revision", history.getMutationRevision());
        response.put("changed", result.proof() != null);
        if (result.preview() != null) {
            preview = result.preview();
        }
        if (result.proof() != null) {
            remember(history, result.ref(), result.proof());
            response.put("undoToken", last.token);
        }
        return Map.copyOf(response);
    }

    public record Viewport(String sceneRef, long revision, String viewId, float x, float y, float zoom,
                           float minZoom, float maxZoom, CanvasView.Area canvas, CanvasView.Area clearArea) {
        private Viewport(String scene, long revision, CanvasView.Snapshot view) {
            this(scene, revision, view.viewId(), view.camera().x(), view.camera().y(), view.camera().zoom(),
                    CanvasView.MIN_ZOOM, CanvasView.MAX_ZOOM, view.canvas(), view.clearArea());
        }
    }

    public record ViewChange(Viewport before, Viewport after, boolean changed) {}

    private Viewport currentView(SceneEditorContext context) {
        require(canvas != null && viewport.getAsBoolean(), "VIEWPORT_UNAVAILABLE");
        require(!panning.getAsBoolean(), "BUSY");
        var snapshot = canvas.read();
        require(snapshot != null, "VIEWPORT_UNAVAILABLE");
        return new Viewport(sceneRef, context.historyManager().getMutationRevision(), snapshot);
    }

    public Viewport viewport(String scene) {
        return currentView(active(scene));
    }

    public ViewChange setViewport(String scene, String expectedView, double x, double y, Double zoom) {
        var context = active(scene);
        var before = checkedView(context, context.historyManager().getMutationRevision(), expectedView);
        require(zoom == null || zoom >= 0.1 && zoom <= CanvasView.MAX_ZOOM, "INVALID_ZOOM");
        var target = new CanvasView.Pose((float) x, (float) y, zoom == null ? before.zoom : zoom.floatValue());
        require((x == 0 || target.x() != 0) && (y == 0 || target.y() != 0), "INVALID_COORDINATES");
        return applyView(before, target);
    }

    private Viewport checkedView(SceneEditorContext context, long revision, String expectedView) {
        checkInteraction(context, revision);
        var before = currentView(context);
        require(before.viewId.equals(expectedView), "STALE_VIEW");
        return before;
    }

    public Map<String, Object> frameEntities(String scene, long revision, String expectedView,
                                             List<?> refs, Number paddingPx) {
        var context = active(scene);
        var before = checkedView(context, revision, expectedView);
        require(refs != null && !refs.isEmpty() && refs.size() <= 100, "INVALID_SELECTION");
        double margin = paddingPx == null ? 32 : paddingPx.doubleValue();
        require(margin >= 0 && margin <= Integer.MAX_VALUE && margin == Math.rint(margin), "INVALID_PADDING");
        int padding = (int) margin;
        require(before.clearArea != null, "VIEWPORT_UNAVAILABLE");
        var inspection = inspection(context);
        var unique = new HashSet<String>();
        var emitters = new ArrayList<String>();
        CanvasView.Bounds bounds = null;
        for (Object value : refs) {
            require(value instanceof String, "INVALID_REFERENCE");
            var ref = (String) value;
            require(unique.add(ref), "DUPLICATE_REFERENCE");
            var next = inspection.framingBounds(ref, emitters);
            bounds = bounds == null ? next : bounds.union(next);
        }
        var target = canvas.frame(bounds, padding);
        require(target != null, "FRAME_IMPOSSIBLE");
        var change = applyView(checkedView(active(scene), revision, expectedView), target);
        return Map.of("before", change.before, "after", change.after, "changed", change.changed,
                "bounds", bounds, "paddingPx", padding, "targetCount", refs.size(),
                "emitterPointRefs", List.copyOf(emitters));
    }

    private ViewChange applyView(Viewport before, CanvasView.Pose target) {
        require(canvas.valid(target.x(), target.y(), target.zoom()), "INVALID_COORDINATES");
        if (target.x() == before.x && target.y() == before.y && target.zoom() == before.zoom) {
            return new ViewChange(before, before, false);
        }
        try {
            var after = canvas.move(target);
            return new ViewChange(before, new Viewport(before.sceneRef, before.revision, after), true);
        } catch (RuntimeException failure) {
            var uncertain = new Failure("OUTCOME_UNKNOWN");
            uncertain.initCause(failure);
            throw uncertain;
        }
    }

    public long captureRevision(Read read, SceneEditorContext rendered) {
        var context = checked(read);
        require(rendered == null || rendered == context, "INVALID_REFERENCE");
        require(viewport.getAsBoolean(), "VIEWPORT_UNAVAILABLE");
        return context.historyManager().getMutationRevision();
    }

    public Assets assets(String scene, Page page) {
        active(scene);
        return images.assets(page);
    }

    public Catalogue placeableAssets(String scene, String type, Page page) {
        active(scene);
        return images.placeableAssets(type, page);
    }

    public record AnimationRequest(ImageImportService.Snapshot snapshot, List<Integer> ids, List<String> frameRefs,
                                   AnimationImportService.Approval approval, long expires) {}

    public AnimationRequest beginAnimation(String scene, List<?> refs) {
        var snapshot = importSnapshot(scene);
        pendingAnimation = null;
        List<String> frames = refs == null ? List.of() : refs.stream().map(String.class::cast).toList();
        List<Integer> ids = refs == null ? null : frames.stream()
                .map(ref -> images.identify(ref, true).id()).toList();
        return new AnimationRequest(snapshot, ids, frames, null, 0);
    }

    public String approveAnimation(String scene, AnimationRequest request, AnimationImportService.Approval approval) {
        require(request.snapshot.equals(importSnapshot(scene)), "STALE_IMPORT");
        images.requireImages(request.frameRefs, "INVALID_REFERENCE");
        String token = reference();
        pendingAnimation = new AnimationRequest(null, null, request.frameRefs, approval, System.nanoTime() + IMPORT_TTL);
        animationToken = token;
        return token;
    }

    public AnimationRequest consumeAnimation(String scene, String token) {
        var snapshot = importSnapshot(scene);
        var pending = pendingAnimation;
        require(pending != null && animationToken.equals(token), "INVALID_REFERENCE");
        pendingAnimation = null;
        require(System.nanoTime() - pending.expires < 0, "IMPORT_EXPIRED");
        images.requireImages(pending.frameRefs, "INVALID_REFERENCE");
        return new AnimationRequest(snapshot, null, pending.frameRefs, pending.approval, pending.expires);
    }

    public String publishAnimation(String scene, AnimationRequest request, ImageImportService.Staged staged) {
        return publish(scene, request.expires, staged, AssetType.ANIMATION, request.frameRefs);
    }

    public record ParticleRequest(ImageImportService.Snapshot snapshot, String imageRef, int imageId,
                                  ParticleImportService.Approval approval, String token, long expires) {}

    public ParticleRequest beginParticle(String scene, String imageRef) {
        var snapshot = importSnapshot(scene);
        pendingParticle = null;
        return new ParticleRequest(snapshot, imageRef, images.identify(imageRef, true).id(), null, null, 0);
    }

    public String approveParticle(String scene, ParticleRequest request, ParticleImportService.Approval approval) {
        require(request.snapshot.equals(importSnapshot(scene)), "STALE_IMPORT");
        images.identify(request.imageRef, true);
        String token = reference();
        pendingParticle = new ParticleRequest(null, request.imageRef, request.imageId, approval, token,
                System.nanoTime() + IMPORT_TTL);
        return token;
    }

    public ParticleRequest consumeParticle(String scene, String token) {
        var snapshot = importSnapshot(scene);
        var pending = pendingParticle;
        require(pending != null && pending.token.equals(token), "INVALID_REFERENCE");
        pendingParticle = null;
        require(System.nanoTime() - pending.expires < 0, "IMPORT_EXPIRED");
        require(images.identify(pending.imageRef, true).id() == pending.imageId, "STALE_IMPORT");
        return new ParticleRequest(snapshot, pending.imageRef, pending.imageId, pending.approval, token, pending.expires);
    }

    public String publishParticle(String scene, ParticleRequest request, ImageImportService.Staged staged) {
        return publish(scene, request.expires, staged, AssetType.PARTICLE, List.of(request.imageRef));
    }

    public record ImportRequest(ImageImportService.Snapshot snapshot, ImageImportService.Approval approval,
                                String token, long expires) {}

    private ImageImportService.Snapshot importSnapshot(String scene) {
        active(scene);
        var project = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()).file().toPath();
        return new ImageImportService.Snapshot(project, scenes.getAssetMetaDatabase().toSnapshotJson());
    }

    public ImportRequest beginImport(String scene, String token) {
        var snapshot = importSnapshot(scene);
        if (token == null) {
            pendingImport = null;
            return new ImportRequest(snapshot, null, null, 0);
        }
        var pending = pendingImport;
        require(pending != null && pending.token.equals(token), "INVALID_REFERENCE");
        pendingImport = null;
        require(System.nanoTime() - pending.expires < 0, "IMPORT_EXPIRED");
        return new ImportRequest(snapshot, pending.approval, token, pending.expires);
    }

    public Map<String, Object> approveImport(String scene, ImportRequest request, ImageImportService.Approval approval) {
        require(request.snapshot.equals(importSnapshot(scene)), "STALE_IMPORT");
        String token = reference();
        // Retain digests only, never the source bytes or the catalog snapshot.
        pendingImport = new ImportRequest(null, approval, token,
                System.nanoTime() + IMPORT_TTL);
        return Map.of("name", approval.name(), "assetType", "IMAGE", "format", approval.format(),
                "width", approval.width(), "height", approval.height(), "bytes", approval.bytes(), "importToken", token);
    }

    public Map<String, Object> publishImport(String scene, ImportRequest request, ImageImportService.Staged staged) {
        var ref = publish(scene, request.expires, staged, AssetType.IMAGE, List.of());
        var image = request.approval;
        return Map.of("assetRef", ref, "name", image.name(), "assetType", "IMAGE",
                "width", image.width(), "height", image.height(), "imported", true);
    }

    private String publish(String scene, long expires, ImageImportService.Staged staged, AssetType type,
                           List<String> imageRefs) {
        active(scene);
        require(System.nanoTime() - expires < 0, "IMPORT_EXPIRED");
        images.requireImages(imageRefs, "CATALOG_CHANGED");
        var project = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()).file().toPath();
        // MCP acquisition is create-only. It cannot replace a source held by a WORLD reader.
        require(!scenes.isTilesetImportInProgress(), "BUSY");
        int id;
        try {
            id = staged.publish(scenes.getAssetMetaDatabase(), project);
        } catch (ImageImportSource.Rejected refused) {
            throw new Failure(refused.getMessage());
        } catch (java.io.IOException | RuntimeException failed) {
            var failure = new Failure("IMPORT_FAILED");
            failure.initCause(failed);
            throw failure;
        }
        try {
            scenes.refreshImportedAssets(true);
            return images.published(id, type, project);
        } catch (java.io.IOException | RuntimeException late) {
            var failure = new Failure("OUTCOME_UNKNOWN");
            failure.initCause(late);
            throw failure;
        }
    }

    public Change create(Edit edit, String assetRef) {
        return drop(edit, assetRef, true);
    }

    public Change place(Edit edit, String assetRef) {
        return drop(edit, assetRef, false);
    }

    private void checkDrop(SceneEditorContext context, Edit edit) {
        checkWrite(context, edit.layerRef, edit.expectedRevision);
        checkInteraction(context, edit.expectedRevision);
    }

    private Change drop(Edit edit, String assetRef, boolean imagesOnly) {
        try {
            return placeAsset(edit, assetRef, imagesOnly);
        } catch (PlacementSource.Failure failure) {
            if (placementDiagnostics != null) {
                placementDiagnostics.accept(failure);
            }
            var refusal = new Failure(switch (failure.problem) {
                case MISSING -> "MISSING_DEPENDENCY";
                case DENIED -> "ACCESS_DENIED";
                case INVALID, IO -> "CREATION_FAILED";
            });
            refusal.initCause(failure);
            throw refusal;
        }
    }

    private java.util.function.Consumer<PlacementSource.Failure> placementDiagnostics;

    public StudioAutomation withPlacementDiagnostics(java.util.function.Consumer<PlacementSource.Failure> report) {
        placementDiagnostics = report;
        return this;
    }

    private Change placeAsset(Edit edit, String assetRef, boolean imagesOnly) {
        var context = active(edit.sceneRef);
        checkDrop(context, edit);
        var history = context.historyManager();
        int cursor = history.getCursor();
        var editor = ops.get();
        var source = images.resolve(assetRef, imagesOnly, context.sceneIdentity());
        require(active(edit.sceneRef) == context, "INVALID_REFERENCE");
        checkDrop(context, edit);
        float x = edit.position.x;
        float y = edit.position.y;
        int id;
        try {
            id = switch (source.type()) {
                case IMAGE -> editor.createStandaloneSprite(source.relative(), x, y, source.name());
                case ANIMATION -> editor.createAnimationSprite(source.relative(), x, y, source.name());
                case PARTICLE -> editor.createParticleEffect(source.relative(), x, y, source.name());
                default -> throw new Failure("INVALID_REFERENCE");
            };
        } finally {
            // A repack request can throw after native registration, before the editor returns the ID.
            if (history.getMutationRevision() == edit.expectedRevision + 1
                    && history.getCursor() == cursor + 1 && history.undoHead() instanceof CreateEntityCommand head) {
                // Native creation assigns the stable ID now, but ECS subscription delivery can be later.
                context.identityRegistry().indexEntityImmediately(head.getCreatedEntityId());
                int stable = SceneReferences.stable(context, head.getCreatedEntityId());
                if (stable > 0) {
                    trackCreations(context, List.of(stable));
                }
            }
        }
        require(id >= 0, history.getMutationRevision() == edit.expectedRevision ? "CREATION_FAILED" : "OUTCOME_UNKNOWN");
        int stable = SceneReferences.stable(context, id);
        long historyId = history.historyIds().historyIdOfEntity(id);
        var key = new Created(stable, historyId);
        require(stable > 0 && historyId > 0 && bound(context, key) == id
                && history.undoHead() instanceof CreateEntityCommand command && command.getCreatedEntityId() == id
                && history.getMutationRevision() == edit.expectedRevision + 1 && history.getCursor() == cursor + 1
                && edit.layerRef.equals(activeLayer(context).layerRef) && edit.position.equals(position(context, id)),
                "OUTCOME_UNKNOWN");
        var state = PlacementState.read(context, id, source.type(), source.id(), source.relative());
        require(state != null, "OUTCOME_UNKNOWN");
        String ref = entityRefs.issue(stable);
        if (source.type() == AssetType.IMAGE) {
            created.put(ref, key);
        }
        remember(history, ref, new PlacementProof(edit.layerRef, key, source, state));
        return new Change(ref, null, position(context, id), true, last.revision, last.token);
    }

    private int resolve(SceneEditorContext context, String ref) {
        var key = created.get(ref);
        require(key != null, "INVALID_REFERENCE");
        int id = bound(context, key);
        require(id >= 0 && context.world().getMapper(EntityMetaComponent.class).get(id).kind == EntityKind.SPRITE,
                "INVALID_REFERENCE");
        return id;
    }

    private static int bound(SceneEditorContext context, Created key) {
        int id = context.identityRegistry().findByStableId(key.stable);
        var world = context.world();
        var ids = context.historyManager().historyIds();
        return id >= 0 && context.identityRegistry().getStableId(id) == key.stable
                && ids.entityOfHistoryId(key.historyId) == id && ids.historyIdOfEntity(id) == key.historyId
                && world.getMapper(EntityMetaComponent.class).has(id)
                && !world.getMapper(GameObjectMemberComponent.class).has(id)
                && !world.getMapper(GameObjectComponent.class).has(id)
                && world.getMapper(TransformComponent.class).has(id)
                && context.layerService().getEffectiveLayerEntity(id) == context.selectionService().getActivelayerId()
                ? id : -1;
    }

    public Change move(Edit edit, String ref) {
        var context = active(edit.sceneRef);
        checkWrite(context, edit.layerRef, edit.expectedRevision);
        int id = resolve(context, ref);
        var before = position(context, id);
        if (before.x == edit.position.x && before.y == edit.position.y) {
            return new Change(ref, before, before, false, edit.expectedRevision, null);
        }
        var history = context.historyManager();
        int cursor = history.getCursor();
        ops.get().applyTransform(IntArray.with(id), edit.position.x, edit.position.y,
                null, null, null, null, null, null, null);
        require(history.undoHead() instanceof GizmoTransformCommand, "OUTCOME_UNKNOWN");
        return commit(history, cursor, edit, ref, before, position(context, resolve(context, ref)));
    }

    private Change commit(HistoryManager history, int cursor, Edit edit, String ref, Position before, Position after) {
        require(edit.position.equals(after) && history.getMutationRevision() == edit.expectedRevision + 1
                && history.getCursor() == cursor + 1 && history.undoHead() != null, "OUTCOME_UNKNOWN");
        remember(history, ref, new SpriteProof(edit.layerRef, before, after));
        return new Change(ref, before, after, true, last.revision, last.token);
    }

    /** Capture only immutable identities and the owning context, never a client or its proofs. */
    private static void trackCreations(SceneEditorContext context, java.util.Collection<Integer> keys) {
        var stableIds = List.copyOf(keys);
        context.historyManager().onRedoDiscard(() -> {
            for (int stable : stableIds) {
                if (context.identityRegistry().findByStableId(stable) < 0) {
                    context.expireReferences(stable);
                }
            }
        });
    }

    private void remember(HistoryManager history, String ref, EditProof edit) {
        remember(history, ref, edit, null);
    }

    private void remember(HistoryManager history, String ref, EditProof edit, SceneSpatial.Proof spatial) {
        remember(history, ref, edit, spatial, null, null);
    }

    private void remember(HistoryManager history, String ref, EditProof edit, SceneSpatial.Proof spatial,
                          TiledDepthPlan.Proof depth, VolumeProposal.Proof volume) {
        preview = null;
        layerPreview = null;
        spatialPreview = null;
        physicsPreview = null;
        bodyPreview = null;
        shapePreview = null;
        jointPreview = null;
        associationPreview = null;
        last = new Undo(reference(), history.getMutationRevision(), history.getCursor(),
                new WeakReference<>(history.undoHead()), ref, edit, spatial, depth, volume);
    }

    public UndoResult undo(String scene, long revision, String token) {
        var context = active(scene);
        Undo proof = last;
        var history = context.historyManager();
        require(proof != null && proof.token.equals(token) && proof.revision == history.getMutationRevision()
                && proof.cursor == history.getCursor() && history.undoHead() != null
                && proof.head.get() == history.undoHead(), "UNDO_CONFLICT");
        if (proof.edit instanceof AssociationProof association) {
            checkInteraction(context, revision);
            require(!panning.getAsBoolean(), "BUSY");
            require(currentCatalog().identity.equals(association.project)
                    && java.util.Objects.equals(currentAssociation().before(), association.change.after()), "UNDO_CONFLICT");
            undoHead(history, proof);
            require(java.util.Objects.equals(currentAssociation().before(), association.change.before()), "OUTCOME_UNKNOWN");
            return new SceneUndone(scene, true, history.getMutationRevision());
        }
        if (proof.edit instanceof GroupProof group) {
            return undoGroup(context, revision, proof, group);
        }
        if (proof.edit instanceof MoveProof move) {
            return undoMove(context, revision, proof, move);
        }
        if (proof.edit instanceof InstanceProof instance) {
            checkInteraction(context, revision);
            dropLayer(context, instance.layer);
            require(instance.state.matches(context), "UNDO_CONFLICT");
            structure(context).requireNoSurvivingReferences(instance.state.bindings().keySet());
            undoHead(history, proof);
            require(instance.state.removed(context), "OUTCOME_UNKNOWN");
            return new Undone(proof.ref, false, null, history.getMutationRevision());
        }
        if (proof.edit instanceof JointProof) {
            checkJointInteraction(context, revision);
            undoHead(history, proof);
            return new SceneUndone(scene, true, history.getMutationRevision());
        }
        if (proof.edit instanceof BodyProof) {
            checkInteraction(context, revision);
            require(!panning.getAsBoolean() && !context.physicsSelectionService().hasSelectedShape(), "BUSY");
            int id = inspection(context).resolveEntity(proof.ref);
            undoHead(history, proof);
            require(inspection(context).resolveEntity(proof.ref) == id, "OUTCOME_UNKNOWN");
            return new Undone(proof.ref, true, null, history.getMutationRevision());
        }
        if (proof.edit instanceof PhysicsProof physics) {
            checkInteraction(context, revision);
            require(!panning.getAsBoolean(), "BUSY");
            var settings = context.scenePhysics();
            try {
                require(settings != null && settings.current().equals(physics.after), "UNDO_CONFLICT");
            } catch (IllegalArgumentException invalid) {
                throw new Failure("UNDO_CONFLICT");
            }
            undoHead(history, proof);
            require(settings.current().equals(physics.before), "OUTCOME_UNKNOWN");
            return new SceneUndone(scene, true, history.getMutationRevision());
        }
        if (proof.volume != null) {
            checkInteraction(context, revision);
            require(!panning.getAsBoolean(), "BUSY");
            int id = proof.volume.applied().dependencies().id();
            try {
                require(depthState(context, depthTarget(context, proof.ref), true).equals(proof.volume.applied())
                        && proof.volume.change().matches(context.world(), id, true), "UNDO_CONFLICT");
            } catch (RuntimeException conflict) {
                throw new Failure("UNDO_CONFLICT");
            }
            undoHead(history, proof);
            require(proof.volume.change().matches(context.world(), id, false), "OUTCOME_UNKNOWN");
            return new Undone(proof.ref, true, null, history.getMutationRevision());
        }
        if (proof.depth != null) {
            checkInteraction(context, revision);
            require(!panning.getAsBoolean(), "BUSY");
            verifyDepth(context, proof.depth, false, "UNDO_CONFLICT");
            undoHead(history, proof);
            verifyDepth(context, proof.depth, true, "OUTCOME_UNKNOWN");
            return new Undone(proof.ref, true, null, history.getMutationRevision());
        }
        if (proof.spatial != null) {
            checkInteraction(context, revision);
            require(!panning.getAsBoolean(), "BUSY");
            verifySpatial(context, proof.spatial, false);
            undoHead(history, proof);
            verifySpatial(context, proof.spatial, true);
            if (proof.spatial.before().role() != null) {
                return new LayerUndone(proof.ref, true, history.getMutationRevision());
            }
            return new Undone(proof.ref, true, null, history.getMutationRevision());
        }
        if (proof.edit instanceof SceneLayerDeletion.Proof deleted) {
            checkInteraction(context, revision);
            var deletion = new SceneLayerDeletion(context, layerRefs, entityRefs);
            String ref = deletion.undo(deleted, () -> undoHead(history, proof));
            activeLayer(context);
            return new LayerUndone(ref, true, history.getMutationRevision());
        }
        if (proof.edit instanceof SceneLayers.Proof layer) {
            checkInteraction(context, revision);
            var layers = new SceneLayers(context, layerRefs);
            layers.verifyUndo(layer);
            undoHead(history, proof);
            activeLayer(context);
            return new LayerUndone(layers.restored(layer, proof.ref), layer.before() != null,
                    history.getMutationRevision());
        }
        if (proof.edit instanceof BatchRequest.Proof batch) {
            checkInteraction(context, revision);
            var layers = batch.layers();
            if (layers != null) {
                require(layers.matches(context, true), "UNDO_CONFLICT");
                for (var entry : batch.states().entrySet()) {
                    require(entry.getValue().matches(context, entry.getKey()), "UNDO_CONFLICT");
                }
                for (int stable : layers.created().values()) {
                    int id = context.identityRegistry().findByStableId(stable);
                    int index = context.layerService().indexOfLayerEntity(id);
                    require(!context.layerService().hasRootContent(index, entity -> {
                        int key = context.identityRegistry().getStableId(entity);
                        var expected = batch.states().get(key);
                        return expected != null && expected.layerStable() == stable
                                && context.identityRegistry().findByStableId(key) == entity;
                    }), "UNDO_CONFLICT");
                }
            }
            for (int stable : batch.targets()) {
                int id = context.identityRegistry().findByStableId(stable);
                require(id >= 0 && SceneReferences.stable(context, id) == stable, "UNDO_CONFLICT");
                if (layers == null || !layers.locks().contains(batch.states().get(stable).layerStable())) {
                    SceneProperties.writableLayer(context, id);
                }
            }
            var removed = new HashSet<>(batch.copies());
            if (layers != null) {
                removed.addAll(layers.created().values());
            }
            if (!removed.isEmpty()) {
                structure(context).requireNoSurvivingReferences(removed);
            }
            int original = batch.representsLayer() ? -1 : entityRefs.resolve(context, proof.ref);
            boolean removedRepresentative = original >= 0 && batch.copies().contains(SceneReferences.stable(context, original));
            undoHead(history, proof);
            if (layers != null) {
                require(layers.matches(context, false), "OUTCOME_UNKNOWN");
                activeLayer(context);
                if (batch.representsLayer()) {
                    int stable = layers.representative();
                    boolean exists = !layers.created().containsValue(stable);
                    return new LayerUndone(exists ? layerRefs.issueLayer(context, stable) : proof.ref,
                            exists, history.getMutationRevision());
                }
            }
            if (removedRepresentative) {
                return new Undone(proof.ref, false, null, history.getMutationRevision());
            }
            Position restored = context.world().getMapper(GameObjectMemberComponent.class).has(original)
                    ? null : position(context, original);
            return new Undone(proof.ref, true, restored, history.getMutationRevision());
        }
        if (proof.edit instanceof SceneStructure.Proof structureProof) {
            checkInteraction(context, revision);
            Position restored = structure(context).undo(structureProof, () -> undoHead(history, proof));
            return new Undone(proof.ref, restored != null, restored, history.getMutationRevision());
        }
        if (proof.edit instanceof PropertyProof property) {
            checkInteraction(context, revision);
            int id = inspection(context).resolveEntity(proof.ref);
            int layer = SceneProperties.writableLayer(context, id);
            var target = context.entityProperties().target(id);
            require(SceneReferences.stable(context, layer) == property.layerStable
                    && history.historyIds().historyIdOfEntity(id) == property.historyId
                    && history.historyIds().entityOfHistoryId(property.historyId) == id
                    && property.matchesSpatial(history.undoHead(), target, true)
                    && property.after.equals(propertiesCodec.values(target, property.keys)), "UNDO_CONFLICT");
            var command = history.undoHead();
            undoHead(history, proof);
            require(property.matchesSpatial(command, target, false)
                    && property.before.equals(propertiesCodec.values(target, property.keys)), "OUTCOME_UNKNOWN");
            Position restored = context.world().getMapper(TransformComponent.class).has(id)
                    && !context.world().getMapper(GameObjectMemberComponent.class).has(id) ? position(context, id) : null;
            return new Undone(proof.ref, true, restored, history.getMutationRevision());
        }
        if (proof.edit instanceof PlacementProof creation) {
            checkWrite(context, creation.layerRef, revision);
            var key = creation.key;
            int id = bound(context, key);
            var source = creation.source;
            require(id >= 0 && creation.state.equals(PlacementState.read(context, id,
                    source.type(), source.id(), source.relative())), "UNDO_CONFLICT");
            undoHead(history, proof);
            // A legitimate Redo restores these bindings. Discarding that branch expires the handle.
            require(context.identityRegistry().findByStableId(key.stable) < 0
                    && history.historyIds().entityOfHistoryId(key.historyId) < 0, "OUTCOME_UNKNOWN");
            return new Undone(proof.ref, false, null, history.getMutationRevision());
        }
        var sprite = (SpriteProof) proof.edit;
        checkWrite(context, sprite.layerRef, revision);
        int id = resolve(context, proof.ref);
        require(sprite.after.equals(position(context, id)), "UNDO_CONFLICT");
        undoHead(history, proof);
        var restored = position(context, resolve(context, proof.ref));
        require(sprite.before.equals(restored), "OUTCOME_UNKNOWN");
        return new Undone(proof.ref, true, restored, history.getMutationRevision());
    }

    private static Failure undoFailure(EditProof edit, AtomicCommand.Failure failed) {
        if (edit instanceof BatchRequest.Proof batch) {
            return BatchRequest.failure(failed, batch.operations());
        }
        if (edit instanceof SceneStructure.Proof structure) {
            if (failed.recoveryFailed) {
                return new BatchFailure("OUTCOME_UNKNOWN", failed.index, structure.operation(), "unknown");
            }
            return BatchRequest.failure(failed, List.of(structure.operation()));
        }
        return new Failure(failed.recoveryFailed ? "OUTCOME_UNKNOWN" : "UNDO_CONFLICT");
    }

    private void undoHead(HistoryManager history, Undo proof) {
        var head = history.undoHead();
        boolean accepted;
        try {
            accepted = undoActive.getAsBoolean();
        } catch (AtomicCommand.Failure failed) {
            throw undoFailure(proof.edit, failed);
        } catch (IllegalStateException observer) {
            if (!(proof.edit instanceof AssociationProof)) {
                throw new Failure("OUTCOME_UNKNOWN");
            }
            // The caller verifies the exact restored value in addition to the cursor and revision below.
            accepted = true;
        }
        if (head instanceof AtomicCommand command && command.failure() != null) {
            throw undoFailure(proof.edit, command.failure());
        }
        require(accepted && history.getCursor() == proof.cursor - 1
                && history.getMutationRevision() == proof.revision + 1, "OUTCOME_UNKNOWN");
        last = null;
    }

    private static Position position(SceneEditorContext context, int id) {
        var transform = context.world().getMapper(TransformComponent.class).get(id);
        return new Position(transform.x, transform.y);
    }

    static String reference() {
        return UUID.randomUUID().toString();
    }

    static void require(boolean valid, String code) {
        if (!valid) {
            throw new Failure(code);
        }
    }
}
