package games.pixscape.studio.service;

import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.CompositeCommand;
import games.pixscape.studio.history.commands.EditTransformCommand;
import games.pixscape.studio.history.commands.TransformOp;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.ui.main.WorldCanvas;

import java.util.ArrayList;

/** Toolbar adapter. Explicit placements use the same calculator without touching the selection. */
public final class AlignService {
    public enum Operation {
        LEFT("Align Left"), RIGHT("Align Right"), TOP("Align Top"), BOTTOM("Align Bottom"),
        CENTER_HORIZONTAL("Center Horizontally"), CENTER_VERTICAL("Center Vertically"),
        PACK_HORIZONTAL("Pack Horizontally"), PACK_VERTICAL("Pack Vertically");

        private final String label;

        Operation(String label) {
            this.label = label;
        }

        boolean horizontal() {
            return this == LEFT || this == RIGHT || this == CENTER_HORIZONTAL || this == PACK_HORIZONTAL;
        }

        public boolean packing() {
            return this == PACK_HORIZONTAL || this == PACK_VERTICAL;
        }

        public String label() {
            return label;
        }
    }

    private final WorldCanvas canvas;
    private final World world;
    private final SelectionService selectionService;
    private final HistoryManager historyManager;
    private final EntityPlacementService placement;

    public AlignService(WorldCanvas canvas) {
        this.canvas = canvas;
        world = canvas.getEcsWorld();
        selectionService = canvas.getSelectionService();
        historyManager = canvas.getHistoryManager();
        placement = new EntityPlacementService(world, selectionService, canvas::getDynamicEntityState);
    }

    public EntityPlacementService placement() {
        return placement;
    }

    /**
     * Cold command-time query. Game Object content requires one O(scene identities) membership
     * snapshot; UI refresh must use the explicitly post-ECS reader below instead.
     */
    public boolean isPlacementAvailable() {
        return prepare(selectionService.getSelectionSnapshot(), false) != null;
    }

    /**
     * UI-only boundary: call after hierarchy, geometry and composition have completed their ECS step.
     */
    public boolean isPlacementAvailableAfterEcsStep() {
        return prepare(selectionService.getSelectionSnapshot(), true) != null;
    }

    public void alignLeft() {
        execute(Operation.LEFT);
    }

    public void alignRight() {
        execute(Operation.RIGHT);
    }

    public void alignTop() {
        execute(Operation.TOP);
    }

    public void alignBottom() {
        execute(Operation.BOTTOM);
    }

    public void centerHorizontal() {
        execute(Operation.CENTER_HORIZONTAL);
    }

    public void centerVertical() {
        execute(Operation.CENTER_VERTICAL);
    }

    public void packHorizontal() {
        execute(Operation.PACK_HORIZONTAL);
    }

    public void packVertical() {
        execute(Operation.PACK_VERTICAL);
    }

    public void execute(Operation operation) {
        IntArray selection = selectionService.getSelectionSnapshot();
        var prepared = prepare(selection, false);
        if (prepared == null || operation == null) {
            return;
        }
        EntityPlacementService.Plan plan;
        try {
            plan = EntityPlacementService.plan(prepared, operation);
        } catch (EntityPlacementService.Invalid invalid) {
            return;
        }
        var commands = new ArrayList<Command>();
        for (var move : plan.moves()) {
            commands.add(new EditTransformCommand(world, historyManager.historyIds(),
                    selection.get(move.index()), TransformOp.MOVE, move.before(), move.after()));
        }
        if (!commands.isEmpty()) {
            historyManager.execute(new CompositeCommand(operation.label, commands));
        }
    }

    private EntityPlacementService.Placement prepare(IntArray selection, boolean afterEcsStep) {
        SceneEditorContext context = canvas.getAttachedSceneContext();
        if (context == null || context.world() != world
                || !canvas.getStudioEditingModeService().allowsWorldEditingActions()
                || !selectionService.isEntityEditingContext()
                || selectionService.isTiledMapEditingTargetActive()
                || context.spatialBlockSelectionService().isEditingActive()
                || context.physicsSelectionService().isPhysicsEditingActive()) {
            return null;
        }
        if (selection.size < 2) {
            return null;
        }
        try {
            return placement.prepare(selection, selectionService.getValidFirstSelectedEntityId(),
                    afterEcsStep, Integer.MAX_VALUE);
        } catch (IllegalArgumentException invalidHierarchy) {
            return null;
        }
    }
}
