package games.pixscape.studio.service.gameobject;


import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.*;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.physics.*;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.gameobject.GameObjectAssetId;
import games.pixscape.runtime.gameobject.GameObjectAssetLoader;
import games.pixscape.runtime.hierarchy.GameObjectTransformMath;
import games.pixscape.runtime.property.PropertySet;
import games.pixscape.runtime.render.JointDirtyBits;
import games.pixscape.runtime.render.SortKey64;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.*;
import games.pixscape.studio.history.initializer.GenericEntityInitializer;
import games.pixscape.studio.io.StudioIO;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.SelectionService;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService.PreparedCreation;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphCaptureService;
import games.pixscape.studio.service.entitygraph.EntityGraphEntry;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationResult;
import games.pixscape.studio.service.property.PropertyReferenceMapper;
import games.pixscape.studio.service.zorder.LayerLogicalOrderService;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

/**
 * Studio publication and diagnostic-reading boundary for {@code .gameobject} assets.
 */
public final class GameObjectAssetService {
    /**
     * The one authoritative interpretation of a Game Object publication selection.
     */
    public enum SelectionMode {
        CONVERT_SELECTION,
        SAVE_EXISTING_GAME_OBJECT,
        UNAVAILABLE
    }

    /**
     * Effective roots are normalized before this result is published: a selected descendant
     * of a selected Game Object root is never captured a second time.
     */
    public record SelectionClassification(
            SelectionMode mode, IntArray effectiveSelection, String rejection, String actionLabel) {
        public boolean isAvailable() {
            return mode != SelectionMode.UNAVAILABLE;
        }
    }

    private static final String CONVERT_ACTION_LABEL = "Convert Selection to Game Object…";
    private static final String SAVE_ACTION_LABEL = "Save as Game Object Asset…";

    private final World world;
    private final GameObjectGrouping grouping;
    private final EditorDocumentType documentType;
    private final HistoryManager historyManager;
    private final IdentityRegistry identityRegistry;
    private final IntConsumer onCreatedEntity;
    private final IntConsumer rootSelection;
    private final SelectionService selectionService;
    private final PhysicsService physicsService;
    private final BooleanSupplier scenePhysicsEnabled;
    private final GameObjectAssetLoader loader = new GameObjectAssetLoader();
    private final GameObjectEntityDataMapper mapper = new GameObjectEntityDataMapper();
    private final GameObjectJointDataMapper jointMapper = new GameObjectJointDataMapper();

    public GameObjectAssetService(World world) {
        this(world, null, null, null, null, null, null, () -> true);
    }

    public GameObjectAssetService(
            World world, HistoryManager historyManager,
            IdentityRegistry identityRegistry, IntConsumer onCreatedEntity,
            IntConsumer rootSelection) {
        this(world, historyManager, identityRegistry, onCreatedEntity, rootSelection, null, null, () -> true);
    }

    public GameObjectAssetService(
            World world, HistoryManager historyManager,
            IdentityRegistry identityRegistry, IntConsumer onCreatedEntity,
            IntConsumer rootSelection, SelectionService selectionService) {
        this(world, historyManager, identityRegistry, onCreatedEntity, rootSelection,
                selectionService, null, () -> true);
    }

    public GameObjectAssetService(
            World world, HistoryManager historyManager,
            IdentityRegistry identityRegistry, IntConsumer onCreatedEntity,
            IntConsumer rootSelection, SelectionService selectionService,
            PhysicsService physicsService) {
        this(world, historyManager, identityRegistry, onCreatedEntity, rootSelection,
                selectionService, physicsService, () -> true);
    }

    public GameObjectAssetService(
            World world, HistoryManager historyManager,
            IdentityRegistry identityRegistry, IntConsumer onCreatedEntity,
            IntConsumer rootSelection, SelectionService selectionService,
            PhysicsService physicsService, BooleanSupplier scenePhysicsEnabled) {
        this(world, historyManager, identityRegistry, onCreatedEntity, rootSelection, selectionService,
                physicsService, scenePhysicsEnabled, EditorDocumentType.SCENE);
    }

    public GameObjectAssetService(
            World world, HistoryManager historyManager, IdentityRegistry identityRegistry,
            IntConsumer onCreatedEntity, IntConsumer rootSelection, SelectionService selectionService,
            PhysicsService physicsService, BooleanSupplier scenePhysicsEnabled, EditorDocumentType documentType) {
        this.documentType = java.util.Objects.requireNonNull(documentType, "documentType");
        if (world == null) throw new IllegalArgumentException("World is required.");
        this.world = world;
        this.grouping = new GameObjectGrouping(world);
        this.historyManager = historyManager;
        this.identityRegistry = identityRegistry;
        this.onCreatedEntity = onCreatedEntity;
        this.rootSelection = rootSelection;
        this.selectionService = selectionService;
        this.physicsService = physicsService;
        if (scenePhysicsEnabled == null) throw new IllegalArgumentException("scenePhysicsEnabled is required.");
        this.scenePhysicsEnabled = scenePhysicsEnabled;
    }

    public String serializeGameObject(EntityGraph graph) {
        return loader.toJson(createAsset(graph, Integer.MAX_VALUE));
    }

    public void saveGameObject(FileHandle file, EntityGraph graph) {
        if (graph == null || graph.isEmpty()) {
            throw new IllegalArgumentException("Game Object hierarchy is required.");
        }
        if (file == null || !file.name().endsWith(GameObjectAsset.EXTENSION)) {
            throw new IllegalArgumentException("Invalid Game Object file " + file + ", expected " + GameObjectAsset.EXTENSION);
        }
        StudioIO.writeUtf8Atomic(file, serializeGameObject(graph));
        notifySaved(file);
    }

    public GameObjectAsset loadGameObjectAsset(FileHandle file) {
        return loader.load(file);
    }

    /**
     * Compatibility preflight for callers that specifically require a wrapping conversion.
     */
    public boolean canConvertSelectionToGameObject(IntArray selection) {
        return classifySelection(selection).mode == SelectionMode.CONVERT_SELECTION;
    }

    /**
     * Returns the current preflight reason, or {@code null} when the requested action is available.
     */
    public String conversionRejection(IntArray selection) {
        return classifySelection(selection).rejection;
    }

    /**
     * Classifies selection shape and validates the corresponding operation boundary.
     * Consumers use this result for wording, enabled state and execution; they do not
     * independently infer whether a selected Game Object should be wrapped or saved.
     */
    public SelectionClassification classifySelection(IntArray selection) {
        IntArray effective = grouping.normalizeSelection(selection);
        if (effective.size == 0) {
            return unavailable(effective, "Select one or more supported top-level entities.",
                    CONVERT_ACTION_LABEL);
        }

        int only = effective.size == 1 ? effective.first() : -1;
        boolean existingGameObject = only >= 0 && world.getMapper(GameObjectComponent.class).has(only);
        String actionLabel = existingGameObject ? SAVE_ACTION_LABEL : CONVERT_ACTION_LABEL;
        if (existingGameObject && world.getMapper(GameObjectMemberComponent.class).has(only)) {
            return unavailable(effective,
                    "Nested Game Objects cannot be saved as standalone assets.", actionLabel);
        }

        try {
            if (existingGameObject) {
                prepareExistingGameObjectSave(only);
                return new SelectionClassification(SelectionMode.SAVE_EXISTING_GAME_OBJECT,
                        effective, null, actionLabel);
            }
            grouping.prepareConversion(effective);
            return new SelectionClassification(SelectionMode.CONVERT_SELECTION,
                    effective, null, actionLabel);
        } catch (RuntimeException failure) {
            return unavailable(effective, failure.getMessage(), actionLabel);
        }
    }

    /**
     * Publishes a new immutable asset then wraps the same selected scene entities in its root.
     */
    public void convertSelectionToGameObject(
            FileHandle gameObjectFile, FileHandle previewFile, String logicalAssetId) {
        if (historyManager == null || identityRegistry == null || selectionService == null) {
            throw new IllegalStateException("Game Object conversion dependencies are not configured.");
        }
        if (gameObjectFile == null || previewFile == null) {
            throw new IllegalArgumentException("Game Object asset and preview paths are required.");
        }
        if (gameObjectFile.exists()) {
            throw new IllegalArgumentException("A Game Object asset already exists: " + gameObjectFile.path());
        }
        String canonicalId = GameObjectAssetId.normalize(logicalAssetId);
        var effective = grouping.normalizeSelection(selectionService.getSelectionSnapshot());
        if (effective.size == 1 && world.getMapper(GameObjectComponent.class).has(effective.first())) {
            throw new IllegalArgumentException("Select Save as Game Object Asset for an existing root.");
        }
        GameObjectGrouping.ConversionPlan plan = grouping.prepareConversion(effective);
        GameObjectAsset asset = createConversionAsset(plan);
        ConvertSelectionToGameObjectCommand command = new ConvertSelectionToGameObjectCommand(
                world, historyManager.historyIds(), identityRegistry, selectionService,
                plan.selectedTopToBottom(), plan.order(), plan.rootX(), plan.rootY(),
                plan.rootOriginX(), plan.rootOriginY(), canonicalId);
        try {
            loader.save(gameObjectFile, asset);
            historyManager.execute(command);
        } catch (RuntimeException | Error failure) {
            if (command.getCreatedEntityId() < 0 && gameObjectFile.exists()) {
                gameObjectFile.delete();
            }
            throw failure;
        }
        notifySaved(gameObjectFile);
    }

    /**
     * Publishes one existing top-level Game Object hierarchy without changing Scene state.
     * In particular, provenance, IDs, transforms, membership, selection and History are untouched.
     */
    public void saveExistingGameObjectAsAsset(
            FileHandle gameObjectFile, FileHandle previewFile, String logicalAssetId) {
        if (selectionService == null) {
            throw new IllegalStateException("Game Object save dependencies are not configured.");
        }
        if (gameObjectFile == null || previewFile == null) {
            throw new IllegalArgumentException("Game Object asset and preview paths are required.");
        }
        if (gameObjectFile.exists()) {
            throw new IllegalArgumentException("A Game Object asset already exists: " + gameObjectFile.path());
        }
        GameObjectAssetId.normalize(logicalAssetId);
        var selection = grouping.normalizeSelection(selectionService.getSelectionSnapshot());
        if (selection.size != 1) {
            throw new IllegalArgumentException("Select a single Game Object root.");
        }
        var asset = captureRoot(selection.first(), Integer.MAX_VALUE);
        loader.save(gameObjectFile, asset);
        notifySaved(gameObjectFile);
    }

    /** Returns only detached writer data. No scene selection or history state is consulted. */
    public GameObjectAsset capturePublished(SceneEditorContext context, int root, int limit) {
        if (context.world() != world || context.documentType() != EditorDocumentType.SCENE
                || !context.hasCurrentGeometry()) {
            throw new IllegalStateException("Wait for the active scene to finish processing.");
        }
        grouping.requireConvertibleTopLevel(root);
        int layer = world.getMapper(EntityIndexComponent.class).get(root).layerIndex;
        if (layer < 0 || context.layerService().getLayerEntity(layer) < 0) {
            throw new IllegalArgumentException("A scene layer is required.");
        }
        return captureRoot(root, limit);
    }

    private GameObjectAsset captureRoot(int root, int limit) {
        requireRoot(root);
        var capture = new EntityGraphCaptureService(world);
        IntArray hierarchy = world.getSystem(games.pixscape.runtime.system.GameObjectCompositionSystem.class) == null
                ? grouping.collectConversionHierarchy(IntArray.with(root))
                : GameObjectInspection.publicationOrder(world, root, limit);
        GameObjectInspection.limit(hierarchy.size <= limit);
        grouping.requireConvertiblePhysicsHierarchy(hierarchy);
        return createAsset(capture.captureOrderedHierarchy(hierarchy), limit);
    }

    /** Studio thread, after durable creation and a final active-project check. */
    public static void published(FileHandle file) {
        var saved = new games.pixscape.studio.event.EventFlow.GameObjectSaved(file);
        games.pixscape.studio.event.EventFlow.i().publish(saved);
        games.pixscape.studio.event.EventFlow.i().publish(
                new games.pixscape.studio.event.EventFlow.GameObjectsChanged(
                        games.pixscape.studio.event.EventFlow.tag(file), true, saved));
    }

    private static void notifySaved(FileHandle file) {
        games.pixscape.studio.event.EventFlow.i().publish(
                new games.pixscape.studio.event.EventFlow.GameObjectSaved(file));
    }

    /**
     * Instantiates one validated asset as a real hierarchy in one atomic History command.
     */
    public EntityGraphInstantiationResult instantiateGameObject(
            FileHandle file, String logicalAssetId, int destinationLayer,
            float rootWorldX, float rootWorldY) {
        if (historyManager == null || identityRegistry == null) {
            throw new IllegalStateException("Game Object instantiation dependencies are not configured.");
        }
        GameObjectAsset asset = loader.load(file);
        int activeLights = prepareRoot(asset, destinationLayer);
        if (!historyManager.prepareLightCreation(activeLights,
                () -> instantiateGameObject(file, logicalAssetId, destinationLayer, rootWorldX, rootWorldY)))
            return EntityGraphInstantiationResult.empty();
        return createInstance(asset, logicalAssetId, destinationLayer, rootWorldX, rootWorldY, null, null);
    }

    /** Admission shared by manual drops and explicit scene placements. Does not reserve identities. */
    public int prepareRoot(GameObjectAsset asset, int destinationLayer) {
        SpatialActorAdmission.requireAssetDestination(world, asset, destinationLayer, documentType);
        if (containsAuthoredPhysics(asset)) {
            if (!scenePhysicsEnabled.getAsBoolean()) {
                throw new IllegalStateException(
                        "Cannot instantiate a Game Object with authored Physics while scene Physics is disabled.");
            }
        }
        return activeLights(asset);
    }

    void checkPlacementScale(GameObjectAsset asset, float expected) {
        if (containsAuthoredPhysics(asset) && (!Float.isFinite(expected) || expected <= 0f
                || Math.abs(pixelsPerMeter() - expected) > Math.ulp(expected) * 2)) {
            throw new IllegalStateException("Inconsistent scene pixelsPerMeter.");
        }
    }

    public EntityGraphInstantiationResult place(SceneEditorContext context, GameObjectAsset asset, String name,
                                                 int layer, float x, float y, SpatialInsertion insertion) {
        if (context.world() != world || context.historyManager() != historyManager) {
            throw new IllegalArgumentException("Detached scene.");
        }
        prepareRoot(asset, layer);
        if (insertion != null) {
            if (insertion.layer() != layer) {
                throw new IllegalArgumentException("Parent layer changed.");
            }
            return insertion.intent(() -> createInstance(asset, name, layer, x, y, insertion, context)).accept().get();
        }
        return createInstance(asset, name, layer, x, y, null, context);
    }

    private static int activeLights(GameObjectAsset asset) {
        int activeLights = 0;
        for (var data : asset.entities)
            if (games.pixscape.runtime.render.lighting.ActiveLights.isActive(
                    data.visibility == null || data.visibility.visible, data.pointLight != null, data.pointLight != null && data.pointLight.enabled,
                    data.coneLight != null, data.coneLight != null && data.coneLight.enabled)) activeLights++;
        return activeLights;
    }

    public SpatialInsertion.Intent prepareInstanceInto(FileHandle file, String logicalId, int parent,
                                                        float worldX, float worldY) {
        String canonical = GameObjectAssetId.normalize(logicalId);
        byte[] source = file.readBytes();
        var asset = loader.load(file);
        var plan = prepareInsertion(asset, parent, worldX, worldY);
        return plan.intent(() -> {
            if (!file.exists() || !java.util.Arrays.equals(source, file.readBytes())
                    || containsAuthoredPhysics(asset) && !scenePhysicsEnabled.getAsBoolean()) {
                throw new IllegalArgumentException("Game Object source or scene Physics changed.");
            }
            return createInstance(asset, canonical, plan.layer(), worldX, worldY, plan, null);
        });
    }

    public SpatialInsertion prepareInsertion(GameObjectAsset asset, int parent, float worldX, float worldY) {
        if (containsAuthoredPhysics(asset) && (!scenePhysicsEnabled.getAsBoolean() || physicsService == null)) {
            throw new IllegalArgumentException("Game Object requires scene Physics.");
        }
        List<EntityGraphEntry> entries = new ArrayList<>();
        float dx = worldX;
        float dy = worldY;
        for (var data : topologicalOrder(asset)) {
            if (data.sourceEntityId == asset.rootSourceEntityId) {
                dx -= data.transform.x;
                dy -= data.transform.y;
            }
            var generic = mapper.toGraphEntry(world, data).initializerFor(world);
            if (data.physicsBody != null) generic.preparePhysicsCandidate();
            entries.add(new EntityGraphEntry(data.sourceEntityId, data.parentSourceEntityId,
                    data.gameObject != null, generic, data.customProperties));
        }
        return new SpatialInsertion(world, historyManager, documentType, parent, new EntityGraph(entries),
                dx, dy, activeLights(asset));
    }

    private EntityGraphInstantiationResult createInstance(GameObjectAsset asset, String logicalAssetId,
                                                          int destinationLayer, float rootWorldX, float rootWorldY,
                                                          SpatialInsertion plan, SceneEditorContext placement) {
        String canonicalId = GameObjectAssetId.normalize(logicalAssetId);
        IntIntMap sourceToStable = new IntIntMap(asset.entities.size);
        for (GameObjectAsset.GameObjectEntityData data : asset.entities) {
            sourceToStable.put(data.sourceEntityId, identityRegistry.allocateStableId());
        }

        List<GameObjectAsset.GameObjectEntityData> ordered = topologicalOrder(asset);
        IntArray createdIds = new IntArray(false, ordered.size() + asset.joints.size);
        createdIds.setSize(ordered.size() + asset.joints.size);
        IntIntMap sourceToCreated = new IntIntMap(ordered.size());
        IntIntMap jointToCreated = new IntIntMap(asset.joints.size);
        List<Command> commands = new ArrayList<>(ordered.size() + asset.joints.size + 2);
        for (GameObjectAsset.GameObjectEntityData data : ordered) {
            GenericEntityInitializer generic = plan == null ? mapper.toGraphEntry(world, data).initializerFor(world)
                    : plan.initializer(data.sourceEntityId);
            if (data.physicsBody != null) {
                if (physicsService == null) {
                    throw new IllegalStateException(
                            "Game Object Physics asset instantiation requires PhysicsService.");
                }
                generic.allocateFreshPhysicsShapeIds(physicsService);
                generic.preparePhysicsCandidate();
            }
            generic.setIdentityStableId(sourceToStable.get(data.sourceEntityId, -1));
            generic.overrideLayerIndex(destinationLayer);
            if (data.sourceEntityId == asset.rootSourceEntityId) {
                if (plan == null) generic.translate(rootWorldX - data.transform.x, rootWorldY - data.transform.y);
                generic.overrideZIndex(SortKey64.MAX_Z);
            }
            int parentStableId = data.parentSourceEntityId == -1
                    ? (plan == null ? -1 : plan.parentStableId()) : sourceToStable.get(data.parentSourceEntityId, -1);
            PropertySet properties = data.customProperties != null
                    ? remapProperties(data.customProperties, sourceToStable) : null;
            GameObjectAssetEntityInitializer initializer =
                    new GameObjectAssetEntityInitializer(
                            world, generic, data, parentStableId,
                            data.sourceEntityId == asset.rootSourceEntityId ? canonicalId : "",
                            properties);
            int slot = commands.size();
            commands.add(new CreateEntityCommand(
                    world, historyManager.historyIds(), initializer, entityId -> {
                        createdIds.set(slot, entityId);
                        sourceToCreated.put(data.sourceEntityId, entityId);
                        if (onCreatedEntity != null) onCreatedEntity.accept(entityId);
                    }));
        }
        for (GameObjectAsset.GameObjectJointData data : asset.joints) {
            GenericEntityInitializer generic = jointMapper.toInitializer(world, data);
            generic.setIdentityStableId(identityRegistry.allocateStableId());
            int slot = commands.size();
            commands.add(new CreateEntityCommand(world, historyManager.historyIds(), generic, entityId -> {
                createdIds.set(slot, entityId);
                identityRegistry.indexEntityImmediately(entityId);
                jointToCreated.put(data.jointLocalId, entityId);
                if (onCreatedEntity != null) onCreatedEntity.accept(entityId);
            }));
        }
        if (placement != null || !asset.joints.isEmpty()) {
            commands.add(new RemapAssetJointsCommand(asset.joints, asset.rootSourceEntityId,
                    sourceToCreated, jointToCreated));
        }
        var order = ReorderLogicalLayerCommand.normalizeAfterCreation(
                world, historyManager.historyIds(), destinationLayer,
                new LayerLogicalOrderService(world),
                () -> currentCreatedEntityIds(sourceToCreated));
        if (placement != null) {
            // Keep the original incarnations detached until every inverse succeeds. Link only after
            // all body and joint identities exist, including on Redo after Artemis recycled the slots.
            var result = new EntityGraphInstantiationResult(createdIds, sourceToCreated);
            var prepared = new PreparedCreation(new CompositeCommand("Create hierarchy", commands), commands,
                    result, null);
            var graph = new GraphCreation(placement, 0, createdIds.size, () -> prepared, created -> {
                if (created.sourceToCreated().size != asset.entities.size || jointToCreated.size != asset.joints.size) {
                    throw new IllegalStateException("Incomplete instance.");
                }
            });
            var nodes = new AtomicCommand("Create hierarchy", graph.steps(), graph);
            var creation = new CompositeCommand("Instantiate Game Object", List.of(nodes, order));
            if (plan != null) {
                plan.execute(creation, commands);
            } else {
                historyManager.execute(historyManager.requiresLegacyCreation(activeLights(asset))
                        ? historyManager.withLegacySwitch(creation) : creation);
            }
            return result;
        }
        commands.add(order);
        if (rootSelection != null) {
            commands.add(new Command() {
                @Override
                public String label() {
                    return "Select Game Object Root";
                }

                @Override
                public void redo() {
                    rootSelection.accept(sourceToCreated.get(asset.rootSourceEntityId, -1));
                }

                @Override
                public void undo() {
                    rootSelection.accept(-1);
                }
            });
        }
        var creation = new CompositeCommand("Instantiate Game Object", commands);
        if (plan == null) historyManager.execute(creation);
        else plan.execute(creation, commands);
        return new EntityGraphInstantiationResult(createdIds, sourceToCreated);
    }

    private static boolean containsAuthoredPhysics(GameObjectAsset asset) {
        if (!asset.joints.isEmpty()) return true;
        for (GameObjectAsset.GameObjectEntityData entity : asset.entities) {
            if (entity.physicsBody != null || !entity.physicsShapes.isEmpty()) return true;
        }
        return false;
    }

    /**
     * Runs after all hierarchy Bodies and standalone joint entities have been created.
     */
    private final class RemapAssetJointsCommand implements Command {
        private final Array<GameObjectAsset.GameObjectJointData> joints;
        private final int rootLocalEntityId;
        private final IntIntMap entityMap;
        private final IntIntMap jointMap;

        private RemapAssetJointsCommand(Array<GameObjectAsset.GameObjectJointData> joints, int rootLocalEntityId,
                                        IntIntMap entityMap, IntIntMap jointMap) {
            this.joints = joints;
            this.rootLocalEntityId = rootLocalEntityId;
            this.entityMap = entityMap;
            this.jointMap = jointMap;
        }

        @Override
        public String label() {
            return "Remap Game Object Joints";
        }

        @Override
        public void redo() {
            ComponentMapper<PhysicsJointComponent> bases = world.getMapper(PhysicsJointComponent.class);
            ComponentMapper<PhysicsGearJointComponent> gears = world.getMapper(PhysicsGearJointComponent.class);
            for (GameObjectAsset.GameObjectJointData source : joints) {
                int target = requiredMapping(jointMap, source.jointLocalId, "joint");
                PhysicsJointComponent base = bases.getSafe(target, null);
                if (base == null) throw new IllegalStateException("Created Game Object joint lost its base component.");
                base.aEid = requiredMapping(entityMap, source.bodyALocalEntityId, "Body A");
                base.bEid = requiredMapping(entityMap, source.bodyBLocalEntityId, "Body B");
                if (source.type == PhysicsJointComponent.TYPE_GEAR) {
                    PhysicsGearJointComponent gear = gears.getSafe(target, null);
                    if (gear == null)
                        throw new IllegalStateException("Created Game Object Gear joint lost its typed component.");
                    gear.joint1Eid = requiredMapping(jointMap, source.gear.jointALocalId, "Gear source");
                    gear.joint2Eid = requiredMapping(jointMap, source.gear.jointBLocalId, "Gear source");
                }
                if (source.type == PhysicsJointComponent.TYPE_PULLEY) {
                    PhysicsPulleyJointComponent pulley = world.getMapper(PhysicsPulleyJointComponent.class)
                            .getSafe(target, null);
                    if (pulley == null)
                        throw new IllegalStateException("Created Game Object Pulley joint lost its typed component.");
                    TransformComponent root = world.getMapper(TransformComponent.class).get(
                            requiredMapping(entityMap, rootLocalEntityId, "root"));
                    float ppm = pixelsPerMeter();
                    float[] a = rootLocalMetersToWorldMeters(root,
                            source.pulley.groundAnchorALocalX, source.pulley.groundAnchorALocalY, ppm);
                    float[] b = rootLocalMetersToWorldMeters(root,
                            source.pulley.groundAnchorBLocalX, source.pulley.groundAnchorBLocalY, ppm);
                    pulley.groundAx = a[0];
                    pulley.groundAy = a[1];
                    pulley.groundBx = b[0];
                    pulley.groundBy = b[1];
                }
                DirtyTrackerSystem dirty = world.getSystem(DirtyTrackerSystem.class);
                if (dirty != null) dirty.joint(target, JointDirtyBits.ALL);
            }
        }

        @Override
        public void undo() {
        }
    }

    private static int requiredMapping(IntIntMap map, int key, String label) {
        if (!map.containsKey(key)) throw new IllegalStateException("Missing Game Object " + label + " mapping.");
        return map.get(key, -1);
    }

    private static float[] rootLocalMetersToWorldMeters(TransformComponent root,
                                                        float localX, float localY, float ppm) {
        float cos = com.badlogic.gdx.math.MathUtils.cos(root.rotationRad);
        float sin = com.badlogic.gdx.math.MathUtils.sin(root.rotationRad);
        float frameX = root.x + root.originX - cos * root.scaleX * root.originX
                + sin * root.scaleY * root.originY;
        float frameY = root.y + root.originY - sin * root.scaleX * root.originX
                - cos * root.scaleY * root.originY;
        float localWuX = localX * ppm;
        float localWuY = localY * ppm;
        return new float[]{(frameX + cos * root.scaleX * localWuX - sin * root.scaleY * localWuY) / ppm,
                (frameY + sin * root.scaleX * localWuX + cos * root.scaleY * localWuY) / ppm};
    }

    /**
     * Produces a flat diagnostic graph. Scene publication uses {@link #instantiateGameObject}.
     */
    public EntityGraph loadGameObject(FileHandle file) {
        GameObjectAsset asset = loader.load(file);
        List<EntityGraphEntry> entries = new ArrayList<>(asset.entities.size);
        for (GameObjectAsset.GameObjectEntityData data : asset.entities) {
            entries.add(mapper.toGraphEntry(world, data));
        }
        return new EntityGraph(entries);
    }

    private GameObjectAsset createAsset(EntityGraph graph, int limit) {
        IntMap<Integer> stableToSource = new IntMap<>();
        IntMap<Integer> sourceToAsset = new IntMap<>();
        int nextAssetId = 1;
        for (EntityGraphEntry entry : graph.entries()) {
            int entityId = entry.sourceEntityId();
            grouping.requireSupported(entityId);
            PixscapeIdentityComponent identity = world.getMapper(PixscapeIdentityComponent.class)
                    .getSafe(entityId, null);
            if (identity == null || identity.stableId <= 0) {
                throw new IllegalArgumentException("Game Object asset entity " + entityId
                        + " requires a positive scene stable ID for capture remapping.");
            }
            if (stableToSource.containsKey(identity.stableId)) {
                throw new IllegalArgumentException("Game Object capture contains duplicate stableId "
                        + identity.stableId + ".");
            }
            stableToSource.put(identity.stableId, nextAssetId);
            sourceToAsset.put(entityId, nextAssetId);
            nextAssetId++;
        }
        IntArray capturedJoints = grouping.requireInternalJointClosure(sourceToAsset);
        GameObjectInspection.limit(capturedJoints.size <= limit - sourceToAsset.size);

        GameObjectAsset asset = new GameObjectAsset();
        for (EntityGraphEntry entry : graph.entries()) {
            int entityId = entry.sourceEntityId();
            GameObjectAsset.GameObjectEntityData data =
                    mapper.fromGraphEntry(world, entry, stableToSource);
            data.sourceEntityId = sourceToAsset.get(entityId);
            GameObjectMemberComponent member = world.getMapper(GameObjectMemberComponent.class)
                    .getSafe(entityId, null);
            if (member == null) {
                data.parentSourceEntityId = -1;
                if (!world.getMapper(GameObjectComponent.class).has(entityId)) {
                    throw new IllegalArgumentException("Top-level asset entity " + entityId
                            + " must be a real Game Object root.");
                }
                if (asset.rootSourceEntityId != -1) {
                    throw new IllegalArgumentException("Game Object capture has more than one "
                            + "top-level root.");
                }
                asset.rootSourceEntityId = data.sourceEntityId;
            } else {
                if (!stableToSource.containsKey(member.parentStableId)) {
                    throw new IllegalArgumentException("Game Object asset entity " + entityId
                            + " references parent stableId " + member.parentStableId
                            + " outside the captured hierarchy.");
                }
                data.parentSourceEntityId = stableToSource.get(member.parentStableId);
            }
            asset.entities.add(data);
        }
        appendCapturedJoints(asset, sourceToAsset, capturedJoints);
        normalizeAssetRootPosition(asset);
        loader.validate(asset, null);
        return asset;
    }

    private SelectionClassification unavailable(
            IntArray effectiveSelection, String reason, String actionLabel) {
        return new SelectionClassification(SelectionMode.UNAVAILABLE, effectiveSelection, reason, actionLabel);
    }

    private void requireRoot(int root) {
        grouping.requireConvertibleTopLevel(root);
        if (!world.getMapper(GameObjectComponent.class).has(root)) {
            throw new IllegalArgumentException("Select a Game Object root to save as an asset.");
        }
        if (world.getMapper(GameObjectMemberComponent.class).has(root)) {
            throw new IllegalArgumentException("Nested Game Objects cannot be saved as standalone assets.");
        }
    }

    private void prepareExistingGameObjectSave(int root) {
        requireRoot(root);
        IntArray hierarchy = grouping.collectConversionHierarchy(IntArray.with(root));
        grouping.requireInternalJointClosure(GameObjectGrouping.toLocalIds(hierarchy));
        grouping.requireConvertiblePhysicsHierarchy(hierarchy);
    }

    private GameObjectAsset createConversionAsset(GameObjectGrouping.ConversionPlan plan) {
        IntArray hierarchy = plan.hierarchy();
        IntMap<Integer> stableToSource = new IntMap<>();
        IntMap<Integer> entityToSource = new IntMap<>();
        int nextSource = 2;
        for (int i = 0; i < hierarchy.size; i++) {
            int entityId = hierarchy.get(i);
            PixscapeIdentityComponent identity = world.getMapper(PixscapeIdentityComponent.class)
                    .getSafe(entityId, null);
            if (identity == null || identity.stableId <= 0 || stableToSource.containsKey(identity.stableId)) {
                throw new IllegalArgumentException("Game Object conversion has malformed identity data.");
            }
            stableToSource.put(identity.stableId, nextSource);
            entityToSource.put(entityId, nextSource++);
        }

        GameObjectAsset asset = new GameObjectAsset();
        asset.rootSourceEntityId = 1;
        asset.entities.add(newRootAssetData(plan));
        ComponentMapper<GameObjectMemberComponent> members = world.getMapper(GameObjectMemberComponent.class);
        for (int i = 0; i < hierarchy.size; i++) {
            int entityId = hierarchy.get(i);
            GenericEntityInitializer initializer = new GenericEntityInitializer(world);
            initializer.syncFrom(entityId);
            GameObjectAsset.GameObjectEntityData data = mapper.fromGraphEntry(
                    world, new EntityGraphEntry(entityId, initializer), stableToSource);
            data.sourceEntityId = entityToSource.get(entityId);
            GameObjectMemberComponent member = members.getSafe(entityId, null);
            if (member == null) {
                data.parentSourceEntityId = 1;
                applyLocalTransform(data.transform, plan, world.getMapper(TransformComponent.class).get(entityId),
                        world.getMapper(GameObjectComponent.class).has(entityId));
                data.entityIndex.zIndex = localZ(plan.selectedTopToBottom(), entityId);
            } else {
                Integer parentSource = stableToSource.get(member.parentStableId);
                if (parentSource == null) {
                    throw new IllegalArgumentException("Game Object hierarchy has a parent outside conversion.");
                }
                data.parentSourceEntityId = parentSource;
            }
            asset.entities.add(data);
        }
        appendCapturedJoints(asset, entityToSource, plan.joints());
        normalizeAssetRootPosition(asset);
        loader.validate(asset, null);
        return asset;
    }

    private static GameObjectAsset.GameObjectEntityData newRootAssetData(GameObjectGrouping.ConversionPlan plan) {
        GameObjectAsset.GameObjectEntityData root = new GameObjectAsset.GameObjectEntityData();
        root.sourceEntityId = 1;
        root.parentSourceEntityId = -1;
        root.gameObject = new GameObjectAsset.GameObjectData();
        root.transform = new GameObjectAsset.TransformData();
        root.transform.x = plan.rootX();
        root.transform.y = plan.rootY();
        root.transform.originX = plan.rootOriginX();
        root.transform.originY = plan.rootOriginY();
        root.transform.scaleX = 1f;
        root.transform.scaleY = 1f;
        root.entityIndex = new GameObjectAsset.EntityIndexData();
        root.entityIndex.zIndex = 0;
        root.meta = new GameObjectAsset.MetaData();
        root.meta.kind = EntityKind.GAME_OBJECT.name();
        root.identity = new GameObjectAsset.IdentityData();
        root.identity.name = "Game Object";
        return root;
    }

    private static void applyLocalTransform(GameObjectAsset.TransformData target, GameObjectGrouping.ConversionPlan plan,
                                            TransformComponent worldTransform, boolean childIsRoot) {
        TransformComponent root = new TransformComponent();
        root.x = plan.rootX();
        root.y = plan.rootY();
        root.originX = plan.rootOriginX();
        root.originY = plan.rootOriginY();
        root.scaleX = root.scaleY = 1f;
        root.refreshCaches();
        TransformComponent local = GameObjectTransformMath.worldToLocal(
                root, worldTransform, childIsRoot, new TransformComponent());
        target.x = local.x;
        target.y = local.y;
        target.rotationRad = local.rotationRad;
        target.scaleX = local.scaleX;
        target.scaleY = local.scaleY;
        target.originX = local.originX;
        target.originY = local.originY;
    }

    private static int localZ(IntArray topToBottom, int entityId) {
        for (int i = 0; i < topToBottom.size; i++) {
            if (topToBottom.get(i) == entityId) return topToBottom.size - 1 - i;
        }
        throw new IllegalArgumentException("Converted hierarchy has an unknown top-level item.");
    }

    private static List<GameObjectAsset.GameObjectEntityData> topologicalOrder(
            GameObjectAsset asset) {
        IntMap<GameObjectAsset.GameObjectEntityData> byId = new IntMap<>();
        IntMap<IntArray> children = new IntMap<>();
        for (var data : asset.entities) {
            byId.put(data.sourceEntityId, data);
            IntArray siblings = children.get(data.parentSourceEntityId);
            if (siblings == null) {
                siblings = new IntArray();
                children.put(data.parentSourceEntityId, siblings);
            }
            siblings.add(data.sourceEntityId);
        }
        List<GameObjectAsset.GameObjectEntityData> ordered = new ArrayList<>(asset.entities.size);
        IntArray pending = IntArray.with(asset.rootSourceEntityId);
        while (!pending.isEmpty()) {
            int id = pending.pop();
            if (ordered.size() >= asset.entities.size || !byId.containsKey(id)) {
                throw new IllegalArgumentException("Invalid Game Object hierarchy.");
            }
            ordered.add(byId.get(id));
            var descendants = children.get(id);
            if (descendants == null) continue;
            // Stack order preserves the asset's original depth-first sibling order.
            for (int i = descendants.size - 1; i >= 0; i--) pending.add(descendants.get(i));
        }
        if (ordered.size() != asset.entities.size) {
            throw new IllegalArgumentException("Disconnected Game Object hierarchy.");
        }
        return ordered;
    }

    private static PropertySet remapProperties(
            PropertySet source, IntIntMap sourceToStable) {
        return PropertyReferenceMapper.remap(source,
                sourceId -> sourceId == -1 ? -1 : sourceToStable.get(sourceId, -1));
    }

    private static IntArray currentCreatedEntityIds(IntIntMap sourceToCreated) {
        IntArray result = new IntArray(false, sourceToCreated.size);
        for (IntIntMap.Entry entry : sourceToCreated) result.add(entry.value);
        return result;
    }

    private void appendCapturedJoints(GameObjectAsset asset, IntMap<Integer> entityToLocal,
                                      IntArray jointEntities) {
        var localIds = toIntIntMap(entityToLocal);
        IntIntMap jointToLocal = new IntIntMap(jointEntities.size);
        for (int i = 0; i < jointEntities.size; i++) jointToLocal.put(jointEntities.get(i), i + 1);
        for (int i = 0; i < jointEntities.size; i++) {
            GameObjectAsset.GameObjectJointData joint = jointMapper.fromScene(world, jointEntities.get(i), i + 1,
                    localIds, jointToLocal);
            localizePulleyGroundAnchors(asset, joint);
            asset.joints.add(joint);
        }
    }

    /**
     * Asset roots are authored at the origin; child transforms and joint anchors are local.
     */
    private static void normalizeAssetRootPosition(GameObjectAsset asset) {
        if (asset == null || asset.rootSourceEntityId <= 0) {
            throw new IllegalStateException("Game Object asset root is required.");
        }
        for (GameObjectAsset.GameObjectEntityData entity : asset.entities) {
            if (entity != null && entity.sourceEntityId == asset.rootSourceEntityId) {
                if (entity.transform == null) {
                    throw new IllegalStateException("Game Object asset root transform is required.");
                }
                entity.transform.x = 0f;
                entity.transform.y = 0f;
                if (entity.entityIndex != null) entity.entityIndex.zIndex = 0;
                return;
            }
        }
        throw new IllegalStateException("Game Object asset root is missing.");
    }

    /**
     * Converts current Scene world-meter pulley anchors to the asset root's local meter frame.
     */
    private void localizePulleyGroundAnchors(GameObjectAsset asset, GameObjectAsset.GameObjectJointData joint) {
        if (joint.type != PhysicsJointComponent.TYPE_PULLEY || joint.pulley == null) return;
        GameObjectAsset.GameObjectEntityData root = null;
        for (GameObjectAsset.GameObjectEntityData entity : asset.entities) {
            if (entity.sourceEntityId == asset.rootSourceEntityId) {
                root = entity;
                break;
            }
        }
        if (root == null || root.transform == null) {
            throw new IllegalStateException("Game Object Pulley capture requires the asset root transform.");
        }
        float ppm = pixelsPerMeter();
        float[] a = worldMetersToRootLocalMeters(root.transform,
                joint.pulley.groundAnchorALocalX, joint.pulley.groundAnchorALocalY, ppm);
        float[] b = worldMetersToRootLocalMeters(root.transform,
                joint.pulley.groundAnchorBLocalX, joint.pulley.groundAnchorBLocalY, ppm);
        joint.pulley.groundAnchorALocalX = a[0];
        joint.pulley.groundAnchorALocalY = a[1];
        joint.pulley.groundAnchorBLocalX = b[0];
        joint.pulley.groundAnchorBLocalY = b[1];
    }

    private float pixelsPerMeter() {
        if (physicsService == null) throw new IllegalStateException(
                "Game Object Pulley capture requires PhysicsService.");
        float ppm = 1f / physicsService.pxToM(1f);
        if (Float.isNaN(ppm) || Float.isInfinite(ppm) || ppm <= 0f) {
            throw new IllegalStateException("Current scene pixelsPerMeter must be finite and positive.");
        }
        return ppm;
    }

    private static float[] worldMetersToRootLocalMeters(GameObjectAsset.TransformData root,
                                                        float worldX, float worldY, float ppm) {
        float cos = com.badlogic.gdx.math.MathUtils.cos(root.rotationRad);
        float sin = com.badlogic.gdx.math.MathUtils.sin(root.rotationRad);
        float frameX = root.x + root.originX - cos * root.scaleX * root.originX
                + sin * root.scaleY * root.originY;
        float frameY = root.y + root.originY - sin * root.scaleX * root.originX
                - cos * root.scaleY * root.originY;
        float dx = worldX * ppm - frameX;
        float dy = worldY * ppm - frameY;
        float determinant = root.scaleX * root.scaleY;
        return new float[]{(cos * root.scaleY * dx + sin * root.scaleY * dy) / determinant / ppm,
                (-sin * root.scaleX * dx + cos * root.scaleX * dy) / determinant / ppm};
    }

    private static IntIntMap toIntIntMap(IntMap<Integer> values) {
        IntIntMap result = new IntIntMap(values.size);
        for (IntMap.Entry<Integer> entry : values) result.put(entry.key, entry.value);
        return result;
    }

}
