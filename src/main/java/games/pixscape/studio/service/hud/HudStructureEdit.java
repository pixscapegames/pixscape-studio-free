package games.pixscape.studio.service.hud;

import games.pixscape.runtime.hud.document.HudDocumentV1;
import games.pixscape.runtime.hud.document.HudNodeKind;
import games.pixscape.runtime.hud.document.HudNode;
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
            return new Change(inspect(candidate).node(id), values, false, null, null);
        }
    }

    private static HudInspection inspect(HudDocumentV1 candidate) {
        var projection = new HudInspection(candidate);
        if (projection.hierarchy().stream().anyMatch(row -> row.depth() > 128)) {
            throw new HudEditRejectedException("HUD cell nesting limit exceeded.");
        }
        return projection;
    }

    record CellState(String id, HudLayoutAuthoring.CellPosition position, String contentId,
                     HudInspection.Constraints constraints) {
        static CellState of(HudInspection.Cell cell) {
            var position = new HudLayoutAuthoring.CellPosition(cell.parentId(), cell.row(), cell.rank(),
                    cell.column(), cell.colspan());
            return new CellState(cell.id(), position, cell.contentId(), cell.constraints());
        }
    }

    record CellChange(CellState before, CellState after) {
    }

    // The range is stored in row order, regardless of which end was selected first.
    record Range(String anchor, String end) {
        static Range surviving(List<String> range, String anchor, String fallback,
                               java.util.function.Predicate<String> exists) {
            String first = null;
            String last = null;
            for (String id : range) {
                if (exists.test(id)) {
                    if (first == null) {
                        first = id;
                    }
                    last = id;
                }
            }
            if (first == null) {
                return new Range(fallback, fallback);
            }
            return range.getFirst().equals(anchor) ? new Range(first, last) : new Range(last, first);
        }
    }

    record GridImpact(int rowsBefore, int columnsBefore, int rowsAfter, int columnsAfter,
                      List<HudLayoutAuthoring.AddedCell> added, List<CellChange> cells,
                      String nativeChoice, Range fallback) {
        public GridImpact {
            added = List.copyOf(added);
            cells = List.copyOf(cells);
        }
    }

    sealed interface Grid extends HudStructureEdit {
        String cellId();

        String otherId();

        default Change apply(HudDocumentV1 candidate, Plan expected, String selected, List<String> range) {
            var owner = HudLayoutAuthoring.tableOwner(candidate, cellId());
            if (owner == null || owner.table == null) {
                throw new HudEditRejectedException("Expected a table cell.");
            }
            int rows = owner.table.rows.size();
            int columns = owner.table.columns;
            var before = new ArrayList<CellState>();
            for (int row = 0; row < rows; row++) {
                HudLayoutAuthoring.visitRow(owner, row, (position, cell) -> before.add(
                        new CellState(cell.id, position, cell.content == null ? null : cell.content.id,
                                HudInspection.Constraints.of(cell.constraints))));
            }
            var allocation = new HudLayoutAuthoring.CellAllocation(expected == null ? null
                    : expected.change().grid().added());
            String choice = switch (this) {
                case Table table -> table.execute(candidate, allocation);
                case Transfer transfer -> transfer.execute(candidate, owner, null);
            };
            var additions = allocation.finish();
            var projection = inspect(candidate);
            var changes = new ArrayList<CellChange>();
            for (var cell : before) {
                var next = projection.cell(cell.id());
                if (next == null || next.colspan() != cell.position().colspan()
                        || !java.util.Objects.equals(next.contentId(), cell.contentId())) {
                    changes.add(new CellChange(cell, next == null ? null : CellState.of(next)));
                }
            }
            for (var added : additions) {
                changes.add(new CellChange(null, CellState.of(projection.cell(added.id()))));
            }
            Range fallback = range.stream().anyMatch(id -> projection.cell(id) == null)
                    ? Range.surviving(range, selected, choice, id -> projection.cell(id) != null) : null;
            var impact = new GridImpact(rows, columns, owner.table.rows.size(), owner.table.columns,
                    additions, changes, choice, fallback);
            return new Change(projection.node(owner.id), List.of(), fallback != null, null, impact);
        }
    }

    record Table(HudLayoutAuthoring.StructureAction action, String cellId, String otherId,
                 int logicalColumn) implements Grid {
        String execute(HudDocumentV1 candidate, HudLayoutAuthoring.CellAllocation allocation) {
            return HudLayoutAuthoring.editStructure(candidate, action, cellId, otherId, logicalColumn, allocation);
        }
    }

    record Transfer(String cellId, String otherId, boolean swap) implements Grid {
        String execute(HudDocumentV1 candidate, HudNode owner, String dragged) {
            var source = HudLayoutAuthoring.directCell(owner, cellId);
            var destination = HudLayoutAuthoring.directCell(owner, otherId);
            if (source == null || source.content == null || destination == null
                    || dragged != null && !dragged.equals(source.content.id) || swap != (destination.content != null)
                    || !HudLayoutAuthoring.moveCellContent(candidate, owner.id, cellId, source.content.id, otherId)) {
                throw new HudEditRejectedException("Expected matching contents in two different cells of one table.");
            }
            return cellId;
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
            return new Change(target, List.of(), fallback, new Impact(nodes, internal, empty, actions), null);
        }

        // Every node and external action must fit its complete response array.
        private static void checkCapacity(List<?> effects) {
            if (effects.size() >= 100) {
                throw new HudEditRejectedException("HUD removal has too many effects to review.");
            }
        }
    }

    record Change(String nodeId, String parentId, String cellId, HudNodeKind kind, int rank,
                  HudInspection.Placement placement, List<HudPropertyEdit.Difference> values, boolean fallback, Impact impact,
                  GridImpact grid) {
        Change(HudInspection.Node node, List<HudPropertyEdit.Difference> values, boolean fallback, Impact impact, GridImpact grid) {
            this(node.id(), node.parentId(), node.cellId(), node.kind(), node.rank(),
                    node.layout().placement(), List.copyOf(values), fallback, impact, grid);
        }
    }

    record Plan(HudStructureEdit edit, Change change, long generation, long resources,
                String fingerprint, String inverseFingerprint) {
    }
}
