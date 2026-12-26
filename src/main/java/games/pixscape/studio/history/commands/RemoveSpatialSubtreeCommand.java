package games.pixscape.studio.history.commands;

import com.artemis.World;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.system.GameObjectCompositionSystem;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.SpatialActorShapeSupport;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

/** One subtree deactivation; stored visual representations and all other components are untouched. */
public final class RemoveSpatialSubtreeCommand implements Command, HistoryManager.SupportsNoop {
    private final World world;
    private final HistoryIdRegistry ids;
    private final long root;
    private final SpatialRemoval removal;

    public RemoveSpatialSubtreeCommand(World world, HistoryIdRegistry ids, int entity) {
        if (!world.getMapper(SpatialFootprintComponent.class).has(entity)
                || SpatialActorShapeSupport.ancestorOwner(world, entity) >= 0) {
            throw new IllegalArgumentException("Remove Spatial from the spatial composition root.");
        }
        this.world = world;
        this.ids = ids;
        removal = new SpatialRemoval(world, ids, SpatialRepresentationInitialization.subtree(world, entity));
        root = removal.bind(entity);
    }

    @Override
    public String label() {
        return "Remove Spatial from composition";
    }
    @Override
    public boolean isNoop() {
        return removal.empty();
    }
    @Override
    public void redo() {
        apply(false);
    }
    @Override
    public void undo() {
        apply(true);
    }

    private void apply(boolean restore) {
        int rootEntity = ids.entityOfHistoryId(root);
        if (rootEntity < 0 || !world.getEntityManager().isActive(rootEntity)) {
            throw new IllegalStateException("Spatial root is unavailable.");
        }
        var member = world.getMapper(games.pixscape.runtime.component.GameObjectMemberComponent.class)
                .getSafe(rootEntity, null);
        if (member != null && SpatialActorAdmission.authoredOwner(world,
                games.pixscape.runtime.service.IdentityRegistry.boundTo(world).findByStableId(member.parentStableId)) >= 0) {
            throw new IllegalStateException("Spatial root has acquired a parent footprint.");
        }
        var composition = world.getSystem(GameObjectCompositionSystem.class);
        removal.apply(restore, () -> {
            if (composition != null) {
                composition.refreshSpatialOwners(rootEntity);
            }
        }, () -> EventFlow.i().publish(new EventFlow.SpatialActorChanged(rootEntity, EventFlow.tag(this))));
    }
}
