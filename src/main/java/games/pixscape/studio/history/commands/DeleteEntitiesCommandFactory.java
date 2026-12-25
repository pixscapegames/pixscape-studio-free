package games.pixscape.studio.history.commands;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.GameObjectComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations;

import java.util.function.IntConsumer;

/**
 * Builds one failure-atomic history command for a mixed standalone/hierarchy selection.
 */
public final class DeleteEntitiesCommandFactory {
    private DeleteEntitiesCommandFactory() {
    }

    /** Read-only command scope, including dependent gears. Never capture snapshots or assign history IDs here. */
    public static IntArray impact(World world, int root) {
        return impact(world, IntArray.with(root));
    }

    public static IntArray impact(World world, IntArray roots) {
        var children = CurrentGameObjectRelations.collectCurrentChildrenByParentStableId(world, IdentityRegistry.boundTo(world));
        IntArray targets = new IntArray();
        IntSet included = new IntSet();
        for (int i = 0; i < roots.size; i++) {
            DeleteGameObjectHierarchyCommand.collectPreOrder(world, children, roots.get(i), included, targets, 0);
        }
        return DeleteEntitiesCommand.expandWithDependentJoints(world, targets);
    }

    public static Command create(
            World world,
            HistoryIdRegistry historyIds,
            IntArray entities,
            IntConsumer onRestoredEntity) {
        if (entities == null || entities.isEmpty()) {
            throw new IllegalArgumentException("Entity deletion requires at least one target.");
        }

        ComponentMapper<GameObjectComponent> gameObjects =
                world.getMapper(GameObjectComponent.class);
        ComponentMapper<GameObjectMemberComponent> members =
                world.getMapper(GameObjectMemberComponent.class);
        IntArray hierarchyEntities = new IntArray();
        IntArray standaloneEntities = new IntArray();
        for (int i = 0; i < entities.size; i++) {
            int entityId = entities.get(i);
            if (members.has(entityId) || gameObjects.has(entityId)) {
                hierarchyEntities.add(entityId);
            } else {
                standaloneEntities.add(entityId);
            }
        }

        if (hierarchyEntities.size > 0) {
            return new DeleteGameObjectHierarchyCommand(
                    world, historyIds, entities, onRestoredEntity);
        }
        return new DeleteEntitiesCommand(world, historyIds, standaloneEntities, onRestoredEntity);
    }
}
