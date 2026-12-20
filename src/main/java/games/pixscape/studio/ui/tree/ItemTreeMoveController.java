package games.pixscape.studio.ui.tree;

import com.badlogic.gdx.Input;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.scenes.scene2d.*;
import com.badlogic.gdx.scenes.scene2d.ui.Button;
import com.badlogic.gdx.scenes.scene2d.utils.ClickListener;
import com.badlogic.gdx.scenes.scene2d.utils.DragListener;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisScrollPane;
import com.kotcrab.vis.ui.widget.VisTable;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.history.commands.ItemMovePreparation;
import games.pixscape.studio.history.commands.SpatialLightingTransaction;
import games.pixscape.studio.ui.modal.LightingConversionDialog;
import games.pixscape.studio.ui.main.StudioApplicationAdapter;

import java.util.*;

/**
 * Items-only gesture ownership. Business compatibility and normalization belong to preparation.
 */
final class ItemTreeMoveController {
    private enum Zone {
        BEFORE, INSIDE, AFTER
    }

    private record Hover(EntityNode node, Zone zone, ItemMovePreparation.Prepared move, String message) {
        boolean matches(EntityNode other, Zone position) {
            return node == other && zone == position;
        }
    }

    private final StudioApplicationAdapter app;
    private final ItemMoveTree tree;
    private final VisScrollPane scroll;
    private final VisLabel feedback;
    private final Vector2 pointer = new Vector2(), local = new Vector2();
    private final Map<Integer, EntityNode> nodes = new HashMap<>();
    private SceneEditorDocument document;
    private Stage stage;
    private long revision, generation;
    private List<Integer> sources;
    // A refused hover can leave a projection on screen, but never a command to execute.
    private Hover candidate, displayed;
    private ItemMovePreparation.Prepared prepared;
    private EntityNode pressed;
    private float lastY = Float.NaN, lastScroll, projectedY;
    private float viewportWidth, viewportHeight;
    private final InputListener escape = new InputListener() {
        @Override
        public boolean keyDown(InputEvent event, int keycode) {
            if (document == null || keycode != Input.Keys.ESCAPE) return false;
            cancel();
            event.stop();
            return true;
        }
    };

    ItemTreeMoveController(StudioApplicationAdapter app, ItemMoveTree tree, VisScrollPane scroll, VisLabel feedback) {
        this.app = app;
        this.tree = tree;
        this.scroll = scroll;
        this.feedback = feedback;
        tree.addCaptureListener(new DragListener() {
            {
                setTapSquareSize(4);
            }

            @Override
            public boolean touchDown(InputEvent event, float x, float y, int p, int button) {
                pressed = tree.getNodeAt(y);
                if (p != 0 || button != Input.Buttons.LEFT || !movable(pressed)
                        || x < pressed.getActor().getX() || !(app.getEditorDocumentManager().activeDocument() instanceof SceneEditorDocument)
                        || !app.getCanvas().getStudioEditingModeService().allowsWorldEditingActions()) return false;
                for (Actor a = event.getTarget(); a != null && a != tree; a = a.getParent())
                    if (a instanceof Button) return false;
                return super.touchDown(event, x, y, p, button);
            }

            @Override
            public void dragStart(InputEvent event, float x, float y, int p) {
                // Tree selection is committed by ClickListener on release, not at press.
                // Cancel all its click activations, including a later cancelled drag.
                for (var listener : tree.getListeners()) if (listener instanceof ClickListener click) click.cancel();
                start(pressed);
            }

            @Override
            public void drag(InputEvent event, float x, float y, int p) {
                pointer.set(event.getStageX(), event.getStageY());
                update(0);
            }

            @Override
            public void dragStop(InputEvent event, float x, float y, int p) {
                if (document == null || event.isTouchFocusCancel()) {
                    ItemTreeMoveController.this.cancel();
                    return;
                }
                var visible = displayed;
                pointer.set(event.getStageX(), event.getStageY());
                update(0);
                var plan = prepared;
                var owner = document;
                boolean apply = plan != null && visible != null && plan == visible.move() && valid();
                ItemTreeMoveController.this.cancel();
                // Refuse a stale projection, never replace it with an unseen result at release.
                if (apply && !plan.isNoop()) {
                    var context = owner.context();
                    var selected = context.selectionService().getSelectionSnapshot();
                    int attachment = context.attachCount();
                    try {
                        int parent = plan.destination().parentStableId();
                        if (parent == 0 || !games.pixscape.studio.service.spatial.SpatialActorAdmission
                                .hasFootprintOwner(context.world(), context.identityRegistry().findByStableId(parent))) {
                            context.historyManager().execute(plan.command());
                            return;
                        }
                        var change = SpatialLightingTransaction.move(plan);
                        LightingConversionDialog.execute(app.getUiStage(), change, "move", context.historyManager(),
                                () -> owner == app.getEditorDocumentManager().activeDocument()
                                        && !owner.isClosed() && context.attachCount() == attachment
                                        && selected.equals(context.selectionService().getSelectionSnapshot())
                                        && app.getCanvas().getStudioEditingModeService().allowsWorldEditingActions());
                    } catch (IllegalArgumentException | IllegalStateException failure) {
                        app.getCanvas().showCompositionDiagnostic(failure.getMessage());
                    }
                }
            }
        });
    }

    private static boolean movable(EntityNode node) {
        return node != null && (node.isEntityNode() || node.isTiledMapNode());
    }

    private void start(EntityNode source) {
        cancel();
        if (source == null) {
            return;
        }
        if (!(app.getEditorDocumentManager().activeDocument() instanceof SceneEditorDocument scene)) return;
        feedbackHeight(18);
        document = scene;
        stage = tree.getStage();
        viewportWidth = scroll.getWidth();
        viewportHeight = scroll.getHeight();
        revision = scene.context().historyManager().getMutationRevision();
        generation = scene.context().generation();
        var ids = scene.context().identityRegistry();
        List<Integer> selected = new ArrayList<>();
        if (tree.getSelection().contains(source)) {
            for (EntityNode node : tree.getSelection())
                if (movable(node)) selected.add(ids.getStableId(node.getEntityId()));
        } else {
            selected.add(ids.getStableId(source.getEntityId()));
        }
        sources = List.copyOf(selected);
        for (EntityNode node : tree.getRootNodes()) index(node);
        stage.addCaptureListener(escape);
    }

    private void index(EntityNode node) {
        if (node.isEntityNode() || node.isTiledMapNode() || node.isLayerNode())
            nodes.put(document.context().identityRegistry().getStableId(node.getEntityId()), node);
        for (Object child : node.getChildren()) index((EntityNode) child);
    }

    private boolean valid() {
        if (document == null || document.isClosed() || document.context().isDisposed()
                || document != app.getEditorDocumentManager().activeDocument() || tree.getStage() != stage
                || document.context().generation() != generation
                || document.context().historyManager().getMutationRevision() != revision
                || viewportWidth != scroll.getWidth() || viewportHeight != scroll.getHeight()
                || !app.getCanvas().getStudioEditingModeService().allowsWorldEditingActions()) return false;
        for (Actor a = tree; a != null; a = a.getParent()) if (!a.isVisible()) return false;
        return true;
    }

    void cancel() {
        if (stage != null) stage.removeCaptureListener(escape);
        clearPreview();
        pressed = null;
        document = null;
        stage = null;
        sources = null;
        nodes.clear();
        feedbackHeight(0);
    }

    private void clearPreview() {
        candidate = null;
        displayed = null;
        prepared = null;
        tree.preview(null);
        feedback.setText("");
        lastY = Float.NaN;
    }

    private void feedbackHeight(float height) {
        if (!(feedback.getParent() instanceof VisTable parent)) return;
        var cell = parent.getCell(feedback);
        if (cell.getPrefHeight() == height) return;
        cell.height(height);
        parent.invalidateHierarchy();
        parent.validate();
        scroll.validate();
    }

    void update(float delta) {
        if (document == null) return;
        if (!valid()) {
            cancel();
            return;
        }
        scroll.validate();
        Actor hit = stage.hit(pointer.x, pointer.y, true);
        // The fixed eye column is a sibling over the viewport, not a drop surface.
        if (hit instanceof ItemVisibilityColumn && hit.getParent() == scroll.getParent()) {
            noTarget();
            lastY = Float.NaN;
            return;
        }
        scroll.stageToLocalCoordinates(local.set(pointer));
        float bottom = scroll.getStyle().background == null ? 0 : scroll.getStyle().background.getBottomHeight();
        float height = scroll.getScrollHeight();
        if (hit == null || !(hit == scroll || hit.isDescendantOf(scroll)) || local.x < 0
                || local.x >= scroll.getScrollWidth() || local.y < bottom || local.y > bottom + height) {
            clearPreview();
            return;
        }
        float edge = Math.min(28, height / 3), y = local.y - bottom;
        float speed = y < edge ? 1 - y / edge : y > height - edge ? -(y - height + edge) / edge : 0;
        if (speed != 0 && delta > 0) {
            scroll.setScrollY(scroll.getScrollY() + speed * 240 * Math.min(delta, .05f));
            scroll.updateVisualScroll();
            scroll.layout();
        }
        // Projection changes must not retarget a stationary pointer. Edge scrolling still
        // invalidates this hit test; history/context validity is checked above on every act.
        if (pointer.y == lastY && scroll.getVisualScrollY() == lastScroll) {
            return;
        }
        lastY = pointer.y;
        lastScroll = scroll.getVisualScrollY();
        updateDestination(tree.stageToLocalCoordinates(local.set(pointer)).y);
    }

    private void updateDestination(float y) {
        if (displayed != null) {
            var row = tree.previewRowAt(y);
            if (row == null) {
                noTarget();
            } else if (row.ghost()) {
                // A ghost denotes the displayed slot, not the underlying actor.
                hover(displayed.node(), displayed.zone(), row.top(), y);
            } else {
                hover(row.node(), zone(row.node(), (row.top() - y) / row.height()), row.top(), y);
            }
            return;
        }
        EntityNode node = tree.getNodeAt(y);
        if (node == null) {
            noTarget();
            return;
        }
        float top = node.getActor().getTop();
        hover(node, zone(node, (top - y) / node.getActor().getHeight()), top + tree.getYSpacing() / 2, y);
    }

    private void hover(EntityNode node, Zone zone, float hitTop, float y) {
        if (!node.isLayerNode() && !movable(node)) {
            noTarget();
            return;
        }
        boolean returning = displayed != null && displayed.matches(node, zone);
        if (returning && prepared != null) {
            return;
        }
        // Keep at most one alternative while oscillating across the same boundary.
        // A refusal always revokes the command before applying any spatial tolerance.
        if (candidate == null || !candidate.matches(node, zone)) {
            candidate = resolve(node, zone);
        }
        if (candidate.move() == null) {
            refuse(candidate.message());
            return;
        }
        if (prepared != null && nearDisplayedSlot(y, node.getActor().getHeight() + tree.getYSpacing())) {
            return;
        }
        boolean sameSlot = displayed != null && candidate.move().destination().equals(displayed.move().destination());
        if (returning && !sameSlot) {
            cancel();
            return;
        }
        // Rechecking a retained slot must not replace its original stale-state guards.
        if (sameSlot && prepared != null) {
            return;
        }
        if (!sameSlot) {
            displayed = candidate;
        }
        candidate = null;
        prepared = displayed.move();
        tree.muteGhosts(false);
        feedback.setText(displayed.message());
        if (!sameSlot) {
            showPreview(node, tree.localToStageCoordinates(local.set(0, hitTop)).y);
        }
    }

    private static Zone zone(EntityNode node, float fraction) {
        if (node.isLayerNode() || node.isEntityNode() && fraction >= .25f && fraction <= .75f) {
            return Zone.INSIDE;
        }
        return fraction > .5f ? Zone.AFTER : Zone.BEFORE;
    }

    private boolean nearDisplayedSlot(float y, float height) {
        // Projecting a compact subtree may move a different row under the pointer.
        // Keep the entry point in tree coordinates so scrolling still advances the hit.
        float margin = ItemMoveTree.tolerance(height);
        return Math.abs(y - projectedY) <= margin || inDisplayedSlot(y + margin) || inDisplayedSlot(y - margin);
    }

    private boolean inDisplayedSlot(float y) {
        var row = tree.previewRowAt(y);
        return row != null && (row.ghost() || displayed.matches(row.node(),
                zone(row.node(), (row.top() - y) / row.height())));
    }

    private void noTarget() {
        candidate = null;
        refuse("Drop on an item or layer");
    }

    private void refuse(String message) {
        prepared = null;
        tree.muteGhosts(true);
        feedback.setText(message);
    }

    private Hover resolve(EntityNode node, Zone zone) {
        EntityNode parent = zone == Zone.INSIDE ? node : (EntityNode) node.getParent();
        if (parent == null) {
            return new Hover(node, zone, null, "Drop inside a layer");
        }
        var context = document.context();
        var ids = context.identityRegistry();
        int parentId = parent.isLayerNode() ? 0 : ids.getStableId(parent.getEntityId());
        int layer = parent.isLayerNode() ? parent.getEntityId() : context.layerService().getEffectiveLayerEntity(parent.getEntityId());
        int anchor = zone == Zone.INSIDE ? 0 : ids.getStableId(node.getEntityId());
        var result = ItemMovePreparation.prepareDrop(document, sources, ids.getStableId(layer),
                parentId, anchor, zone == Zone.AFTER);
        String prefix = switch (zone) {
            case INSIDE -> "Inside ";
            case BEFORE -> "Before ";
            case AFTER -> "After ";
        };
        return new Hover(node, zone, result.move(),
                result.accepted() ? prefix + node.getLabel().getText() : result.refusal());
    }

    private void showPreview(EntityNode hit, float hitStageY) {
        int parent = prepared.destination().parentStableId();
        EntityNode destinationParent = nodes.get(parent == 0 ? prepared.destination().layerStableId() : parent);
        // Explicit center hover opens the destination immediately.
        if (!destinationParent.isExpanded()) {
            destinationParent.setExpanded(true);
            tree.invalidate();
            tree.validate();
            scroll.layout();
            lastScroll = scroll.getVisualScrollY();
        }
        projectedY = tree.stageToLocalCoordinates(local.set(pointer)).y;
        List<ItemMoveTree.Row> rows = new ArrayList<>();
        Set<Integer> moving = new HashSet<>(prepared.sources());
        var group = new ItemMovePreparation.Group(parent == 0 ? prepared.destination().layerStableId() : 0, parent);
        var order = prepared.orders().stream().filter(o -> o.group().equals(group)).findFirst().orElseThrow();
        List<Integer> following = order.after().subList(prepared.destination().insertionIndex() + prepared.sources().size(), order.after().size());
        EntityNode anchor = following.isEmpty() ? null : nodes.get(following.getFirst());
        for (EntityNode root : tree.getRootNodes()) {
            project(root, 0, moving, destinationParent, anchor, rows);
        }
        float top = tree.getRootNodes().first().getActor().getTop() + tree.getYSpacing() / 2;
        float bottom = top, anchorTop = top;
        for (var row : rows) {
            if (row.node() == hit) anchorTop = bottom;
            bottom -= row.height();
        }
        EntityNode last = tree.getRootNodes().peek();
        while (last.isExpanded() && last.getChildren().notEmpty()) last = (EntityNode) last.getChildren().peek();
        float contentBottom = last.getActor().getY() - tree.getYSpacing() / 2;
        float desiredTop = tree.stageToLocalCoordinates(local.set(0, hitStageY)).y;
        // Compact sources can remove many descendant rows. Anchor the hovered row instead
        // of pulling it away from the pointer. Use only the space freed within the original
        // content extent: scrolling stays bounded and every remaining row stays reachable.
        top += Math.max(contentBottom - bottom, Math.min(0, desiredTop - anchorTop));
        List<ItemMoveTree.Row> positioned = new ArrayList<>();
        for (var row : rows) {
            positioned.add(new ItemMoveTree.Row(row.node(), row.depth(), row.ghost(), top, row.height()));
            top -= row.height();
        }
        tree.preview(List.copyOf(positioned));
    }

    private void project(EntityNode node, int depth, Set<Integer> moving, EntityNode parent, EntityNode anchor, List<ItemMoveTree.Row> rows) {
        int stable = document.context().identityRegistry().getStableId(node.getEntityId());
        if ((node.isEntityNode() || node.isTiledMapNode()) && moving.contains(stable)) return;
        if (node == anchor) ghosts(depth, rows);
        rows.add(new ItemMoveTree.Row(node, depth, false, 0, node.getActor().getHeight() + tree.getYSpacing()));
        if (node.isExpanded()) for (Object child : node.getChildren())
            project((EntityNode) child, depth + 1, moving, parent, anchor, rows);
        if (node == parent && anchor == null) ghosts(depth + 1, rows);
    }

    private void ghosts(int depth, List<ItemMoveTree.Row> rows) {
        for (int id : prepared.sources()) {
            EntityNode node = nodes.get(id);
            rows.add(new ItemMoveTree.Row(node, depth, true, 0, node.getActor().getHeight() + tree.getYSpacing()));
        }
    }
}
