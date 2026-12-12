package games.pixscape.studio.history.commands;

import com.artemis.ComponentMapper;
import com.artemis.World;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.RenderMaterialComponent;
import games.pixscape.runtime.component.SurfaceLightingComponent;
import games.pixscape.runtime.component.SurfaceLightingComponent.Surface;
import games.pixscape.runtime.component.TextureRegionComponent;
import games.pixscape.runtime.component.light.ConeLightComponent;
import games.pixscape.runtime.component.light.PointLightComponent;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

/** Surface and the caster flag form one undoable authored change. */
public final class EditLightingSurfaceCommand implements Command, HistoryManager.SupportsNoop, OutcomeAwareCommand {
    private final World world;
    private final HistoryIdRegistry ids;
    private final long id;
    private final SurfaceLightingComponent before;
    private final SurfaceLightingComponent after;

    public EditLightingSurfaceCommand(World world, HistoryIdRegistry ids, int entity, Surface mode) {
        this.world = world;
        this.ids = ids;
        var current = world.getMapper(SurfaceLightingComponent.class).getSafe(entity, null);
        before = current == null ? null : current.copy();
        after = current == null ? new SurfaceLightingComponent() : current.copy();
        after.surface = java.util.Objects.requireNonNull(mode);
        after.shadowCaster = false;
        id = isNoop() ? -1 : ids.ensureForEntity(entity);
    }

    /** The material of a Tiled image layer, for example, is not a classic image. */
    public static boolean supportsSelection(World world, int entity) {
        if (entity < 0 || !world.getEntityManager().isActive(entity)) {
            return false;
        }
        var meta = world.getMapper(EntityMetaComponent.class).getSafe(entity, null);
        var lighting = world.getMapper(SurfaceLightingComponent.class).getSafe(entity, null);
        return meta != null && (meta.kind == EntityKind.SPRITE || meta.kind == EntityKind.ANIMATION)
                && world.getMapper(RenderMaterialComponent.class).has(entity)
                && world.getMapper(TextureRegionComponent.class).has(entity)
                && TiledEntityRole.of(world, entity) == TiledEntityRole.NONE
                && !world.getMapper(ParticleEmitterComponent.class).has(entity)
                && !world.getMapper(PointLightComponent.class).has(entity)
                && !world.getMapper(ConeLightComponent.class).has(entity)
                && (lighting == null || lighting.description == null);
    }

    @Override
    public String label() {
        return "Edit lighting surface";
    }

    @Override
    public boolean isNoop() {
        return after.surface == (before == null ? Surface.SPRITE : before.surface);
    }

    @Override
    public void redo() {
        redoOutcome();
    }

    @Override
    public void undo() {
        undoOutcome();
    }

    @Override
    public CommandOutcome executeOutcome() {
        return redoOutcome();
    }

    @Override
    public CommandOutcome redoOutcome() {
        return apply(after);
    }

    @Override
    public CommandOutcome undoOutcome() {
        return apply(before);
    }

    private CommandOutcome apply(SurfaceLightingComponent candidate) {
        if (isNoop()) {
            return CommandOutcome.NO_CHANGE;
        }
        int entity = ids.entityOfHistoryId(id);
        if (!supportsSelection(world, entity)) {
            return CommandOutcome.REJECTED;
        }
        int owner = SpatialActorAdmission.authoredOwner(world, entity);
        if (candidate != null && candidate.incompatibility(owner) != null) {
            return CommandOutcome.REJECTED;
        }
        var mapper = world.getMapper(SurfaceLightingComponent.class);
        var current = mapper.getSafe(entity, null);
        var rollback = current == null ? null : current.copy();
        try {
            restore(mapper, entity, candidate);
            EditLightingCommand.changed(world, entity, EventFlow.tag(this));
            return CommandOutcome.APPLIED;
        } catch (RuntimeException failure) {
            restore(mapper, entity, rollback);
            throw failure;
        }
    }

    private static void restore(ComponentMapper<SurfaceLightingComponent> mapper, int entity,
                                SurfaceLightingComponent candidate) {
        if (candidate == null) {
            mapper.remove(entity);
        } else {
            mapper.create(entity).set(candidate);
        }
    }
}
