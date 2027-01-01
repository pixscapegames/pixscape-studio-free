package games.pixscape.studio.ops;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import com.badlogic.gdx.graphics.g2d.TextureRegion;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.helper.RuntimeFs;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.studio.service.physics.PhysicsShapePropertyService;
import games.pixscape.runtime.render.BlendMode;
import games.pixscape.runtime.render.InternalTextures;
import games.pixscape.runtime.service.*;
import games.pixscape.runtime.tiled.TiledProjection;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetDisplayInfo;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.helper.AssetHelper;
import games.pixscape.studio.helper.RenderRebindHelper;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.*;
import games.pixscape.studio.history.initializer.AbstractCommonInitializer;
import games.pixscape.studio.history.initializer.GameObjectRootInitializer;
import games.pixscape.studio.history.initializer.GenericEntityInitializer;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.GpuSnapshotManager;
import games.pixscape.studio.service.EntityPlacementService;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService.Destination;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService.PreparedCreation;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.service.SelectionService;
import games.pixscape.studio.service.StandaloneTextureCache;
import games.pixscape.studio.service.asset.PlacementSource;
import games.pixscape.studio.service.atlas.AtlasStudioService;
import games.pixscape.studio.service.physics.PhysicsPolygonAuthoringService;
import games.pixscape.studio.service.physics.PhysicsSelectionService;
import games.pixscape.studio.service.physics.PolygonDrawSession;
import games.pixscape.studio.service.physics.ResolvedPhysicsPose;
import games.pixscape.studio.service.spatial.*;
import games.pixscape.studio.ui.main.WorldCanvas;

import games.pixscape.studio.service.spatial.SpatialActorAdmission;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

public class EditorOpsImpl implements EditorOps {
    private final WorldCanvas canvas;
    private final World world;
    private final SceneEditorContext editingContext;
    private final HistoryManager historyManager;
    private final HistoryIdRegistry historyIds;
    private final ZOrderRuntimeService zOrderRuntimeService;
    private final SelectionService selectionService;
    private final AtlasStudioService atlasStudioService;
    private final PhysicsService physicsService;
    private final PhysicsSelectionService physicsSelectionService;
    private final SpatialBlockSelectionService spatialBlockSelectionService;
    private final SpatialTileSelectionService spatialTileSelectionService;
    private final PhysicsPolygonAuthoringService polygonAuthoringService;
    private final PolygonDrawSession polygonDrawSession;
    private final IdentityRegistry identityRegistry;
    private SceneService sceneService;
    private final GpuSnapshotManager snapshotManager;
    private final String defaultShaderName;
    private AtlasInputsChangedListener atlasInputsChangedListener;
    private final Vector2 tmpLocal = new Vector2();

    public EditorOpsImpl(
            WorldCanvas canvas,
            IdentityRegistry identityRegistry
    ) {
        this.canvas = canvas;
        this.world = canvas.getEcsWorld();
        this.editingContext = canvas.getSceneEditorContext();
        this.historyManager = canvas.getHistoryManager();
        this.historyIds = canvas.getHistoryManager().historyIds();
        this.zOrderRuntimeService = canvas.getZOrderService();
        this.selectionService = canvas.getSelectionService();
        this.physicsSelectionService = canvas.getPhysicsSelectionService();
        this.spatialBlockSelectionService = canvas.getSpatialBlockSelectionService();
        this.spatialTileSelectionService = canvas.getSpatialTileSelectionService();
        if (identityRegistry == null) {
            throw new IllegalArgumentException("identityRegistry must not be null.");
        }
        this.identityRegistry = identityRegistry;
        this.atlasStudioService = canvas.getAtlasService();
        this.physicsService = canvas.getPhysicsService();
        this.polygonAuthoringService = new PhysicsPolygonAuthoringService(world);
        this.polygonDrawSession = canvas.getPolygonDrawSession();
        this.snapshotManager = canvas.getGpuSnapshotManager();
        this.defaultShaderName = canvas.getDefaultShaderName();
    }

    public void setSceneService(SceneService sceneService) {
        this.sceneService = sceneService;
    }

    @Override
    public int createSpriteFromAtlas(String atlasTag, String regionPath, float worldX, float worldY) {
        return createSpriteFromAtlas(atlasTag, regionPath, worldX, worldY, null);
    }

    @Override
    public int createSpriteFromAtlas(String atlasTag, String regionPath, float worldX, float worldY, String metaName) {
        if (regionPath == null || regionPath.isEmpty()) {
            return -1;
        }

        String resolvedTag = resolveSceneAtlasTag(atlasTag);
        if (resolvedTag == null || resolvedTag.isEmpty()) {
            return -1;
        }

        TextureAtlas atlas = atlasStudioService.getAtlas(resolvedTag);
        if (atlas == null) {
            return -1;
        }

        TextureRegion region = atlas.findRegion(regionPath);
        if (region == null) {
            return -1;
        }

        int activeLayerIndex = selectionService.getActiveLayerIndex();
        int pixW = region.getRegionWidth();
        int pixH = region.getRegionHeight();

        float originX = pixW * 0.5f;
        float originY = pixH * 0.5f;

        int shaderIdx = ShaderRegistry.indexOf(defaultShaderName);
        int textureHandle = TextureRegistry.handleOf(region.getTexture());
        ensureHandleBoundToTextureArray(textureHandle);
        int blend = BlendMode.ALPHA.id;

        int assetId = AssetHelper.extractAssetIdFromRegionName(regionPath);
        if (assetId < 0)
            throw new IllegalStateException("Cannot resolve assetId for region: " + regionPath);
        AssetMeta assetMeta = sceneService != null ? sceneService.getAssetMeta(assetId) : null;
        String resolvedMetaName = AssetDisplayInfo.defaultEntityName(metaName, assetMeta, regionPath);

        GenericEntityInitializer init = new GenericEntityInitializer(world)
                .configureSprite(
                        assetId,
                        resolvedTag,
                        regionPath,
                        region.getU(), region.getV(), region.getU2(), region.getV2(),
                        pixW, pixH,
                        worldX, worldY,
                        originX, originY,
                        shaderIdx, blend, textureHandle,
                        resolvedMetaName,
                        activeLayerIndex
                );
        init.setIdentityStableId(allocateStableId());

        CreateEntityCommand cmd = new CreateEntityCommand(
                world,
                historyIds,
                init,
                createdEntityId -> {
                    rebindHistoryEntityRenderAssets(createdEntityId);
                    if (!init.hasCapturedZIndex()) {
                        zOrderRuntimeService.addOnTop(createdEntityId, activeLayerIndex);
                    }
                    selectionService.selectOnly(createdEntityId);
                }
        );

        historyManager.execute(cmd);
        return cmd.getCreatedEntityId();
    }

    @Override
    public int createStandaloneSprite(String relativePath, float worldX, float worldY) {
        return createStandaloneSprite(relativePath, worldX, worldY, null);
    }

    @Override
    public int createStandaloneSprite(String relativePath, float worldX, float worldY, String metaName) {
        return createStandaloneSprite(relativePath, worldX, worldY, metaName, -1);
    }

    @Override
    public int createStandaloneSpriteInGameObject(
            int parentEntityId, String relativePath, String metaName) {
        return createStandaloneSprite(relativePath, 0f, 0f, metaName, parentEntityId);
    }

    private int createStandaloneSprite(
            String relativePath, float worldX, float worldY,
            String metaName, int parentEntityId) {

        if (relativePath == null || relativePath.isEmpty()) {
            return -1;
        }

        // The atlas still needs the file even if the editor already has its texture.
        String fullRelPath = StudioFs.DIR_ORIG_IMAGES + "/" + relativePath;
        var project = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()).file().toPath();
        PlacementSource.image(project, project.resolve(fullRelPath));
        Texture tex = StandaloneTextureCache.get(relativePath);
        if (tex == null) {
            throw new IllegalStateException("Validated sprite has no texture");
        }

        int activeLayerIndex = selectionService.getActiveLayerIndex();
        int pixW = tex.getWidth();
        int pixH = tex.getHeight();

        float originX = pixW * 0.5f;
        float originY = pixH * 0.5f;

        int shaderIdx = ShaderRegistry.indexOf(defaultShaderName);
        int textureHandle = TextureRegistry.handleOf(tex);
        int blend = BlendMode.ALPHA.id;

        String sceneTag = getCurrentSceneTag();
        AssetMeta assetMeta = sceneService != null
                ? sceneService.findAssetMetaBySourceRelPath(fullRelPath, AssetType.IMAGE)
                : null;
        int assetId = assetMeta != null ? assetMeta.id() : -1;
        String resolvedMetaName = AssetDisplayInfo.defaultEntityName(metaName, assetMeta, relativePath);

        GenericEntityInitializer init = spriteInitializer()
                .configureStandaloneSprite(
                        assetId,
                        sceneTag,
                        pixW, pixH,
                        worldX, worldY,
                        originX, originY,
                        shaderIdx, blend, textureHandle,
                        resolvedMetaName,
                        activeLayerIndex
                );
        int createdEntityId = executePreparedCreation(
                init,
                activeLayerIndex,
                parentEntityId,
                this::rebindHistoryEntityRenderAssets);

        // --- Async atlas workflow ---
        if (sceneTag == null) return createdEntityId;
        boolean inputChanged = sceneService.ensureImageInAtlasInput(sceneTag, fullRelPath);
        boolean alreadyPacked = assetId > 0
                && atlasStudioService.resolveBinding(assetId, sceneTag) != null;
        boolean packAlreadyQueuedOrRunning = atlasStudioService.hasAsyncPackQueuedOrRunningFor(sceneTag);

        if (!packAlreadyQueuedOrRunning && (inputChanged || !alreadyPacked)) {
            atlasStudioService.requestAsyncPack(sceneTag);
        }

        return createdEntityId;
    }

    @Override
    public int createAnimationSprite(String animationsRelPath, float worldX, float worldY) {
        return createAnimationSprite(animationsRelPath, worldX, worldY, null);
    }

    @Override
    public int createAnimationSprite(String animationsRelPath,
                                     float worldX,
                                     float worldY,
                                     String metaName) {
        return createAnimationSprite(animationsRelPath, worldX, worldY, metaName, -1);
    }

    @Override
    public int createAnimationSpriteInGameObject(
            int parentEntityId, String animationsRelPath, String metaName) {
        return createAnimationSprite(animationsRelPath, 0f, 0f, metaName, parentEntityId);
    }

    private int createAnimationSprite(
            String animationsRelPath,
            float worldX,
            float worldY,
            String metaName,
            int parentEntityId) {

        if (animationsRelPath == null || animationsRelPath.isBlank()) {
            return -1;
        }

        String animationRelPath = StudioFs.DIR_ORIG_ANIMATIONS + "/" + animationsRelPath;
        AnimationAssetMeta animationMeta = sceneService != null
                ? sceneService.findAnimationAssetMetaBySourceRelPath(animationRelPath)
                : null;
        if (animationMeta == null || animationMeta.id() <= 0) {
            return -1;
        }
        var project = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()).file().toPath();
        int animationAssetId = animationMeta.id();
        var visualResolver = canvas.getAssetVisualResolver();
        int frameCount = animationMeta.frameCount;
        String resolvedMetaName = AssetDisplayInfo.defaultEntityName(
                metaName,
                animationMeta,
                animationRelPath
        );
        float fps = animationMeta.fps > 0f ? animationMeta.fps : 12f;

        int activeLayerIndex = selectionService.getActiveLayerIndex();

        int shaderIdx = ShaderRegistry.indexOf(defaultShaderName);
        int blend = BlendMode.ALPHA.id;

        String sceneTag = getCurrentSceneTag();
        AtlasAssetBinding animationBinding =
                animationAssetId > 0 && sceneTag != null && !sceneTag.isBlank()
                        ? atlasStudioService.resolveBinding(animationAssetId, sceneTag)
                        : null;
        String currentClip = games.pixscape.studio.service.asset.StudioAnimationAssets.initialClip(animationMeta);
        if (currentClip == null) {
            throw PlacementSource.invalid(animationRelPath, "The animation has no playable clip.", null);
        }
        boolean loop = true;

        GenericEntityInitializer init = spriteInitializer();
        var creationClip = animationMeta.clips.get(currentClip);
        if (creationClip == null || creationClip.start < 0 || creationClip.end < 0 || creationClip.start >= frameCount
                || creationClip.end >= frameCount) {
            throw PlacementSource.invalid(animationRelPath, "The animation clip has an invalid frame range.", null);
        }
        String packedTag = animationBinding != null && animationBinding.regionCount() >= frameCount ? sceneTag : null;
        var visual = visualResolver.animationForPlacement(project, animationMeta, packedTag, creationClip.start);
        boolean alreadyPacked = visual.source() == games.pixscape.studio.service.asset.StudioAssetVisual.Source.ATLAS;
        if (alreadyPacked) {
            TextureAtlas.AtlasRegion firstPackedFrame = animationBinding.regionAt(creationClip.start);
            float originX = firstPackedFrame.originalWidth * 0.5f;
            float originY = firstPackedFrame.originalHeight * 0.5f;
            int textureHandle = TextureRegistry.handleOf(firstPackedFrame.getTexture());
            init.configureSprite(
                    animationAssetId,
                    sceneTag,
                    firstPackedFrame.name,
                    firstPackedFrame.getU(),
                    firstPackedFrame.getV(),
                    firstPackedFrame.getU2(),
                    firstPackedFrame.getV2(),
                    firstPackedFrame.getRegionWidth(),
                    firstPackedFrame.getRegionHeight(),
                    worldX, worldY,
                    originX, originY,
                    shaderIdx, blend, textureHandle,
                    resolvedMetaName,
                    activeLayerIndex
            );
            init.configureAnimationReference(games.pixscape.runtime.animation.AnimationGeometry.reference(
                    animationBinding.frameAt(creationClip.start), 0, 0,
                    creationClip.anchorX, creationClip.anchorY, creationClip.flipX));
        } else {
            Texture tex = visual.texture();
            int frameW = tex.getWidth();
            int frameH = tex.getHeight();
            float originX = frameW * 0.5f;
            float originY = frameH * 0.5f;
            int textureHandle = TextureRegistry.handleOf(tex);

            init.configureStandaloneSprite(
                    animationAssetId,
                    sceneTag,
                    frameW, frameH,
                    worldX, worldY,
                    originX, originY,
                    shaderIdx, blend, textureHandle,
                    resolvedMetaName,
                    activeLayerIndex
            );
            init.configureAnimationReference(games.pixscape.runtime.animation.AnimationGeometry.reference(
                    null, frameW, frameH, creationClip.anchorX, creationClip.anchorY, creationClip.flipX));
        }

        init.configureAnimation(animationAssetId, currentClip, fps, loop);
        int createdEntityId = executePreparedCreation(
                init,
                activeLayerIndex,
                parentEntityId,
                this::rebindHistoryEntityRenderAssets);

        // --- Async atlas workflow ---
        if (!alreadyPacked && sceneTag != null) {
            sceneService.ensureAnimationDirInAtlasInput(sceneTag, animationRelPath);
            atlasStudioService.requestAsyncPack(sceneTag);
        }

        return createdEntityId;
    }

    @Override
    public int createParticleEffect(String effectPath, float worldX, float worldY) {
        return createParticleEffect(effectPath, worldX, worldY, null);
    }

    @Override
    public int createParticleEffect(String effectPath, float worldX, float worldY, String metaName) {
        if (effectPath == null || effectPath.isEmpty()) return -1;

        final String sceneTag = getCurrentSceneTag();
        boolean changed = sceneTag != null && ensureParticleEffectImagesInAtlasInput(effectPath);
        if (changed && atlasInputsChangedListener != null) {
            atlasInputsChangedListener.onSceneAtlasInputsChanged(sceneTag);
        }

        int activeLayerIndex = selectionService.getActiveLayerIndex();
        String sourceRelPath = StudioFs.DIR_ORIG_EFFECTS + "/" + effectPath;
        AssetMeta assetMeta = sceneService != null
                ? sceneService.findAssetMetaBySourceRelPath(sourceRelPath, AssetType.PARTICLE)
                : null;
        String resolvedMetaName = AssetDisplayInfo.defaultEntityName(
                metaName,
                assetMeta,
                "Particle: " + effectPath
        );

        GenericEntityInitializer init = new GenericEntityInitializer(world)
                .configureParticleEmitter(effectPath, sceneTag, worldX, worldY, activeLayerIndex, resolvedMetaName);
        init.setIdentityStableId(allocateStableId());

        CreateEntityCommand cmd = new CreateEntityCommand(
                world,
                historyIds,
                init,
                createdEntityId -> {
                    rebindHistoryEntityRenderAssets(createdEntityId);
                    if (!init.hasCapturedZIndex()) {
                        zOrderRuntimeService.addOnTop(createdEntityId, activeLayerIndex);
                    }
                    selectionService.selectOnly(createdEntityId);
                }
        );

        historyManager.execute(cmd);

        canvas.requestParticleRuntimeAvailabilityRefresh();

        // --- Async atlas workflow ---
        if (changed) {
            atlasStudioService.requestAsyncPack(sceneTag);
        }

        return cmd.getCreatedEntityId();
    }


    @Override
    public void setAtlasInputsChangedListener(AtlasInputsChangedListener listener) {
        this.atlasInputsChangedListener = listener;
    }

    @Override
    public EntityPlacementService placement() {
        return canvas.getAlignService().placement();
    }

    @Override
    public void validateDuplicateAssets(EntityGraph graph) {
        canvas.validateClipboardAssets(graph);
    }

    @Override
    public PreparedCreation prepareDuplicate(EntityGraph graph, java.util.Map<Integer, Destination> destinations,
            float dx, float dy) {
        return canvas.getClipboardService().prepareDuplicate(graph, destinations, dx, dy);
    }

    @Override
    public void deleteEntities(IntArray entities) {
        if (entities == null || entities.isEmpty()) {
            return;
        }

        IntConsumer onRestoredEntity = restoredEntityId -> {
            rebindHistoryEntityRenderAssets(restoredEntityId);
        };
        Command command = DeleteEntitiesCommandFactory.create(
                world, historyIds, entities, onRestoredEntity);
        execute(command);
    }

    @Override
    public int createGameObject(float worldX, float worldY) {
        return createGameObject(worldX, worldY, -1);
    }

    @Override
    public int createGameObjectInGameObject(int parentEntityId) {
        return createGameObject(0f, 0f, parentEntityId);
    }

    private int createGameObject(float worldX, float worldY, int parentEntityId) {
        int activeLayerIndex = selectionService.getActiveLayerIndex();
        if (parentEntityId < 0) {
            var command = ConvertSelectionToGameObjectCommand.empty(world, historyIds,
                    selectionService, activeLayerIndex, worldX, worldY);
            historyManager.execute(command);
            return command.getCreatedEntityId();
        }
        GameObjectRootInitializer init = new GameObjectRootInitializer(world)
                .configure(worldX, worldY, activeLayerIndex);
        return executePreparedCreation(init, activeLayerIndex, parentEntityId, null);
    }

    // The initial drop already queues its input. Reconcile history navigation after
    // Artemis applies additions/deletions, even if the user never saves the scene.
    private GenericEntityInitializer spriteInitializer() {
        return new GenericEntityInitializer(world) {
            private boolean restoring;

            @Override
            public void syncFrom(int entityId) {
                super.syncFrom(entityId);
                restoring = true;
                editingContext.queueGraphVisuals();
            }

            @Override
            public void init(int entityId) {
                super.init(entityId);
                if (restoring) {
                    editingContext.queueGraphVisuals();
                }
            }
        };
    }

    private int executePreparedCreation(
            AbstractCommonInitializer initializer,
            int activeLayerIndex,
            int parentEntityId,
            Consumer<Integer> publishCreated) {
        if (!historyManager.prepareLightCreation(initializer.activeLightCount(),
                () -> executePreparedCreation(initializer, activeLayerIndex, parentEntityId, publishCreated)))
            return -1;
        initializer.setIdentityStableId(allocateStableId());
        Consumer<Integer> onCreated = createdEntityId -> {
            if (publishCreated != null) publishCreated.accept(createdEntityId);
            if (parentEntityId < 0 && !initializer.hasCapturedZIndex()) {
                zOrderRuntimeService.addOnTop(createdEntityId, activeLayerIndex);
            }
            selectionService.selectOnly(createdEntityId);
        };

        if (parentEntityId >= 0) {
            CreateGameObjectChildCommand command = new CreateGameObjectChildCommand(
                    world,
                    historyIds,
                    identityRegistry,
                    parentEntityId,
                    initializer,
                    onCreated);
            historyManager.execute(command);
            return command.getCreatedEntityId();
        }

        CreateEntityCommand command = new CreateEntityCommand(
                world, historyIds, initializer, onCreated);
        historyManager.execute(command);
        return command.getCreatedEntityId();
    }

    @Override
    public int addTiledMap(int layerEntityId, int mapWidth, int mapHeight,
                           TiledProjection projection, int tileWidth, int tileHeight, int chunkSize) {
        AddTiledMapCommand command = new AddTiledMapCommand(
                editingContext.layerService(), layerEntityId, mapWidth, mapHeight, projection,
                tileWidth, tileHeight, chunkSize,
                mapEntityId -> {
                    if (mapEntityId >= 0) {
                        selectionService.clearSelection();
                        selectionService.setTiledMapEditingTarget(
                                mapEntityId, SelectionService.SelectionSource.TREE);
                    } else {
                        selectionService.clearTiledMapEditingTarget();
                    }
                });
        historyManager.execute(command);
        return selectionService.getTiledMapEditingTargetEntityId();
    }

    @Override
    public void deleteTiledMap(int mapEntityId) {
        if (mapEntityId < 0 || !world.getMapper(TiledLayerComponent.class).has(mapEntityId)) return;
        int previousTarget = selectionService.getTiledMapEditingTargetEntityId();
        historyManager.execute(new DeleteTiledMapCommand(
                editingContext.layerService(), mapEntityId,
                restoredMapEntityId -> {
                    selectionService.clearSelection();
                    if (restoredMapEntityId >= 0 && previousTarget == mapEntityId) {
                        selectionService.setTiledMapEditingTarget(
                                restoredMapEntityId, SelectionService.SelectionSource.TREE);
                    } else if (previousTarget == mapEntityId) {
                        selectionService.clearTiledMapEditingTarget();
                    }
                }));
    }

    @Override
    public void applyTransform(IntArray entities,
                               Float x, Float y, Float dx, Float dy,
                               Float rotRad, Float scaleX, Float scaleY,
                               Float originX, Float originY) {
        if (entities == null || entities.isEmpty()) {
            return;
        }
        if (x == null && y == null && dx == null && dy == null &&
                rotRad == null && scaleX == null && scaleY == null &&
                originX == null && originY == null) {
            return;
        }

        ComponentMapper<TransformComponent> mT = world.getMapper(TransformComponent.class);

        GizmoTransformCommand cmd = new GizmoTransformCommand(world, historyIds, TransformOp.MOVE);

        for (int i = 0; i < entities.size; i++) {
            int entityId = entities.get(i);

            TransformComponent t = mT.getSafe(entityId, null);
            if (t == null) {
                continue;
            }

            GizmoTransformCommand.Snapshot before = GizmoTransformCommand.Snapshot.of(t);
            GizmoTransformCommand.Snapshot after = GizmoTransformCommand.Snapshot.of(t);
            boolean gameObject = world.getMapper(GameObjectComponent.class).has(entityId);
            if (gameObject && (originX != null || originY != null)) {
                throw new IllegalArgumentException("Game Object origin is managed by the editor.");
            }

            float baseX = (x != null) ? x : before.x;
            float baseY = (y != null) ? y : before.y;
            if (dx != null) baseX += dx;
            if (dy != null) baseY += dy;

            if (x != null || dx != null) after.x = baseX;
            if (y != null || dy != null) after.y = baseY;

            if (rotRad != null) after.rotRad = rotRad;
            if (gameObject && (scaleX != null || scaleY != null)) {
                float uniform = scaleX != null ? scaleX : scaleY;
                if (scaleX != null && scaleY != null
                        && Float.compare(scaleX, scaleY) != 0) {
                    throw new IllegalArgumentException(
                            "Game Object scale must be uniform.");
                }
                if (uniform <= 0f
                        || Float.isInfinite(uniform) || Float.isNaN(uniform)) {
                    throw new IllegalArgumentException(
                            "Game Object scale must be finite and positive.");
                }
                after.sx = uniform;
                after.sy = uniform;
            } else {
                if (scaleX != null) after.sx = scaleX;
                if (scaleY != null) after.sy = scaleY;
            }
            if (originX != null) after.ox = originX;
            if (originY != null) after.oy = originY;

            long historyId = historyIds.ensureForEntity(entityId);
            cmd.addEntry(historyId, before, after);
        }

        if (!cmd.isNoop()) {
            execute(cmd);
        }
    }

    @Override
    public int createPointLight(float worldX, float worldY) {
        return createPointLight(worldX, worldY, -1);
    }

    @Override
    public int createPointLightInGameObject(int parentEntityId) {
        return createPointLight(0f, 0f, parentEntityId);
    }

    private int createPointLight(float worldX, float worldY, int parentEntityId) {
        int activeLayerIndex = selectionService.getActiveLayerIndex();

        int shaderIdx = ShaderRegistry.indexOf(RuntimeFs.TEXTURE_ARRAY_POINTLIGHT);
        if (shaderIdx < 0) {
            Gdx.app.error("EditorOps", "Missing shader: " + RuntimeFs.TEXTURE_ARRAY_POINTLIGHT);
            return -1;
        }
        int textureHandle = InternalTextures.whiteHandle();

        int blend = BlendMode.ADDITIVE.id; // IMPORTANT: must match ONE,ONE

        // Light defaults (can be centralized)
        float radius = 200f;
        float intensity = 1f;
        float falloff = 1.5f;
        float r = 1f, g = 0.9f, b = 0.2f;

        GenericEntityInitializer init = new GenericEntityInitializer(world)
                .configurePointLightProcedural(
                        worldX, worldY,
                        shaderIdx, blend, textureHandle,
                        activeLayerIndex,
                        "Point light",
                        radius, intensity, falloff,
                        r, g, b
                );
        return executePreparedCreation(
                init,
                activeLayerIndex,
                parentEntityId,
                createdEntityId -> {
                    rebindHistoryEntityRenderAssets(createdEntityId);
                    applyDefaultUniforms(createdEntityId, RuntimeFs.TEXTURE_ARRAY_POINTLIGHT);
                });
    }

    @Override
    public int createConeLight(float worldX, float worldY) {
        return createConeLight(worldX, worldY, -1);
    }

    @Override
    public int createConeLightInGameObject(int parentEntityId) {
        return createConeLight(0f, 0f, parentEntityId);
    }

    private int createConeLight(float worldX, float worldY, int parentEntityId) {
        int activeLayerIndex = selectionService.getActiveLayerIndex();

        int shaderIdx = ShaderRegistry.indexOf(RuntimeFs.TEXTURE_ARRAY_CONELIGHT);
        if (shaderIdx < 0) {
            Gdx.app.error("EditorOps", "Missing shader: " + RuntimeFs.TEXTURE_ARRAY_CONELIGHT);
            return -1;
        }
        int textureHandle = InternalTextures.whiteHandle();

        int blend = BlendMode.ADDITIVE.id;

        float radius = 250f;
        float intensity = 1f;
        float angleDegrees = 60f;
        float softness = 0.1f;
        float falloff = 1.5f;
        float r = 1f, g = 0.9f, b = 0.2f;

        float rotationRad = 0f;

        GenericEntityInitializer init = new GenericEntityInitializer(world)
                .configureConeLightProcedural(
                        worldX, worldY,
                        rotationRad,
                        shaderIdx, blend, textureHandle,
                        activeLayerIndex,
                        "Cone light",
                        radius, intensity, angleDegrees, softness, falloff,
                        r, g, b
                );
        return executePreparedCreation(
                init,
                activeLayerIndex,
                parentEntityId,
                createdEntityId -> {
                    rebindHistoryEntityRenderAssets(createdEntityId);
                    applyDefaultUniforms(createdEntityId, RuntimeFs.TEXTURE_ARRAY_CONELIGHT);
                });
    }


    private void applyDefaultUniforms(int entityId, String shaderName) {
        ComponentMapper<ShaderParamsComponent> mapper =
                world.getMapper(ShaderParamsComponent.class);

        ShaderParamsComponent params =
                mapper.has(entityId) ? mapper.get(entityId) : mapper.create(entityId);

        Array<ShaderFloatParam> defaults = ShaderRegistry.getDefaultUniforms(shaderName);

        if (defaults == null) {
            Gdx.app.error("EditorOps", "No default uniforms found for shader: " + shaderName);
            return;
        }

        params.floats.clear();

        for (int i = 0; i < defaults.size; i++) {
            ShaderFloatParam uniform = defaults.get(i);

            if (uniform == null || uniform.name == null || uniform.name.length() == 0) {
                continue;
            }

            params.floats.add(new ShaderFloatParam(uniform.name, uniform.value));
        }
    }

    private int allocateStableId() {
        return identityRegistry.allocateStableId();
    }

    @Override
    public int createJoint(int type, int aEntityId, int bEntityId, float worldX, float worldY) {
        CreateJointCommand cmd = new CreateJointCommand(
                world,
                physicsService,
                historyIds,
                type,
                aEntityId,
                bEntityId,
                worldX,
                worldY
        );
        historyManager.execute(cmd);
        return cmd.getCreatedJointEntityId();
    }

    @Override
    public int createGearJoint(int joint1EntityId, int joint2EntityId) {
        CreateGearJointCommand command = new CreateGearJointCommand(
                world,
                physicsService,
                historyManager.historyIds(),
                joint1EntityId,
                joint2EntityId,
                1f
        );
        historyManager.execute(command);
        return command.getCreatedJointEntityId();
    }

    @Override
    public void deleteJoint(int jointEntityId) {
        if (jointEntityId < 0 || !physicsService.isJoint(jointEntityId)) {
            return;
        }
        historyManager.execute(new DeleteJointCommand(world, historyIds, jointEntityId));
    }

    @Override
    public void deleteFixture(int bodyEid, int physicsShapeId) {
        if (bodyEid < 0 || physicsShapeId <= 0) return;

        PhysicsShapesComponent fixtures = world.getMapper(PhysicsShapesComponent.class).getSafe(bodyEid, null);

        if (fixtures == null) {
            return;
        }

        historyManager.execute(new DeleteFixtureCommand(
                world,
                historyManager.historyIds(),
                physicsSelectionService,
                bodyEid,
                physicsShapeId
        ));
    }

    @Override
    public void addBoxFixture(int bodyEid, float worldX, float worldY) {
        if (bodyEid < 0) return;

        PhysicsShapeData fixture = PhysicsService.createDefaultShape(1);
        fixture.geometry.shapeType = PhysicsGeometryData.SHAPE_BOX;

        if (!placeFixtureAtWorld(world, bodyEid, worldX, worldY, fixture, tmpLocal,
                editingContext.sceneMeta().pixelsPerMeter)) return;

        historyManager.execute(new AddFixtureCommand(
                world,
                historyManager.historyIds(),
                physicsSelectionService,
                physicsService,
                bodyEid,
                fixture,
                -1
        ));
    }

    @Override
    public void addCircleFixture(int bodyEid, float worldX, float worldY) {
        if (bodyEid < 0) return;

        PhysicsShapeData fixture = PhysicsService.createDefaultShape(1);
        fixture.geometry.shapeType = PhysicsGeometryData.SHAPE_CIRCLE;
        fixture.geometry.radius = 0.5f;

        if (!placeFixtureAtWorld(world, bodyEid, worldX, worldY, fixture, tmpLocal,
                editingContext.sceneMeta().pixelsPerMeter)) return;

        historyManager.execute(new AddFixtureCommand(
                world,
                historyManager.historyIds(),
                physicsSelectionService,
                physicsService,
                bodyEid,
                fixture,
                -1
        ));
    }

    static boolean placeFixtureAtWorld(World world, int bodyEid,
                                       float worldX, float worldY, PhysicsShapeData fixture, Vector2 scratch,
                                       float ppm) {
        if (!new ResolvedPhysicsPose(world).resolvedWorldToLocal(bodyEid, worldX, worldY, scratch)) return false;
        try {
            fixture.geometry.offsetX = PhysicsShapePropertyService.meters(scratch.x, ppm);
            fixture.geometry.offsetY = PhysicsShapePropertyService.meters(scratch.y, ppm);
            return true;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    @Override
    public void beginAddPolygonFixture(int bodyEid, float worldX, float worldY) {
        if (bodyEid < 0) return;
        polygonDrawSession.beginCreate(bodyEid);
        polygonDrawSession.addPoint(worldX, worldY);
    }

    @Override
    public void beginEditPolygonFixture(int bodyEid, int physicsShapeId) {
        if (bodyEid < 0 || physicsShapeId <= 0L) return;

        PhysicsShapesComponent fixtures =
                world.getMapper(PhysicsShapesComponent.class).getSafe(bodyEid, null);
        if (fixtures == null) return;

        for (int i = 0, n = fixtures.shapes.size; i < n; i++) {
            PhysicsShapeData f = fixtures.shapes.get(i);
            if (f == null) continue;
            if (f.physicsShapeId != physicsShapeId) continue;
            PhysicsGeometryData geometry = f.geometry;
            if (geometry == null
                    || geometry.shapeType != PhysicsGeometryData.SHAPE_POLYGON) return;
            if (geometry.polygonVertices == null || geometry.polygonVertexCount < 3) return;

            polygonDrawSession.beginEdit(
                    bodyEid,
                    physicsShapeId,
                    geometry.polygonVertices,
                    geometry.polygonVertexCount
            );
            return;
        }
    }

    @Override
    public void addSpatialBlock(int layerEntityId, float worldX, float worldY) {
        if (layerEntityId < 0) return;

        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).getSafe(layerEntityId, null);
        if (tiled == null || tiled.data == null) return;

        SpatialBlockPlacementTarget target = SpatialBlockPlacementTarget.fromWorld(
                tiled.data,
                layerEntityId,
                worldX,
                worldY,
                null,
                true
        );
        addSpatialBlock(layerEntityId, target);
    }

    @Override
    public void addSpatialBlock(int layerEntityId, SpatialBlockPlacementTarget target) {
        if (layerEntityId < 0) return;

        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).getSafe(layerEntityId, null);
        if (tiled == null || tiled.data == null) return;

        if (target == null || !target.valid() || target.tiledLayerEntity() != layerEntityId) return;

        int targetGx = target.targetGx();
        int targetGy = target.targetGy();
        if (!tiled.data.isInside(targetGx, targetGy)) return;

        var range = SpatialTileSelectionService.normalize(tiled.data, targetGx, targetGy, targetGx, targetGy);
        AddSpatialBlockCommand command;
        try {
            var plan = SpatialVolumeService.prepareCreate(world, layerEntityId, range, null, null);
            command = new AddSpatialBlockCommand(world, historyManager.historyIds(), spatialBlockSelectionService,
                    layerEntityId, plan, null);
        } catch (IllegalArgumentException invalid) {
            return;
        }
        historyManager.execute(command);
    }

    @Override
    public void deleteSelectedSpatialBlock() {
        if (spatialBlockSelectionService == null || !spatialBlockSelectionService.hasSelectedBlock()) return;
        int layerEntityId = spatialBlockSelectionService.getEditingMapEntityId();
        int blockId = spatialBlockSelectionService.getSelectedBlockId();
        DeleteSpatialBlockCommand command = new DeleteSpatialBlockCommand(
                world,
                historyManager.historyIds(),
                spatialBlockSelectionService,
                layerEntityId,
                blockId
        );
        if (!command.isNoop()) {
            historyManager.execute(command);
        }
    }

    @Override
    public void createSpatialBlockFromSelectedTiles() {
        SpatialWallCreationService.executeSelectedRectangle(
                world, historyManager, spatialBlockSelectionService, spatialTileSelectionService);
    }

    @Override
    public void clearSpatialTileSelection() {
        if (spatialTileSelectionService != null) {
            spatialTileSelectionService.clear();
        }
    }

    @Override
    public void applyZIndex(IntArray entities, Integer set, Integer dz) {
        if (entities == null || entities.isEmpty()) {
            return;
        }
        if (set == null && dz == null) {
            return;
        }

        ComponentMapper<EntityIndexComponent> mEntityIndex = world.getMapper(EntityIndexComponent.class);

        ChangeZIndexCommand cmd = new ChangeZIndexCommand(world, historyIds);

        for (int i = 0; i < entities.size; i++) {
            int entityId = entities.get(i);

            EntityIndexComponent index = mEntityIndex.getSafe(entityId, null);
            if (index == null) {
                throw new IllegalStateException("Drawable entity missing EntityIndexComponent (applyZIndex): " + entityId);
            }
            int before = index.getZIndex();

            int after = (set != null) ? set : (before + dz);

            long historyId = historyIds.ensureForEntity(entityId);
            cmd.addEntry(historyId, before, after);
        }

        if (!cmd.isNoop()) {
            execute(cmd);
        }
    }

    @Override
    public void applyLayer(IntArray entities, int layerEntityId) {
        if (entities == null || entities.isEmpty()) {
            return;
        }

        ComponentMapper<LayerComponent> mLayerIndex = world.getMapper(LayerComponent.class);
        ComponentMapper<EntityIndexComponent> mEntityIndex = world.getMapper(EntityIndexComponent.class);

        ChangeLayerIndexCommand cmd = new ChangeLayerIndexCommand(world, historyIds);
        if (!mLayerIndex.has(layerEntityId)) {
            throw new IllegalStateException("Layer entity missing LayerComponent: " + layerEntityId);
        }
        int targetLayerIndex = mLayerIndex.get(layerEntityId).layerIndex;
        var children = games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations
                .collectCurrentChildrenByParentStableId(world, identityRegistry);
        for (int i = 0; i < entities.size; i++) {
            SpatialActorAdmission.requireMoveDestination(
                    world, entities.get(i), -1, targetLayerIndex, children, editingContext.layerService().documentType());
        }


        for (int i = 0; i < entities.size; i++) {
            int entityId = entities.get(i);
            if (world.getMapper(GameObjectMemberComponent.class).has(entityId)) {
                throw new IllegalArgumentException(
                        "Game Object members inherit Layer from their top-level root.");
            }
            if (!mEntityIndex.has(entityId)) {
                throw new IllegalStateException("Drawable entity missing EntityIndexComponent (applyLayer): " + entityId);
            }
            int beforeLayer = mEntityIndex.get(entityId).getLayerIndex();

            long historyId = historyIds.ensureForEntity(entityId);
            cmd.addEntry(historyId, beforeLayer, targetLayerIndex);
        }

        if (!cmd.isNoop()) {
            execute(cmd);
        }
    }

    private void ensureHandleBoundToTextureArray(int textureHandle) {
        String tag = getCurrentSceneTag();
        if (snapshotManager != null && tag != null) {
            boolean alreadyPublished = snapshotManager
                    .isHandlePublishedInCurrentBundle(tag, textureHandle);
            if (!alreadyPublished) {
                snapshotManager.markDirty(tag, "editor-handle-binding-required");
            }
        }
    }

    @Override
    public void rebindHistoryEntityRenderAssets(int entityId) {
        canvas.requestParticleRuntimeAvailabilityRefreshIfParticleEntity(editingContext, entityId);
        String sceneTag = getCurrentSceneTag();
        RenderRebindHelper.rebindHistoryEntityRenderAssets(
                canvas,
                sceneTag,
                canvas.getAssetVisualResolver(),
                entityId, world
        );
    }

    private String getCurrentSceneTag() {
        return editingContext.sceneIdentity();
    }

    private boolean ensureParticleEffectImagesInAtlasInput(String effectPath) {
        ProjectConfig cfg = ProjectConfig.getInstance();
        if (cfg == null || cfg.projectFileName == null || cfg.projectFileName.isBlank()) return false;

        String canonicalTag = getCurrentSceneTag();
        if (canonicalTag == null) return false;

        FileHandle projectDir = StudioFs.requireStudioProjectDir(cfg);
        FileHandle effectsRoot = projectDir.child(StudioFs.DIR_ORIG_EFFECTS);
        FileHandle effectFile = effectsRoot.child(effectPath);

        var effect = PlacementSource.effect(effectFile, StudioFs.DIR_ORIG_EFFECTS + "/" + effectPath);

        var images = PlacementSource.registeredParticleImages(sceneService.getAssetMetaDatabase(), effect);
        if (images.isEmpty()) return false;

        FileHandle imagesRoot = projectDir.child(StudioFs.DIR_ORIG_IMAGES);
        // Resolve and validate all required images before creating any atlas input.
        var sources = new java.util.ArrayList<FileHandle>();
        for (var entry : images.entrySet()) {
            String rawPath = entry.getKey();
            String name = StudioFs.fileNameFromPath(StudioFs.normalizePath(rawPath));
            String registered = entry.getValue();
            var source = registered == null ? imagesRoot.child(name) : projectDir.child(registered);
            // A sibling may supply a new image, never repair or shadow a registered one.
            if (registered == null && java.nio.file.Files.notExists(source.file().toPath())) {
                source = StudioFs.particleImageSource(effectFile, imagesRoot, rawPath);
            }
            PlacementSource.image(projectDir.file().toPath(), source.file().toPath());
            sources.add(source);
        }
        FileHandle atlasInputDir = projectDir.child(StudioFs.DIR_ATLASES)
                .child(StudioFs.DIR_INPUT)
                .child(canonicalTag);
        imagesRoot.mkdirs();
        atlasInputDir.mkdirs();

        boolean changed = false;
        boolean loggedCopyChange = false;

        FileHandle atlasesRoot = projectDir.child(StudioFs.DIR_ATLASES);
        FileHandle atlasOutput = atlasesRoot.child(StudioFs.withExt(canonicalTag, StudioFs.EXT_ATLAS));
        if (!atlasOutput.exists()) {
            changed = true;
            Gdx.app.log("EditorOps",
                    "ensureParticleEffectImagesInAtlasInput: changed=true (missing atlas output "
                            + atlasOutput.path() + ")");
        }
        for (FileHandle source : sources) {
            String fileName = source.name();
            FileHandle destImage = imagesRoot.child(fileName);
            if (!source.equals(destImage) && !destImage.exists()) {
                source.copyTo(destImage);
                if (!loggedCopyChange) {
                    Gdx.app.log("EditorOps",
                            "ensureParticleEffectImagesInAtlasInput: changed=true (copied images)");
                    loggedCopyChange = true;
                }
                changed = true;
            }

            FileHandle destInput = atlasInputDir.child(fileName);
            if (!destInput.exists()) {
                destImage.copyTo(destInput);
                if (!loggedCopyChange) {
                    Gdx.app.log("EditorOps",
                            "ensureParticleEffectImagesInAtlasInput: changed=true (copied images)");
                    loggedCopyChange = true;
                }
                changed = true;
            }
        }

        return changed;
    }

    private String resolveSceneAtlasTag(String requestedTag) {
        return getCurrentSceneTag();
    }

    private void execute(Command cmd) {
        if (historyManager != null) {
            historyManager.execute(cmd);
        } else {
            cmd.redo();
        }
    }

}
