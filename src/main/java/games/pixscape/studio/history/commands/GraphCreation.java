package games.pixscape.studio.history.commands;

import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationResult;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationService.PreparedCreation;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Native graph creators as individual steps of the caller's transaction. */
public final class GraphCreation {
    private final SceneEditorContext context;
    private final int operation;
    private final List<Node> nodes;
    private Supplier<PreparedCreation> prepare;
    private PreparedCreation creation;
    private final Consumer<EntityGraphInstantiationResult> bind;

    public GraphCreation(SceneEditorContext context, int operation, int count,
                         Supplier<PreparedCreation> prepare, Consumer<EntityGraphInstantiationResult> bind) {
        this.context = context;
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

    public void finish(boolean committed, boolean undo) {
        var removed = new IntSet();
        for (var node : nodes) {
            if (node.detached >= 0) {
                removed.add(node.detached);
                context.world().delete(node.detached);
                node.detached = -1;
            }
        }
        if (!committed) {
            return;
        }
        var visuals = context.queueGraphVisuals();
        if (undo) {
            context.selectionService().reconcileActiveSelection(removed);
        } else {
            for (var node : nodes) {
                int id = node.creator.liveBinding();
                if (creation.afterCommit() != null) {
                    creation.afterCommit().accept(id);
                } else if (context.world().getMapper(AssetRefComponent.class).has(id)
                        || context.world().getMapper(AnimationComponent.class).has(id)) {
                    visuals.add(id);
                }
            }
        }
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

        public void redo() {
            var ids = context.historyManager().historyIds();
            if (detached >= 0) {
                ids.bind(detached, history);
                context.identityRegistry().indexEntityImmediately(detached);
                detached = -1;
                return;
            }
            creator.redo();
            if (stable < 0) {
                int id = creator.liveBinding();
                stable = context.identityRegistry().getStableId(id);
                history = ids.historyIdOfEntity(id);
            }
            if (ordinal == nodes.size() - 1) {
                // All endpoints now exist. Native joint remaps only write to these fresh nodes.
                creation.linkJoints();
                bind.accept(creation.result());
            }
        }

        public void undo() {
            detached = creator.liveBinding();
            IdentityRegistry.unindexEntityImmediately(context.world(), detached);
            context.historyManager().historyIds().unbindEntity(detached);
        }
    }
}