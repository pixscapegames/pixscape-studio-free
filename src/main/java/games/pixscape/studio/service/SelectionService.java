package games.pixscape.studio.service;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.event.EventFlow;

public final class SelectionService {

    public enum SelectionSource {
        VIEWPORT,
        TREE,
        PROGRAMMATIC
    }

    private final World world;
    private final ComponentMapper<LayerComponent> mLayer;
    private final ComponentMapper<EntityIndexComponent> mEntityIndex;
    private final ComponentMapper<VisibilityComponent> mVis;
    private final ComponentMapper<TransformComponent> mTransform;
    private final ComponentMapper<DimensionsComponent> mDimensions;
    private final ComponentMapper<OrientedBoundsComponent> mBounds;
    private final ComponentMapper<TextureRegionComponent> mTextureRegion;
    private final ComponentMapper<RenderMaterialComponent> mRenderMaterial;
    private final ComponentMapper<RenderRepeatComponent> mRenderRepeat;
    private final ComponentMapper<PointLightComponent> mPointLight;
    private final ComponentMapper<ConeLightComponent> mConeLight;
    private final ComponentMapper<ParticleEmitterComponent> mParticle;
    private final ComponentMapper<TiledLayerComponent> mTiledLayer;

    // ✅ Joint base only (no type mapper here)
    private final ComponentMapper<PhysicsJointComponent> mJointBase;

    private final LayerService layerService;
    private final StudioEditingModeService studioEditingModeService;

    private final IntSet selection = new IntSet();
    private int firstSelectedEntityId = -1;
    private int inspectedFootprintOwner = -1;
    private int inspectedFootprintStableId = -1;
    private EntityEditMode entityEditMode = EntityEditMode.TRANSFORM;
    private int quadEditEntityId = -1;

    private int activeLayerEntityId = 0;
    private long activeLayerRevision;

    private int tiledMapEditingTargetEntityId = -1;
    private int hoveredEntityId = -1;
    private final int MY_TAG = EventFlow.tag(this);

    public SelectionService(World world, LayerService layerService) {
        this(world, layerService, null);
    }

    public SelectionService(World world,
                            LayerService layerService,
                            StudioEditingModeService studioEditingModeService) {
        this.world = world;
        this.mLayer = world.getMapper(LayerComponent.class);
        this.mEntityIndex = world.getMapper(EntityIndexComponent.class);
        this.mVis = world.getMapper(VisibilityComponent.class);
        this.mTransform = world.getMapper(TransformComponent.class);
        this.mDimensions = world.getMapper(DimensionsComponent.class);
        this.mBounds = world.getMapper(OrientedBoundsComponent.class);
        this.mTextureRegion = world.getMapper(TextureRegionComponent.class);
        this.mRenderMaterial = world.getMapper(RenderMaterialComponent.class);
        this.mRenderRepeat = world.getMapper(RenderRepeatComponent.class);
        this.mPointLight = world.getMapper(PointLightComponent.class);
        this.mConeLight = world.getMapper(ConeLightComponent.class);
        this.mParticle = world.getMapper(ParticleEmitterComponent.class);
        this.mTiledLayer = world.getMapper(TiledLayerComponent.class);

        this.mJointBase = world.getMapper(PhysicsJointComponent.class);

        this.layerService = layerService;
        this.studioEditingModeService = studioEditingModeService;
    }

    public int getActivelayerId() {
        return activeLayerEntityId;
    }

    public int getActiveLayerIndex() {
        if (!mLayer.has(activeLayerEntityId)) return 0;
        return mLayer.get(activeLayerEntityId).layerIndex;
    }

    public void setActivelayerId(int layer) {
        setActivelayerId(layer, SelectionSource.VIEWPORT);
    }

    public void setActivelayerId(int layer, SelectionSource source) {
        inspectedFootprintOwner = -1;
        setActivelayerIdInternal(layer, -1, source);
    }

    /** Snapshot access without clearing an invalid target or reconciling edit mode. */
    public int peekTiledMapEditingTarget() {
        return isValidTiledMapTarget(tiledMapEditingTargetEntityId, true) ? tiledMapEditingTargetEntityId : -1;
    }

    public EntityEditMode peekEntityEditMode() {
        return entityEditMode;
    }

    /**
     * Returns the explicit Tiled editing target, or {@code -1} when it is stale.
     */
    public int getTiledMapEditingTargetEntityId() {
        if (!isValidTiledMapTarget(tiledMapEditingTargetEntityId, true)) {
            clearTiledMapEditingTarget();
        }
        return tiledMapEditingTargetEntityId;
    }

    public void setTiledMapEditingTarget(int mapEntityId, SelectionSource source) {
        if (!isValidTiledMapTarget(mapEntityId, false)) {
            clearTiledMapEditingTarget();
            return;
        }
        int hostLayerEntityId = tiledHostLayer(mapEntityId);
        setActivelayerIdInternal(hostLayerEntityId, mapEntityId, source);
    }

    public void clearTiledMapEditingTarget() {
        if (tiledMapEditingTargetEntityId < 0) return;
        setActivelayerIdInternal(activeLayerEntityId, -1, SelectionSource.VIEWPORT);
    }

    public long activeLayerRevision() {
        return activeLayerRevision;
    }

    private void setActivelayerIdInternal(int layer, int mapEntityId, SelectionSource source) {
        int previousTiledMapTarget = this.tiledMapEditingTargetEntityId;
        if (activeLayerEntityId != layer) {
            activeLayerRevision++;
        }
        this.activeLayerEntityId = layer;
        this.tiledMapEditingTargetEntityId = mapEntityId;
        boolean isTiled = isValidTiledMapTarget(mapEntityId, true);
        if (!isTiled) this.tiledMapEditingTargetEntityId = -1;
        EventFlow.i().publish(new EventFlow.CurrentLayerChanged(layer, source, MY_TAG));
        if (previousTiledMapTarget != tiledMapEditingTargetEntityId) {
            EventFlow.i().publish(new EventFlow.TiledMapEditingTargetChanged(
                    tiledMapEditingTargetEntityId, MY_TAG));
        }

        if (studioEditingModeService != null) {
            studioEditingModeService.setModeActive(StudioEditingMode.TILED, isTiled, MY_TAG);
        }

        EventFlow.i().publish(
                new EventFlow.EditorModeChanged(
                        isTiled
                                ? EventFlow.EditorMode.TILE
                                : EventFlow.EditorMode.ENTITY,
                        EventFlow.tag(this)
                )
        );
    }

    public boolean isTiledMapEditingTargetActive() {
        if (!isValidTiledMapTarget(tiledMapEditingTargetEntityId, true)) {
            clearTiledMapEditingTarget();
            return false;
        }
        if (studioEditingModeService == null
                || studioEditingModeService.getCurrentMode() != StudioEditingMode.TILED) {
            return false;
        }
        return true;
    }

    private boolean isValidTiledMapTarget(int mapEntityId, boolean requireActiveLayer) {
        if (mapEntityId < 0
                || !world.getEntityManager().isActive(mapEntityId)
                || !mTiledLayer.has(mapEntityId)) {
            return false;
        }
        int hostLayerEntityId = tiledHostLayer(mapEntityId);
        if (hostLayerEntityId < 0 || !world.getEntityManager().isActive(hostLayerEntityId)) return false;
        LayerComponent owningLayer = mLayer.getSafe(hostLayerEntityId, null);
        return owningLayer != null
                && (!requireActiveLayer || hostLayerEntityId == activeLayerEntityId);
    }

    /** Tiled layers have one map parent: resolve current ownership in O(1), even before publication. */
    private int tiledHostLayer(int tileLayer) {
        var member = world.getMapper(GameObjectMemberComponent.class).getSafe(tileLayer, null);
        int owner = tileLayer;
        if (member != null) {
            var identities = games.pixscape.runtime.service.IdentityRegistry.boundTo(world);
            owner = identities != null ? identities.findByStableId(member.parentStableId) : -1;
            if (owner < 0 || !world.getMapper(TiledMapComponent.class).has(owner)) {
                return -1;
            }
        }
        var index = mEntityIndex.getSafe(owner, null);
        return index != null ? layerService.getLayerEntity(index.layerIndex) : -1;
    }

    public IntSet getSelectionSet() {
        return selection;
    }

    public int getFirstSelectedEntityId() {
        return firstSelectedEntityId;
    }

    public int getHoveredEntityId() {
        return hoveredEntityId;
    }

    public EntityEditMode entityEditMode() {
        validateEntityEditMode();
        return entityEditMode;
    }

    public boolean isQuadEditMode() {
        return entityEditMode() == EntityEditMode.QUAD;
    }

    public boolean isQuadEditModeFor(int entityId) {
        return isQuadEditMode() && quadEditEntityId == entityId;
    }

    public boolean isOnlySelected(int entityId) {
        return selection.size == 1 && selection.contains(entityId);
    }

    public boolean enterQuadEdit(int entityId) {
        if (!isEntityEditingContext()
                || !isOnlySelected(entityId)
                || !isQuadEditEligible(entityId)) {
            return false;
        }
        entityEditMode = EntityEditMode.QUAD;
        quadEditEntityId = entityId;
        return true;
    }

    public boolean toggleQuadEdit(int entityId) {
        if (isQuadEditModeFor(entityId)) {
            exitQuadEdit();
            return true;
        }
        return enterQuadEdit(entityId);
    }

    public void exitQuadEdit() {
        entityEditMode = EntityEditMode.TRANSFORM;
        quadEditEntityId = -1;
    }

    public boolean isQuadEditEligible(int entityId) {
        if (!isEntityActive(entityId)) return false;
        if (mJointBase.has(entityId)
                || mPointLight.has(entityId)
                || mConeLight.has(entityId)
                || mParticle.has(entityId)
                || mTiledLayer.has(entityId)) {
            return false;
        }

        RenderRepeatComponent repeat = mRenderRepeat.getSafe(entityId, null);
        if (repeat != null && (repeat.repeatX || repeat.repeatY)) return false;

        return mTransform.has(entityId)
                && mDimensions.has(entityId)
                && mBounds.has(entityId)
                && mTextureRegion.has(entityId)
                && mRenderMaterial.has(entityId);
    }

    public void setHoveredEntityId(int entityId) {
        this.hoveredEntityId = entityId;
    }

    public void clearHoveredEntity() {
        this.hoveredEntityId = -1;
    }

    /** Component inspection is deliberately not an entity selection for copy, delete or composition. */
    public void inspectFootprint(int owner) {
        if (!isEntityActive(owner) || !passesGatesForSelection(owner, SelectionSource.TREE)
                || !world.getMapper(games.pixscape.runtime.component.spatial.SpatialFootprintComponent.class).has(owner)) {
            return;
        }
        exitQuadEdit();
        selection.clear();
        firstSelectedEntityId = -1;
        inspectedFootprintOwner = owner;
        var identity = world.getMapper(PixscapeIdentityComponent.class).getSafe(owner, null);
        inspectedFootprintStableId = identity == null ? -1 : identity.stableId;
        publish(SelectionSource.TREE);
    }

    /** Keeps the owner's inspector after removal; a normal entity selection ends component inspection. */
    public int getInspectedFootprintOwner() {
        if (!isEntityActive(inspectedFootprintOwner)) {
            return -1;
        }
        var identity = world.getMapper(PixscapeIdentityComponent.class).getSafe(inspectedFootprintOwner, null);
        return identity != null && identity.stableId == inspectedFootprintStableId ? inspectedFootprintOwner : -1;
    }

    public IntArray getSelectionSnapshot() {
        IntArray out = new IntArray(selection.size);
        for (IntSet.IntSetIterator it = selection.iterator(); it.hasNext; ) out.add(it.next());
        return out;
    }

    public void clearSelection() {
        clearSelection(SelectionSource.VIEWPORT);
    }

    public void clearSelection(SelectionSource source) {
        inspectedFootprintOwner = -1;
        exitQuadEdit();
        selection.clear();
        firstSelectedEntityId = -1;
        publish(source);
    }

    /**
     * Removes selections for entities that no longer exist in the active world.
     * Surviving selections keep their current primary entity and bypass selection gates.
     */
    public void reconcileActiveSelection() {
        reconcileActiveSelection(null);
    }

    /** Explicit removals may still have live Artemis slots until the next ECS step. */
    public void reconcileActiveSelection(IntSet removed) {
        IntArray inactive = null;
        for (IntSet.IntSetIterator it = selection.iterator(); it.hasNext; ) {
            int entityId = it.next();
            if (!isEntityActive(entityId) || (removed != null && removed.contains(entityId))) {
                if (inactive == null) inactive = new IntArray();
                inactive.add(entityId);
            }
        }

        boolean changed = false;
        if (inactive != null) {
            for (int i = 0; i < inactive.size; i++) {
                changed |= selection.remove(inactive.get(i));
            }
        }

        if (firstSelectedEntityId == -1
                || !selection.contains(firstSelectedEntityId)
                || !isEntityActive(firstSelectedEntityId)) {
            int repairedPrimaryId = firstRemainingSelectedEntityId();
            if (firstSelectedEntityId != repairedPrimaryId) {
                firstSelectedEntityId = repairedPrimaryId;
                changed = true;
            }
        }

        if (changed) {
            exitQuadEdit();
            publish(SelectionSource.VIEWPORT);
        }
    }

    /** Repair transient handles after compensating a partially applied removal. */
    boolean rebindRestoredSelection(java.util.Map<Integer, Integer> removed, IdentityRegistry identities) {
        boolean rebound = false;
        for (var entry : removed.entrySet()) {
            int old = entry.getKey();
            int restored = identities.findByStableId(entry.getValue());
            if (restored < 0 || old == restored) {
                continue;
            }
            if (selection.remove(old)) {
                selection.add(restored);
                rebound = true;
            }
            if (firstSelectedEntityId == old) {
                firstSelectedEntityId = restored;
            }
            if (hoveredEntityId == old) {
                hoveredEntityId = restored;
            }
        }
        return rebound;
    }

    public void selectAdd(int e) {
        selectAdd(e, SelectionSource.VIEWPORT);
    }

    public void selectAdd(int e, SelectionSource source) {
        inspectedFootprintOwner = -1;
        if (!isEntityActive(e)) return;
        if (!passesGatesForSelection(e, source)) return;
        if (source == SelectionSource.TREE) exitQuadEdit();

        boolean wasEmpty = selection.size == 0;
        if (selection.add(e)) {
            exitQuadEdit();
            if (wasEmpty || firstSelectedEntityId == -1) {
                firstSelectedEntityId = e;
            }
            publish(source);
        }
    }

    public void selectOnly(int e) {
        selectOnly(e, SelectionSource.VIEWPORT);
    }

    public void selectOnly(int e, SelectionSource source) {
        inspectedFootprintOwner = -1;
        exitQuadEdit();
        if (!isEntityActive(e)) {
            clearSelection(source);
            return;
        }
        if (!passesGatesForSelection(e, source)) {
            if (source == SelectionSource.VIEWPORT) clearSelection(source);
            return;
        }
        selection.clear();
        selection.add(e);
        firstSelectedEntityId = e;
        publish(source);
    }

    /**
     * Replaces the entity selection atomically and publishes only the final snapshot.
     */
    public void replaceSelection(IntArray entityIds, SelectionSource source) {
        applySelection(acceptedSelection(entityIds, source), source);
    }

    /** Apply tree eligibility to the entire request, then notify the tree as an external selection. */
    public boolean replaceTreeSelectionIfAllowed(IntArray entityIds) {
        IntArray accepted = acceptedSelection(entityIds, SelectionSource.TREE);
        if (accepted.size != entityIds.size) {
            return false;
        }
        applySelection(accepted, SelectionSource.PROGRAMMATIC);
        return true;
    }

    private IntArray acceptedSelection(IntArray entityIds, SelectionSource source) {
        IntArray accepted = new IntArray();
        IntSet unique = new IntSet();
        if (entityIds != null) {
            for (int i = 0; i < entityIds.size; i++) {
                int entityId = entityIds.get(i);
                if (!isEntityActive(entityId)
                        || !passesGatesForSelection(entityId, source)
                        || !unique.add(entityId)) {
                    continue;
                }
                accepted.add(entityId);
            }
        }

        return accepted;
    }

    private void applySelection(IntArray accepted, SelectionSource source) {
        inspectedFootprintOwner = -1;
        exitQuadEdit();
        selection.clear();
        firstSelectedEntityId = -1;
        for (int i = 0; i < accepted.size; i++) {
            int entityId = accepted.get(i);
            selection.add(entityId);
            if (firstSelectedEntityId < 0) {
                firstSelectedEntityId = entityId;
            }
        }
        publish(source, accepted);
    }

    public void toggle(int e) {
        toggle(e, SelectionSource.VIEWPORT);
    }

    public void toggle(int e, SelectionSource source) {
        inspectedFootprintOwner = -1;
        if (!isEntityActive(e)) return;
        if (!passesGatesForSelection(e, source)) return;
        exitQuadEdit();

        if (selection.contains(e)) {
            selection.remove(e);
            if (firstSelectedEntityId == e) {
                firstSelectedEntityId = firstRemainingSelectedEntityId();
            }
        } else {
            boolean wasEmpty = selection.size == 0;
            selection.add(e);
            if (wasEmpty || firstSelectedEntityId == -1) {
                firstSelectedEntityId = e;
            }
        }
        publish(source);
    }

    private int firstRemainingSelectedEntityId() {
        for (IntSet.IntSetIterator it = selection.iterator(); it.hasNext; ) {
            return it.next();
        }
        return -1;
    }

    public int getValidFirstSelectedEntityId() {
        if (firstSelectedEntityId != -1 && selection.contains(firstSelectedEntityId)) {
            return firstSelectedEntityId;
        }
        firstSelectedEntityId = firstRemainingSelectedEntityId();
        return firstSelectedEntityId;
    }

    public void selectFromTree(int e) {
        selectAdd(e, SelectionSource.TREE);
    }

    // ------------------------------------------------------------------------
    // Viewport gates
    // ------------------------------------------------------------------------

    public boolean isSelectableInViewport(int e) {
        //  JOINT: gates derived from its bodies (no Visibility/EntityIndex required on joint entity)
        if (mJointBase.has(e)) return isJointSelectableInViewport(e);

        // Default: tolerate entities without explicit VisibilityComponent
        // (e.g. tiled collision bodies created as layer children).
        if (mVis.has(e) && !mVis.get(e).isVisible()) return false;
        return isLayerVisible(e);
    }

    private boolean passesGatesForSelection(int e, SelectionSource source) {
        // Layer lock gate must also work for joints (derived)
        if (isLayerLocked(e)) return false;

        if (source == SelectionSource.TREE) {
            return true;
        }
        return isSelectableInViewport(e);
    }

    // ------------------------------------------------------------------------
    // JOINT selection rules (base only)
    // ------------------------------------------------------------------------

    private boolean isJointSelectableInViewport(int jointEid) {
        PhysicsJointComponent j = mJointBase.getSafe(jointEid, null);
        if (j == null) return false;

        int a = j.aEid;
        int b = j.bEid;

        // strict: joint selectable only if A and B are active
        // (vu ton invariant, c’est logique)
        if (!isEntityActive(a)) return false;
        if (!isEntityActive(b)) return false;

        // Visibility: joint visible if at least one body is visible + layer visible
        boolean aVisible = isBodyVisibleForJoint(a);
        boolean bVisible = isBodyVisibleForJoint(b);

        return aVisible || bVisible;
    }

    private boolean isBodyVisibleForJoint(int bodyEid) {
        if (!mVis.has(bodyEid) || !mVis.get(bodyEid).isVisible()) return false;
        return isLayerVisible(bodyEid);
    }

    // ------------------------------------------------------------------------
    // Layer visibility / lock
    // ------------------------------------------------------------------------

    private boolean isLayerVisible(int e) {
        int layerEntityId = resolveLayerEntityId(e);
        if (layerEntityId == -1) return !world.getMapper(GameObjectMemberComponent.class).has(e);

        VisibilityComponent layerVis = mVis.getSafe(layerEntityId, null);
        return layerVis == null || layerVis.isVisible();
    }

    private int resolveLayerEntityId(int e) {
        return layerService != null ? layerService.getEffectiveLayerEntity(e) : -1;
    }

    boolean isLayerLocked(int e) {
        if (layerService == null) return false;
        if (mJointBase.has(e)) {
            PhysicsJointComponent joint = mJointBase.get(e);
            return isBodyLayerLocked(joint.aEid) || isBodyLayerLocked(joint.bEid);
        }
        return isEntityLayerLocked(e);
    }

    private boolean isEntityLayerLocked(int e) {
        if (!mEntityIndex.has(e) && !mLayer.has(e)
                && !world.getMapper(GameObjectMemberComponent.class).has(e)) return false;
        return lockedLayerIndex(layerService.getEffectiveLayerIndex(e));
    }

    private boolean lockedLayerIndex(int index) {
        if (index < 0) {
            return true;
        }
        if (layerService.getLayerEntity(index) < 0) {
            return true;
        }
        LayerMetaComponent meta = layerService.meta(index);
        return meta != null && meta.locked;
    }

    private boolean isBodyLayerLocked(int e) {
        return isEntityActive(e) && isEntityLayerLocked(e);
    }

    /**
     * Picking works against the last rendered ECS publication; no ancestry walks per hit.
     */
    public boolean isSelectableInPublishedViewport(int e) {
        if (mJointBase.has(e)) {
            var joint = mJointBase.get(e);
            return isEntityActive(joint.aEid) && isEntityActive(joint.bEid)
                    && (isPublishedBodyVisible(joint.aEid) || isPublishedBodyVisible(joint.bEid));
        }
        return (!mVis.has(e) || mVis.get(e).isVisible()) && isPublishedLayerVisible(e);
    }

    /** Single visual edits must also respect locks acquired after selection. */
    public boolean isEditableInPublishedViewport(int e) {
        return isEntityActive(e) && isSelectableInPublishedViewport(e)
                && (layerService == null || !lockedLayerIndex(layerService.getPublishedEffectiveLayerIndex(e)));
    }

    private boolean isPublishedBodyVisible(int e) {
        return mVis.has(e) && mVis.get(e).isVisible() && isPublishedLayerVisible(e);
    }

    private boolean isPublishedLayerVisible(int e) {
        if (layerService == null) return true;
        if (!layerService.isPublishedContentVisible(e)) {
            return false;
        }
        int index = layerService.getPublishedEffectiveLayerIndex(e);
        if (index < 0) return !world.getMapper(GameObjectMemberComponent.class).has(e);
        int layer = layerService.getLayerEntity(index);
        VisibilityComponent visibility = layer >= 0 ? mVis.getSafe(layer, null) : null;
        return visibility == null || visibility.isVisible();
    }

    private boolean isEntityActive(int e) {
        return e >= 0 && world.getEntityManager().isActive(e);
    }

    public boolean isEntityEditingContext() {
        return studioEditingModeService == null
                || studioEditingModeService.getCurrentMode() == StudioEditingMode.NORMAL;
    }

    private void validateEntityEditMode() {
        if (entityEditMode != EntityEditMode.QUAD) return;
        if (!isEntityEditingContext()
                || !isOnlySelected(quadEditEntityId)
                || !isQuadEditEligible(quadEditEntityId)) {
            exitQuadEdit();
        }
    }

    private void publish(SelectionSource source) {
        publish(source, getSelectionSnapshot());
    }

    /**
     * Reprojects this context's retained selection after its document becomes active.
     */
    public void publishCurrentSelection() {
        publish(SelectionSource.PROGRAMMATIC);
    }

    private void publish(SelectionSource source, IntArray snapshot) {
        if (snapshot != null && snapshot.size > 0 && tiledMapEditingTargetEntityId >= 0) {
            setActivelayerIdInternal(activeLayerEntityId, -1, source);
        }
        EventFlow.i().publish(
                new EventFlow.SelectionChanged(
                        snapshot != null ? new IntArray(snapshot) : new IntArray(),
                        getValidFirstSelectedEntityId(),
                        source,
                        MY_TAG
                )
        );
    }
}
