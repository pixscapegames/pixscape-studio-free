package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.document.HudDocumentV1;
import games.pixscape.runtime.hud.document.HudNodeKind;
import games.pixscape.studio.service.asset.ImageImportSource.VerifiedImage;

import java.util.ArrayList;
import java.util.List;

/** Explicit authoring intents. Plans retain only immutable values, never the candidate or its resources. */
public sealed interface HudStructureEdit {
    record Create(HudNodeKind kind, String parentId, String cellId, int rows, int columns,
                  VerifiedImage image, List<HudPropertyEdit.Assignment<?>> patch) implements HudStructureEdit {
        public Create {
            if (kind == null || (parentId == null) == (cellId == null)
                    || (kind == HudNodeKind.IMAGE) != (image != null)
                    || (kind == HudNodeKind.TABLE ? rows < 1 || rows > 64 || columns < 1 || columns > 64
                    : rows != 0 || columns != 0)) {
                throw new HudEditRejectedException("Invalid HUD creation parameters.");
            }
            patch = patch.stream().sorted(java.util.Comparator.comparing(a -> a.field().name())).toList();
        }

        String destination(HudDocumentV1 candidate) {
            var owner = cellId == null ? HudLayoutAuthoring.node(candidate, parentId)
                    : HudLayoutAuthoring.tableOwner(candidate, cellId);
            if (owner == null || (owner.table != null) != (cellId != null)) {
                throw new HudEditRejectedException("Expected an explicit HUD destination.");
            }
            return owner.id;
        }

        Change initialize(HudDocumentV1 candidate, String id) {
            if (id == null) {
                throw new HudEditRejectedException("The destination cannot accept a HUD widget.");
            }
            var values = patch.isEmpty() ? List.<HudPropertyEdit.Difference>of()
                    : new HudPropertyEdit(id, false, patch).apply(candidate);
            // Enforce the exact inspection budget, including empty cells, before publication.
            var projection = new HudInspection(candidate);
            if (projection.hierarchy().stream().anyMatch(row -> row.depth() > 128)) {
                throw new HudEditRejectedException("HUD cell nesting limit exceeded.");
            }
            return new Change(projection.node(id), values, false, null);
        }
    }

    record RemovedNode(String id, HudNodeKind kind) {
    }

    record Impact(List<RemovedNode> nodes, int internalCells, int emptyCells,
                  List<HudLayoutAuthoring.LostAction> actions) {
        public Impact {
            nodes = List.copyOf(nodes);
            actions = List.copyOf(actions);
        }
    }

    record Remove(String nodeId) implements HudStructureEdit {
        Change apply(HudDocumentV1 candidate, String selectedNode, String selectedCell) {
            var model = new HudInspection(candidate);
            var target = model.node(nodeId);
            if (target == null || target.parentId() == null || target.result() != null) {
                throw new HudEditRejectedException("Expected a removable HUD child.");
            }
            var nodes = new ArrayList<RemovedNode>();
            int internal = 0;
            int empty = 0;
            boolean fallback = false;
            for (var row : model.subtree(nodeId)) {
                if (row instanceof HudInspection.Cell cell) {
                    internal++;
                    if (cell.contentId() == null) {
                        empty++;
                    }
                    fallback |= cell.id().equals(selectedCell);
                } else if (row instanceof HudInspection.Node child) {
                    checkCapacity(nodes);
                    nodes.add(new RemovedNode(child.id(), child.kind()));
                    fallback |= child.id().equals(selectedNode);
                }
            }
            var actions = new ArrayList<HudLayoutAuthoring.LostAction>();
            String parent = HudLayoutAuthoring.removeChild(candidate, nodeId, action -> {
                checkCapacity(actions);
                actions.add(action);
            });
            if (!target.parentId().equals(parent)) {
                throw new HudEditRejectedException("HUD removal target changed.");
            }
            return new Change(target, List.of(), fallback, new Impact(nodes, internal, empty, actions));
        }

        // Every node and external action must fit its complete response array.
        private static void checkCapacity(List<?> effects) {
            if (effects.size() >= 100) {
                throw new HudEditRejectedException("HUD removal has too many effects to review.");
            }
        }
    }

    record Change(String nodeId, String parentId, String cellId, HudNodeKind kind, int rank,
                  HudInspection.Placement placement, List<HudPropertyEdit.Difference> values, boolean fallback, Impact impact) {
        Change(HudInspection.Node node, List<HudPropertyEdit.Difference> values, boolean fallback, Impact impact) {
            this(node.id(), node.parentId(), node.cellId(), node.kind(), node.rank(),
                    node.layout().placement(), List.copyOf(values), fallback, impact);
        }
    }

    record Plan(HudStructureEdit edit, Change change, long generation, long resources,
                String fingerprint, String inverseFingerprint) {
    }
}
