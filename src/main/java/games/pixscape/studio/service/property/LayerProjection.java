package games.pixscape.studio.service.property;

import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.GameObjectMemberComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.event.Notifications;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.history.commands.ChangeLayerOrderCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.CreateLayerCommand;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.LayerService;
import games.pixscape.studio.service.property.LayerPropertyService.Patch;
import games.pixscape.studio.service.property.LayerPropertyService.State;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntPredicate;
import java.util.stream.Collectors;

/** Bounded, bottom-up scene order for a single cold editor transaction. */
public final class LayerProjection {
    public static final int MAX_LAYERS = 128;

    public sealed interface Ref permits Key, Created {
    }

    public record Key(int stable, long history) implements Ref {
        public static Key of(SceneEditorContext context, int id) {
            if (id < 0) {
                throw new Invalid("INVALID_REFERENCE");
            }
            var key = new Key(context.identityRegistry().getStableId(id),
                    context.historyManager().historyIds().historyIdOfEntity(id));
            if (key.resolve(context) != id) {
                throw new Invalid("INVALID_REFERENCE");
            }
            return key;
        }

        int resolve(SceneEditorContext context) {
            int id = context.identityRegistry().findByStableId(stable);
            return stable > 0 && history > 0 && id >= 0
                    && context.historyManager().historyIds().entityOfHistoryId(history) == id ? id : -1;
        }
    }

    public record Created(int operation) implements Ref {
    }

    public sealed interface Action permits Create, Edit, Reorder {
    }

    public record Create(String name, Ref anchor, boolean above) implements Action {
    }

    public record Edit(Ref layer, Patch patch) implements Action {
    }

    public record Reorder(Ref layer, Ref anchor, boolean above) implements Action {
    }

    public record Change(Ref target, int previousIndex, int index, boolean changed) {
    }

    public record Snapshot(Key key, State state, boolean spatial) {
    }

    public record Root(long history, int index, int z) {
        private boolean matches(SceneEditorContext context, int stable) {
            int id = context.identityRegistry().findByStableId(stable);
            if (id < 0 || context.historyManager().historyIds().historyIdOfEntity(id) != history
                    || context.world().getMapper(GameObjectMemberComponent.class).has(id)) {
                return false;
            }
            var value = context.world().getMapper(EntityIndexComponent.class).getSafe(id, null);
            return value != null && value.layerIndex == index && value.zIndex == z;
        }
    }

    public record Proof(List<Snapshot> before, List<Snapshot> after, Map<Integer, Integer> created,
                        Set<Integer> locks, Map<Integer, Root> neighbours, int representative) {
        public boolean matches(SceneEditorContext context, boolean applied) {
            var order = applied ? after : before;
            var service = context.layerService();
            if (service.count() != order.size()) {
                return false;
            }
            for (int i = 0; i < order.size(); i++) {
                var item = order.get(i);
                int id = item.key.resolve(context);
                if (id < 0 || service.getLayerEntity(i) != id || !item.state.equals(read(context, id))
                        || context.world().getMapper(LayerComponent.class).get(id).spatialEnabled != item.spatial) {
                    return false;
                }
            }
            return !applied || neighbours.entrySet().stream().allMatch(e -> e.getValue().matches(context, e.getKey()));
        }
    }

    static final class Invalid extends IllegalArgumentException {
        Invalid(String code) {
            super(code);
        }
    }

    static final class Entry {
        final Ref ref;
        final boolean spatial;
        Key identity;
        boolean lockedHere;
        State state;
        int index;

        Entry(Ref ref, int index, State state, boolean spatial) {
            this.ref = ref;
            this.index = index;
            this.identity = ref instanceof Key key ? key : null;
            this.state = state;
            this.spatial = spatial;
        }

        void writable() {
            if (state.locked()) {
                throw new Invalid("LAYER_LOCKED");
            }
        }
    }

    private final SceneEditorContext context;
    private final LayerService layers;
    private final IntPredicate detached;
    private final List<Entry> order = new ArrayList<>();
    private final Map<Ref, Entry> entries = new HashMap<>();
    private final List<Snapshot> initial;
    private final List<AtomicCommand.Step> steps;
    private Entry active;
    private Entry firstChanged;
    private Key priorActivation;
    private Entry removedActive;
    private boolean rebound;

    LayerProjection(SceneEditorContext context, List<AtomicCommand.Step> steps, IntPredicate detached) {
        this.detached = detached;
        this.context = context;
        this.steps = steps;
        layers = context.layerService();
        if (layers.count() > MAX_LAYERS) {
            throw new Invalid("LAYER_LIMIT");
        }
        for (int i = 0; i < layers.count(); i++) {
            int id = layers.getLayerEntity(i);
            State state = read(context, id);
            if (state == null || length(state.name()) > 256 || length(state.description()) > 2048) {
                throw new Invalid("UNREPRESENTABLE_LAYER");
            }
            var entry = new Entry(Key.of(context, id), i, state,
                    context.world().getMapper(LayerComponent.class).get(id).spatialEnabled);
            if (entries.put(entry.ref, entry) != null) {
                throw new Invalid("INVALID_REFERENCE");
            }
            order.add(entry);
            if (context.selectionService().getActivelayerId() == id) {
                active = entry;
            }
        }
        initial = snapshots();
    }

    private static int length(String value) {
        return value == null ? 0 : value.length();
    }

    private static State read(SceneEditorContext context, int id) {
        var properties = context.layerProperties();
        return properties.read(properties.target(id));
    }

    private List<Snapshot> snapshots() {
        return order.stream().map(e -> new Snapshot(e.identity, e.state, e.spatial)).toList();
    }

    Entry get(Ref ref) {
        Entry entry = entries.get(ref);
        if (entry == null) {
            throw new Invalid("INVALID_REFERENCE");
        }
        return entry;
    }

    int originalIndex(int projectedIndex) {
        var entry = order.get(projectedIndex);
        return entry.identity == null ? -1 : layers.indexOfLayerEntity(entry.identity.resolve(context));
    }

    private void insert(Entry entry, int index) {
        order.add(index, entry);
        for (int i = 0; i < order.size(); i++) {
            order.get(i).index = i;
        }
    }

    Change plan(int operation, Action action) {
        Entry entry;
        int previous;
        State before;
        if (action instanceof Create create) {
            String name = LayerPropertyService.normalizedName(create.name);
            if (name == null) {
                throw new Invalid("INVALID_NAME");
            }
            if (name.length() > 256 || order.size() >= MAX_LAYERS) {
                throw new Invalid(name.length() > 256 ? "DATA_LIMIT" : "LAYER_LIMIT");
            }
            int index = create.anchor == null ? (active == null ? order.size() : active.index + 1)
                    : LayerService.insertionIndex(-1, get(create.anchor).index, create.above);
            previous = -1;
            before = null;
            entry = new Entry(new Created(operation), index, new State(name, "", true, false, false, 1, 1), false);
            entries.put(entry.ref, entry);
            insert(entry, index);
            active = entry;
        } else if (action instanceof Edit edit) {
            entry = get(edit.layer);
            previous = entry.index;
            before = entry.state;
            var patch = edit.patch;
            if (!Patch.lock(false).equals(patch)) {
                entry.writable();
            }
            if (length(patch.name()) > 256 || length(patch.description()) > 2048) {
                throw new Invalid("DATA_LIMIT");
            }
            var transition = LayerPropertyService.project(before, patch);
            if (transition.state() == null) {
                throw new Invalid(transition.result().name());
            }
            entry.state = transition.state();
            entry.lockedHere = entry.state.locked() && !before.locked();
        } else {
            var reorder = (Reorder) action;
            entry = get(reorder.layer);
            entry.writable();
            previous = entry.index;
            before = entry.state;
            int anchor = get(reorder.anchor).index;
            if (anchor == previous) {
                throw new Invalid("INVALID_ANCHOR");
            }
            int index = LayerService.insertionIndex(previous, anchor, reorder.above);
            order.remove(previous);
            insert(entry, index);
        }
        boolean changed = previous != entry.index || !entry.state.equals(before);
        if (changed) {
            if (firstChanged == null) {
                firstChanged = entry;
            }
            steps.add(new Step(operation, entry, previous, before));
        }
        return new Change(entry.ref, previous, entry.index, changed);
    }

    Proof proof(Map<Integer, Root> neighbours) {
        var created = new HashMap<Integer, Integer>();
        for (var entry : order) {
            if (entry.ref instanceof Created ref) {
                created.put(ref.operation, entry.identity.stable);
            }
        }
        return new Proof(initial, snapshots(), Map.copyOf(created),
                order.stream().filter(e -> e.lockedHere).map(e -> e.identity.stable).collect(Collectors.toUnmodifiableSet()),
                neighbours, firstChanged == null ? -1 : firstChanged.identity.stable);
    }

    void finish(boolean committed, boolean undo) {
        // Failed undo may have recreated a layer under another ECS id. Its observers
        // must see the restored binding only after the transaction discards its events.
        if (committed || !undo) {
            rebound = false;
            removedActive = null;
        }
        if (!committed || active == null || !(active.ref instanceof Created)) {
            return;
        }
        var selection = context.selectionService();
        int current = selection.getActivelayerId();
        if (!undo) {
            priorActivation = current < 0 ? null : Key.of(context, current);
            selection.setActivelayerId(active.identity.resolve(context));
        } else if (layers.indexOfLayerEntity(current) < 0) {
            selection.setActivelayerId(priorActivation == null ? -1 : priorActivation.resolve(context));
        }
    }

    void expireCreatedLayers(Notifications notifications) {
        for (var entry : order) {
            if (entry.ref instanceof Created) {
                notifications.run(() -> context.expireReferences(entry.identity.stable));
            }
        }
    }

    void afterRejection() {
        if (rebound) {
            EventFlow.i().publish(new EventFlow.LayerOrderChanged(EventFlow.tag(this)));
            if (removedActive != null) {
                var selection = context.selectionService();
                selection.setActivelayerId(removedActive.identity.resolve(context));
                if (selection.getSelectionSnapshot().size > 0) {
                    selection.publishCurrentSelection();
                }
            }
        }
        rebound = false;
        removedActive = null;
    }

    private final class Step implements AtomicCommand.Step {
        private final int operation;
        private final Entry entry;
        private final int from;
        private final int to;
        private final State before;
        private final State after;
        private final int count;
        private AtomicCommand.Step edit;
        private Command command;

        Step(int operation, Entry entry, int previous, State before) {
            this.operation = operation;
            this.entry = entry;
            this.from = previous;
            this.before = before;
            this.to = entry.index;
            this.after = entry.state;
            this.count = order.size();
        }

        @Override
        public int index() {
            return operation;
        }

        @Override
        public boolean matches(boolean applied) {
            if (!applied && from < 0) {
                return layers.count() == count - 1 && (entry.identity == null
                        || context.identityRegistry().findByStableId(entry.identity.stable) < 0
                        && context.historyManager().historyIds().entityOfHistoryId(entry.identity.history) < 0);
            }
            if (entry.identity == null || layers.count() != count) {
                return false;
            }
            int id = entry.identity.resolve(context);
            if (id < 0 || id != layers.getLayerEntity(applied ? to : from)
                    || !(applied ? after : before).equals(read(context, id))) {
                return false;
            }
            if (from < 0 && layers.hasRootContent(to, detached)) {
                return false;
            }
            return edit == null || edit.matches(applied);
        }

        @Override
        public boolean repair(boolean applied) {
            return edit != null && entry.identity.resolve(context) >= 0 && edit.repair(applied);
        }

        @Override
        public Command command() {
            if (command == null) {
                if (from < 0) {
                    command = new CreateLayerCommand(layers, to, after.name(), -1, id -> {
                        if (entry.identity == null && id >= 0) {
                            entry.identity = Key.of(context, id);
                        } else if (entry.identity.resolve(context) < 0) {
                            removedActive = entry;
                        } else {
                            rebound = true;
                        }
                    }, context.selectionService()::getActivelayerId);
                } else if (from != to) {
                    command = new ChangeLayerOrderCommand(layers, entry.identity.resolve(context), to);
                } else {
                    edit = context.layerProperties().projectedEdit(operation, entry.identity.resolve(context), before, after);
                    command = edit.command();
                }
            }
            return command;
        }
    }
}