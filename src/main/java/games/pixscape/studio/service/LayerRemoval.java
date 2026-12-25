package games.pixscape.studio.service;

import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.CustomPropertiesComponent;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.PixscapeIdentityComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsGearJointComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.DeleteEntitiesCommandFactory;
import games.pixscape.studio.history.commands.DeleteLayerCommand;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.property.LayerPropertyService.State;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntConsumer;

/** Cold, authored-state inspection. Only a confirmed operation captures initializers or binds history IDs. */
public final class LayerRemoval {
    public record Key(int stable, long history) {
        public int resolve(SceneEditorContext context) {
            int id = context.identityRegistry().findByStableId(stable);
            return id >= 0 && context.historyManager().historyIds().historyIdOfEntity(id) == history ? id : -1;
        }

        boolean absent(SceneEditorContext context) {
            return context.identityRegistry().findByStableId(stable) < 0
                    && context.historyManager().historyIds().entityOfHistoryId(history) < 0;
        }
    }

    public enum Role { ROOT, DESCENDANT, DEPENDENCY }

    public record Part(Key key, Role role, String name, Key layer, int parent, int z, float x, float y,
                       List<Key> links) {
    }

    public record Impact(Key layer, int index, int count, Key below, Key above, State state, boolean spatial,
                         Map<Integer, Part> parts) {
        public Key fallback() {
            return above != null ? above : below;
        }
    }

    public record Prepared(Impact impact, AtomicCommand command) {
    }

    public static final class Locked extends IllegalArgumentException {
    }

    private final SceneEditorContext context;
    private final LayerService layers;

    public LayerRemoval(SceneEditorContext context) {
        this.context = context;
        this.layers = context.layerService();
    }

    private Key key(int id) {
        var registry = context.identityRegistry();
        int stable = id < 0 ? -1 : registry.getStableId(id);
        var ids = context.historyManager().historyIds();
        long history = ids.historyIdOfEntity(id);
        if (stable <= 0 || registry.findByStableId(stable) != id || !context.world().getEntityManager().isActive(id)
                || (history > 0 && ids.entityOfHistoryId(history) != id)) {
            throw new IllegalArgumentException("Unresolved deletion identity");
        }
        return new Key(stable, history);
    }

    private Key neighbor(int index) {
        int entity = layers.getLayerEntity(index);
        return entity < 0 ? null : key(entity);
    }

    private State state(int id) {
        var properties = context.layerProperties();
        var value = properties.read(properties.target(id));
        if (value == null) {
            throw new IllegalArgumentException("Unknown scene layer");
        }
        if (value.locked()) {
            throw new Locked();
        }
        return value;
    }

    private Key owner(int id) {
        int entity = layers.getEffectiveLayerEntity(id);
        state(entity);
        return key(entity);
    }

    private Key endpoint(int id, boolean body) {
        var world = context.world();
        var target = key(id);
        if (body ? !world.getMapper(PhysicsBodyComponent.class).has(id)
                : !world.getMapper(PhysicsJointComponent.class).has(id)) {
            throw new IllegalArgumentException("Invalid joint endpoint");
        }
        if (body || world.getMapper(EntityIndexComponent.class).has(id)) {
            owner(id);
        }
        return target;
    }

    public Impact inspect(int entity) {
        var world = context.world();
        var state = state(entity);
        var target = key(entity);
        var layer = world.getMapper(LayerComponent.class).get(entity);
        if (world.getMapper(CustomPropertiesComponent.class).has(entity)
                || world.getMapper(SpatialBlocksComponent.class).has(entity)
                || !Float.isFinite(state.factorX()) || !Float.isFinite(state.factorY())) {
            throw new IllegalArgumentException("Unsupported scene layer data");
        }
        int index = layer.layerIndex;
        var scope = DeleteEntitiesCommandFactory.impact(world, layers.removalRoots(index));
        var parts = new HashMap<Integer, Part>();
        for (int i = 0; i < scope.size; i++) {
            int id = scope.get(i);
            Key identity = key(id);
            var member = world.getMapper(GameObjectMemberComponent.class).getSafe(id, null);
            var item = world.getMapper(EntityIndexComponent.class).getSafe(id, null);
            var joint = world.getMapper(PhysicsJointComponent.class).getSafe(id, null);
            var pose = world.getMapper(TransformComponent.class).getSafe(id, null);
            if ((pose != null && (!Float.isFinite(pose.x) || !Float.isFinite(pose.y)))
                    || (world.getMapper(SpatialBlocksComponent.class).has(id)
                    && !world.getMapper(TiledLayerComponent.class).has(id))) {
                throw new IllegalArgumentException("Unsupported layer member data");
            }
            Key host = item == null && joint != null ? null : owner(id);
            Role role = member == null ? Role.ROOT : Role.DESCENDANT;
            var links = new ArrayList<Key>();
            if (joint != null) {
                if (member != null) {
                    throw new IllegalArgumentException("Unsupported joint hierarchy");
                }
                role = Role.DEPENDENCY;
                links.add(endpoint(joint.aEid, true));
                links.add(endpoint(joint.bEid, true));
                var gear = world.getMapper(PhysicsGearJointComponent.class).getSafe(id, null);
                if (gear != null) {
                    links.add(endpoint(gear.joint1Eid, false));
                    links.add(endpoint(gear.joint2Eid, false));
                }
            } else if (!target.equals(host) || world.getMapper(LayerComponent.class).has(id)) {
                throw new IllegalArgumentException("Inconsistent layer ownership");
            }
            String name = world.getMapper(PixscapeIdentityComponent.class).get(id).name;
            parts.put(identity.stable, new Part(identity, role, Objects.requireNonNullElse(name, ""), host,
                    member == null ? -1 : member.parentStableId, item == null ? 0 : item.zIndex,
                    pose == null ? 0 : pose.x, pose == null ? 0 : pose.y, List.copyOf(links)));
        }
        return new Impact(target, index, layers.count(), neighbor(index - 1), neighbor(index + 1),
                state, layer.spatialEnabled, Map.copyOf(parts));
    }

    public boolean canRestore(Impact before) {
        try {
            return restoreTargetsAvailable(before);
        } catch (IllegalStateException | IllegalArgumentException inconsistent) {
            return false;
        }
    }

    private boolean restoreTargetsAvailable(Impact before) {
        if (!before.layer.absent(context) || layers.count() != before.count - 1
                || !Objects.equals(before.below, neighbor(before.index - 1))
                || !Objects.equals(before.above, neighbor(before.index))) {
            return false;
        }
        for (var part : before.parts.values()) {
            if (!part.key.absent(context)) {
                return false;
            }
            if (part.layer != null && !part.layer.equals(before.layer)) {
                state(part.layer.resolve(context));
            }
            for (int i = 0; i < part.links.size(); i++) {
                Key link = part.links.get(i);
                if (!before.parts.containsKey(link.stable)) {
                    endpoint(link.resolve(context), i < 2);
                }
            }
        }
        return true;
    }

    public Prepared prepare(int entity, IntConsumer rebind) {
        var deletion = new DeleteLayerCommand(layers, entity, null, rebind);
        Impact before = inspect(entity);
        var step = new RemovalStep(deletion, before);
        return new Prepared(before, new AtomicCommand(deletion.label(), List.of(step), step));
    }

    private final class RemovalStep implements AtomicCommand.Step, Command, AtomicCommand.Completion {
        private final DeleteLayerCommand deletion;
        private final Impact before;
        private final IntSet removed = new IntSet();
        private final Map<Integer, Integer> selected = new HashMap<>();
        private boolean wasActive;
        private boolean restoring;
        private boolean selectionRebound;
        private long fallbackRevision;

        RemovalStep(DeleteLayerCommand deletion, Impact before) {
            this.deletion = deletion;
            this.before = before;
        }

        @Override public int index() { return 0; }
        @Override public Command command() { return this; }
        @Override public String label() { return deletion.label(); }

        @Override
        public boolean matches(boolean after) {
            if (after) {
                return canRestore(before);
            }
            int id = before.layer.resolve(context);
            try {
                return id >= 0 && before.equals(inspect(id));
            } catch (IllegalArgumentException | IllegalStateException inconsistent) {
                return false;
            }
        }

        @Override
        public void redo() {
            int target = before.layer.resolve(context);
            var selection = context.selectionService();
            // A compensating redo must retain the activation saved by the original deletion.
            if (!restoring) {
                wasActive = selection.getActivelayerId() == target;
            }
            removed.clear();
            selected.clear();
            for (Part part : before.parts.values()) {
                int id = part.key.resolve(context);
                if (id >= 0) {
                    removed.add(id);
                    selected.put(id, part.key.stable);
                }
            }
            deletion.redo();
        }

        @Override
        public void undo() {
            restoring = true;
            deletion.restoreMissing();
        }

        @Override
        public void afterRejection() {
            if (selectionRebound) {
                context.selectionService().publishCurrentSelection();
            }
        }

        @Override
        public void finish(boolean committed, boolean undo, boolean first) {
            if (committed) {
                return;
            }
            selectionRebound = false;
            restoring = false;
            var selection = context.selectionService();
            if (!undo && !selected.isEmpty()) {
                selectionRebound = selection.rebindRestoredSelection(selected, context.identityRegistry());
                if (wasActive && selection.getActivelayerId() != before.layer.resolve(context)) {
                    selection.setActivelayerId(before.layer.resolve(context));
                }
            }
            removed.clear();
            selected.clear();
        }

        @Override
        public void settle(boolean undo) {
            restoring = false;
            var selection = context.selectionService();
            if (undo) {
                if (wasActive && selection.activeLayerRevision() == fallbackRevision) {
                    selection.setActivelayerId(before.layer.resolve(context));
                }
                wasActive = false;
            } else {
                selection.reconcileActiveSelection(removed);
                if (removed.contains(selection.getHoveredEntityId())) {
                    selection.clearHoveredEntity();
                }
                if (wasActive) {
                    selection.setActivelayerId(before.fallback() == null ? -1 : before.fallback().resolve(context));
                    fallbackRevision = selection.activeLayerRevision();
                }
            }
            removed.clear();
            selected.clear();
        }
    }
}
