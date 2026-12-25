package games.pixscape.studio.history.commands;

import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.PixscapeIdentityComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.studio.event.Notifications;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationResult;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService.PreparedCreation;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Native graph creators as individual steps of the caller's transaction. */
public final class GraphCreation implements AtomicCommand.Completion {
    private final SceneEditorContext context;
    private final long generation;
    private final int operation;
    private final List<Node> nodes;
    private Supplier<PreparedCreation> prepare;
    private PreparedCreation creation;
    private final Consumer<EntityGraphInstantiationResult> bind;

    public GraphCreation(SceneEditorContext context, int operation, int count,
                         Supplier<PreparedCreation> prepare, Consumer<EntityGraphInstantiationResult> bind) {
        this.context = context;
        generation = context.generation();
        this.operation = operation;
        this.prepare = prepare;
        this.bind = bind;
        nodes = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            nodes.add(new Node(i));
        }
    }

    public List<? extends AtomicCommand.Step> steps() {
        return nodes;
    }

    public boolean detached(int id) {
        for (var node : nodes) {
            if (node.detached == id) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void settle(boolean undo) {
        if (undo) {
            context.selectionService().reconcileActiveSelection(retireDetached());
        }
    }

    private IntSet retireDetached() {
        var removed = new IntSet();
        for (var node : nodes) {
            if (node.detached >= 0) {
                if (!node.ownsDetached()) {
                    throw new IllegalStateException("Detached creation no longer belongs to this graph");
                }
                removed.add(node.detached);
                context.world().delete(node.detached);
                node.detached = -1;
            }
        }
        return removed;
    }

    @Override
    public void finish(boolean committed, boolean undo, boolean first) {
        if (!committed) {
            var removed = retireDetached();
            // An interrupted inverse can leave a creation live or a deletion detached.
            // Reconcile only those survivors. Never replay a creation or its callback.
            if (undo && removed.size > 0) {
                context.selectionService().reconcileActiveSelection(removed);
                context.queueGraphVisuals();
            } else if (!undo) {
                for (var node : nodes) {
                    if (node.matches(true)) {
                        context.queueGraphVisuals().add(node.creator.liveBinding());
                    }
                }
            }
            return;
        }
        var visuals = context.queueGraphVisuals();
        if (undo) {
            return;
        }
        var notifications = new Notifications();
        for (var node : nodes) {
            int id = node.creator.liveBinding();
            if (creation.afterCommit() != null) {
                notifications.run(() -> {
                    int start = visuals.size;
                    try {
                        creation.afterCommit().accept(id);
                    } catch (Throwable failure) {
                        // A callback can fail before or after enqueueing its own binding.
                        if (visuals.size == start) {
                            visuals.add(id);
                        }
                        throw failure;
                    }
                });
            } else if (context.world().getMapper(AssetRefComponent.class).has(id)
                    || context.world().getMapper(AnimationComponent.class).has(id)) {
                visuals.add(id);
            }
        }
        notifications.check();
    }

    public void expireCopies() {
        var notifications = new Notifications();
        for (var node : nodes) {
            if (context.identityRegistry().findByStableId(node.stable) < 0) {
                notifications.run(() -> context.expireReferences(node.stable));
            }
        }
        notifications.check();
    }

    private final class Node implements AtomicCommand.Step, Command {
        private final int ordinal;
        private CreateEntityCommand creator;
        private int stable = -1;
        private long history = -1;
        // Kept only until this transition commits so failed Undo restores the exact incarnation.
        private int detached = -1;

        Node(int ordinal) {
            this.ordinal = ordinal;
        }

        public int index() {
            return operation;
        }

        public String label() {
            return "Duplicate entity";
        }

        public Command command() {
            if (creation == null) {
                creation = prepare.get();
                prepare = null;
                for (var node : nodes) {
                    node.creator = creation.creator(node.ordinal);
                }
            }
            return this;
        }

        public boolean matches(boolean applied) {
            int id = creator == null ? -1 : creator.liveBinding();
            var registry = context.identityRegistry();
            if (!applied) {
                return id < 0 && (stable < 0 || registry.findByStableId(stable) < 0);
            }
            return id >= 0 && registry.getStableId(id) == stable && registry.findByStableId(stable) == id
                    && context.historyManager().historyIds().historyIdOfEntity(id) == history;
        }

        private boolean ownsDetached() {
            if (context.generation() != generation || detached < 0 || detached != creator.getCreatedEntityId()
                    || !context.world().getEntityManager().isActive(detached)) {
                return false;
            }
            var identity = context.world().getMapper(PixscapeIdentityComponent.class).getSafe(detached, null);
            var ids = context.historyManager().historyIds();
            return identity != null && identity.stableId == stable && history > 0
                    && context.identityRegistry().findByStableId(stable) < 0
                    && ids.entityOfHistoryId(history) < 0 && ids.historyIdOfEntity(detached) < 0;
        }

        @Override
        public boolean repair(boolean applied) {
            // Keep the actual instance, including any links. Never invoke the initializer or bind callback.
            if (context.generation() != generation || creator == null || stable <= 0 || history <= 0) {
                return false;
            }
            if (detached >= 0) {
                if (!ownsDetached()) {
                    return false;
                }
                if (applied) {
                    attach();
                }
            } else {
                if (!matches(true) || creator.getCreatedEntityId() != creator.liveBinding()) {
                    return false;
                }
                if (!applied) {
                    detach();
                }
            }
            return true;
        }

        private void attach() {
            context.historyManager().historyIds().bind(detached, history);
            context.identityRegistry().indexEntityImmediately(detached);
            detached = -1;
        }

        public void redo() {
            if (detached >= 0) {
                if (!ownsDetached()) {
                    throw new IllegalStateException("Lost detached graph binding");
                }
                attach();
                return;
            }
            creator.redo();
            if (stable < 0) {
                int id = creator.liveBinding();
                stable = context.identityRegistry().getStableId(id);
                history = context.historyManager().historyIds().historyIdOfEntity(id);
            }
            if (ordinal == nodes.size() - 1) {
                // All endpoints now exist. Native joint remaps only write to these fresh nodes.
                creation.linkJoints();
                bind.accept(creation.result());
            }
        }

        public void undo() {
            detach();
        }

        private void detach() {
            detached = creator.liveBinding();
            IdentityRegistry.unindexEntityImmediately(context.world(), detached);
            context.historyManager().historyIds().unbindEntity(detached);
        }
    }
}