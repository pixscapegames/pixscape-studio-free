package games.pixscape.studio.history.commands;

import com.artemis.Aspect;
import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.system.GameObjectHierarchySystem;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.SpatialActorTransition.Dependency;
import games.pixscape.studio.history.commands.SpatialActorTransition.Effect;
import games.pixscape.studio.service.LayerService;
import games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

import java.util.HashMap;
import java.util.Map;

/** Cold layer decision. Read the whole effective layer even after its last owner was removed. */
public record SpatialLayerTransition(int target, int index, boolean before, boolean after, int other,
                                     Map<Integer, Dependency> dependencies, Map<Integer, Effect> effects) {
    public boolean changed() {
        return before != after;
    }

    public boolean withinBudget(long remaining) {
        return SpatialActorTransition.withinBudget(dependencies, effects, remaining);
    }

    public static SpatialLayerTransition inspect(World world, LayerService layers, int entity, boolean enable) {
        var ids = IdentityRegistry.boundTo(world);
        var layer = world.getMapper(LayerComponent.class).getSafe(entity, null);
        if (layer == null || layers.getLayerEntity(layer.layerIndex) != entity
                || ids.getStableId(entity) <= 0 || ids.findByStableId(ids.getStableId(entity)) != entity) {
            throw new IllegalArgumentException("Expected an ordinary scene layer.");
        }
        int other = layers.otherSpatialActorLayer(entity);
        if (enable && other >= 0) {
            throw new IllegalArgumentException("Another layer already owns the Spatial role.");
        }
        var hierarchy = world.getSystem(GameObjectHierarchySystem.class);
        if (hierarchy != null) {
            hierarchy.topologyForRemoval();
        }
        var dependencies = new HashMap<Integer, Dependency>();
        var indexed = new IntArray();
        ids.collectIndexedEntityIds(indexed);
        var indices = world.getMapper(EntityIndexComponent.class);
        var shapes = world.getMapper(SpatialFootprintComponent.class);
        var published = world.getAspectSubscriptionManager().get(Aspect.all(EntityIndexComponent.class));
        // Compare both directions. An unindexed pending deletion must not disappear from the proof.
        var live = published.getActiveEntityIds();
        for (int i = 0; i < indexed.size; i++) {
            int id = indexed.get(i);
            if (!indices.has(id)) {
                continue;
            }
            int current = CurrentGameObjectRelations.layerIndex(world, id);
            int prior = CurrentGameObjectRelations.publishedLayerIndex(world, id);
            if (current != layer.layerIndex && prior != layer.layerIndex) {
                continue;
            }
            if (prior != current || !live.get(id)) {
                throw new IllegalStateException("Waiting for layer membership to be published.");
            }
            SpatialActorTransition.capture(world, ids, dependencies, id);
        }
        var members = published.getEntities();
        for (int i = 0; i < members.size(); i++) {
            int id = members.get(i);
            if (CurrentGameObjectRelations.publishedLayerIndex(world, id) == layer.layerIndex
                    && !dependencies.containsKey(ids.getStableId(id))) {
                throw new IllegalStateException("Waiting for removed layer members.");
            }
        }
        Map<Integer, Effect> effects = Map.of();
        if (layer.spatialEnabled != enable) {
            var owners = ToggleSpatialActorLayerCommand.footprintOwners(world, layer.layerIndex);
            int count = 0;
            for (var dep : dependencies.values()) {
                if (shapes.has(dep.entity())) {
                    count++;
                }
            }
            if (owners.size != count) {
                throw new IllegalStateException("Waiting for footprint publication.");
            }
            for (int i = 0; i < owners.size; i++) {
                if (!dependencies.containsKey(ids.getStableId(owners.get(i)))) {
                    throw new IllegalStateException("Unknown footprint owner.");
                }
            }
            if (count > 0) {
                SpatialActorAdmission.requireRestoredOwners(world, owners.toArray());
                effects = SpatialActorTransition.removals(world, ids, dependencies);
                if (enable) {
                    var retained = new HashMap<Integer, Effect>();
                    effects.forEach((key, effect) -> retained.put(key,
                            new Effect(effect.ownerBefore(), null, false, false, null, null, null)));
                    effects = Map.copyOf(retained);
                }
            }
        }
        return new SpatialLayerTransition(ids.getStableId(entity), layer.layerIndex, layer.spatialEnabled, enable,
                other < 0 ? -1 : ids.getStableId(other), Map.copyOf(dependencies), effects);
    }

    public boolean applied(SpatialLayerTransition actual) {
        return target == actual.target && index == actual.index && after == actual.before && !actual.changed()
                && other == actual.other && (after ? dependencies.equals(actual.dependencies)
                : SpatialActorTransition.matches(dependencies, effects, -1, null, actual.dependencies));
    }

    public boolean current(World world, LayerService layers) {
        try {
            return equals(inspect(world, layers, IdentityRegistry.boundTo(world).findByStableId(target), after));
        } catch (IllegalArgumentException | IllegalStateException stale) {
            return false;
        }
    }

    public Command command(World world, LayerService layers, HistoryManager history) {
        if (!changed() || !current(world, layers)) {
            throw new IllegalStateException("The Spatial layer plan has changed.");
        }
        return new ToggleSpatialActorLayerCommand(world, history.historyIds(), layers,
                IdentityRegistry.boundTo(world).findByStableId(target), after);
    }
}
