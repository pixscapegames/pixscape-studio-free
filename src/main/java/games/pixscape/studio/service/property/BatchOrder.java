package games.pixscape.studio.service.property;

import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntMap;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.ItemMovePreparation;
import games.pixscape.studio.history.commands.MoveItemsCommand;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.entitygraph.DuplicationLimits;
import games.pixscape.studio.service.property.EntityPropertyService.Projection;
import games.pixscape.studio.service.property.LayerProjection.Entry;
import games.pixscape.studio.service.property.LayerProjection.Invalid;
import games.pixscape.studio.service.property.LayerProjection.Key;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;
import games.pixscape.studio.service.zorder.LayerLogicalOrderService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;

/** Transaction-local root order. Only immutable ranks and logical bindings survive in a move. */
public final class BatchOrder {
    public record Transfer(LayerProjection.Ref source, LayerProjection.Ref destination,
                           int from, int to, int previousOrder, int order, int previousZ, int z) {
        public boolean changed() {
            return from != to;
        }
    }

    static final class Item {
        final IntSupplier stable;
        final long tie;
        Entry layer;
        int z;

        Item(IntSupplier stable, long tie, Entry layer, int z) {
            this.stable = stable;
            this.tie = tie;
            this.layer = layer;
            this.z = z;
        }
    }

    private record Rank(IntSupplier stable, int z) {
        int key() {
            return stable.getAsInt();
        }
    }

    private record Group(Entry layer, int index, List<Rank> ranks) {
        static Group capture(Entry layer, List<Item> items) {
            return new Group(layer, layer.index, items.stream().map(i -> new Rank(i.stable, i.z)).toList());
        }

        boolean matches(SceneEditorContext context) {
            if (context.layerService().getLayerEntity(index) != layer.identity.resolve(context)) {
                return false;
            }
            var indices = context.world().getMapper(EntityIndexComponent.class);
            for (var rank : ranks) {
                int id = context.identityRegistry().findByStableId(rank.key());
                var value = id < 0 ? null : indices.getSafe(id, null);
                if (value == null || value.layerIndex != index || value.zIndex != rank.z) {
                    return false;
                }
            }
            return true;
        }

        List<Integer> keys() {
            return ranks.stream().map(Rank::key).toList();
        }
    }

    private final SceneEditorDocument document;
    private final LayerProjection layers;
    private final Map<Integer, Item> originals = new HashMap<>();
    private final Map<Entry, List<Item>> groups = new HashMap<>();
    private final Set<Entry> touched = new HashSet<>();
    private int content;
    private int visits;

    BatchOrder(SceneEditorDocument document, LayerProjection layers) {
        this.document = document;
        this.layers = layers;
        var context = document.context();
        var world = context.world();
        var ids = context.identityRegistry();
        var indexed = new IntArray();
        ids.collectIndexedEntityIds(indexed);
        for (int i = 0; i < indexed.size; i++) {
            int id = indexed.get(i);
            if (world.getMapper(LayerComponent.class).has(id)) {
                continue;
            }
            count();
            var index = world.getMapper(EntityIndexComponent.class).getSafe(id, null);
            if (index == null || world.getMapper(PhysicsJointComponent.class).has(id)
                    || world.getMapper(GameObjectMemberComponent.class).has(id)) {
                continue;
            }
            int stable = ids.getStableId(id);
            var layer = layers.get(Key.of(context, context.layerService().getLayerEntity(index.layerIndex)));
            var item = new Item(() -> stable, id, layer, index.zIndex);
            originals.put(stable, item);
            group(layer).add(item);
        }
    }

    private void count() {
        if (++content > DuplicationLimits.MAX_CONTENT) {
            throw new Invalid("CONTENT_LIMIT");
        }
    }

    private List<Item> group(Entry layer) {
        return groups.computeIfAbsent(layer, ignored -> new ArrayList<>());
    }

    private List<Item> sorted(Entry layer) {
        var items = group(layer);
        visits += items.size();
        if (visits > DuplicationLimits.MAX_CONTENT) {
            throw new Invalid("CONTENT_LIMIT");
        }
        items.sort((a, b) -> LayerLogicalOrderService.compareTopToBottom(a.tie, a.z, b.tie, b.z));
        return items;
    }

    Item original(int stable) {
        var item = originals.get(stable);
        if (item == null) {
            throw new Invalid("UNSUPPORTED_TARGET");
        }
        return item;
    }

    Item copy(Item source, IntSupplier binding, int order, int z) {
        count();
        var item = new Item(binding, (long) Integer.MAX_VALUE + order, source.layer, z);
        group(item.layer).add(item);
        return item;
    }

    Transfer plan(int operation, Item item, LayerProjection.Ref target, int template, Projection pose,
                  List<AtomicCommand.Step> steps) {
        var source = item.layer;
        var destination = layers.get(target);
        destination.writable();
        var from = sorted(source);
        int rank = from.indexOf(item);
        int previous = item.z;
        if (source == destination) {
            return new Transfer(source.ref, target, source.index, source.index, rank, rank, previous, previous);
        }
        var context = document.context();
        try {
            SpatialActorAdmission.requireMoveDestination(context.world(),
                    context.identityRegistry().findByStableId(template), -1,
                    layers.originalIndex(destination.index), new IntMap<>());
        } catch (IllegalArgumentException refused) {
            throw new Invalid("MOVE_REJECTED");
        }
        touched.add(source);
        touched.add(destination);
        var to = sorted(destination);
        var before = List.of(Group.capture(source, from), Group.capture(destination, to));
        from.remove(rank);
        int front = to.isEmpty() ? -1 : to.getFirst().z;
        to.addFirst(item);
        item.layer = destination;
        for (int i = 0; i < to.size(); i++) {
            var next = to.get(i);
            next.z = ItemMovePreparation.frontTransferZ(front, to.size(), i, next.z);
        }
        var after = List.of(Group.capture(source, from), Group.capture(destination, to));
        steps.add(new Move(document, operation, item.stable, pose, before, after));
        return new Transfer(source.ref, target, source.index, destination.index, rank, 0, previous, item.z);
    }

    Map<Integer, LayerProjection.Root> neighbours() {
        var context = document.context();
        var result = new HashMap<Integer, LayerProjection.Root>();
        for (var layer : touched) {
            for (var item : group(layer)) {
                int stable = item.stable.getAsInt();
                int id = context.identityRegistry().findByStableId(stable);
                long history = context.historyManager().historyIds().historyIdOfEntity(id);
                result.put(stable, new LayerProjection.Root(history, layer.index, item.z));
            }
        }
        return Map.copyOf(result);
    }

    private static final class Move implements AtomicCommand.Step {
        private final SceneEditorDocument document;
        private final int operation;
        private final IntSupplier subject;
        private final Projection pose;
        private final List<Group> before;
        private final List<Group> after;
        private MoveItemsCommand command;
        private long history;

        Move(SceneEditorDocument document, int operation, IntSupplier subject, Projection pose,
             List<Group> before, List<Group> after) {
            this.document = document;
            this.operation = operation;
            this.subject = subject;
            this.pose = pose;
            this.before = before;
            this.after = after;
        }

        @Override
        public int index() {
            return operation;
        }

        @Override
        public boolean matches(boolean applied) {
            var context = document.context();
            int id = context.identityRegistry().findByStableId(subject.getAsInt());
            return id >= 0 && pose.sameAs(context.entityProperties().target(id).snapshot())
                    && (applied ? after : before).stream().allMatch(g -> g.matches(context));
        }

        @Override
        public Command command() {
            if (command == null) {
                int destination = after.getLast().layer.identity.stable();
                var result = ItemMovePreparation.prepare(document, List.of(subject.getAsInt()),
                        new ItemMovePreparation.Destination(document, destination, 0, 0));
                if (!result.accepted() || !predicted(result.move())) {
                    throw new IllegalStateException("Native transfer differs from the projected order.");
                }
                var context = document.context();
                int id = context.identityRegistry().findByStableId(subject.getAsInt());
                history = context.historyManager().historyIds().historyIdOfEntity(id);
                command = result.move().command();
            }
            return command;
        }

        @Override
        public boolean repair(boolean applied) {
            var context = document.context();
            int id = context.identityRegistry().findByStableId(subject.getAsInt());
            var ids = context.historyManager().historyIds();
            if (command == null || id < 0 || ids.historyIdOfEntity(id) != history
                    || history > 0 && ids.entityOfHistoryId(history) != id) {
                return false;
            }
            return command.restoreTransfer(applied);
        }

        private boolean predicted(ItemMovePreparation.Prepared move) {
            var orders = new ArrayList<ItemMovePreparation.Order>();
            var changed = new HashMap<Integer, Integer>();
            var old = new HashMap<Integer, Integer>();
            for (int i = 0; i < before.size(); i++) {
                var group = before.get(i);
                orders.add(new ItemMovePreparation.Order(new ItemMovePreparation.Group(group.layer.identity.stable(), 0),
                        group.keys(), after.get(i).keys()));
                for (var rank : group.ranks) {
                    old.put(rank.key(), rank.z);
                }
            }
            for (var rank : after.getLast().ranks) {
                if (rank.key() == subject.getAsInt() || rank.z != old.get(rank.key())) {
                    changed.put(rank.key(), rank.z);
                }
            }
            if (!orders.equals(move.orders()) || move.changes().size() != changed.size()) {
                return false;
            }
            for (var change : move.changes()) {
                var state = change.after();
                Integer z = changed.remove(state.stableId());
                if (z == null || z != state.z() || state.storedLayer() != after.getLast().index
                        || !change.before().pose().equals(state.pose()) || state.parentStableId() != 0) {
                    return false;
                }
            }
            return changed.isEmpty();
        }
    }
}
