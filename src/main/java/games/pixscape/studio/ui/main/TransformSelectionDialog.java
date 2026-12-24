package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Input;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisSelectBox;
import com.kotcrab.vis.ui.widget.VisTextField;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.service.EntityPlacementService;
import games.pixscape.studio.service.GroupTransform;
import games.pixscape.studio.service.GroupTransform.Mode;
import games.pixscape.studio.service.GroupTransform.Pivot;
import games.pixscape.studio.service.property.SceneBatch;
import games.pixscape.studio.ui.modal.StudioDialog;

final class TransformSelectionDialog extends StudioDialog {
    private final StudioApplicationAdapter app;
    private final SceneEditorDocument document;
    private final PlacementSelection selection;
    private final VisSelectBox<String> mode = new VisSelectBox<>();
    private final VisSelectBox<String> pivot = new VisSelectBox<>();
    private final VisTextField dx = new VisTextField("0");
    private final VisTextField dy = new VisTextField("0");
    private final VisTextField angle = new VisTextField("0");
    private final VisTextField factor = new VisTextField("1");
    private final VisTextField x = new VisTextField("0");
    private final VisTextField y = new VisTextField("0");
    private final VisLabel error = new VisLabel("");
    private boolean finished;

    TransformSelectionDialog(StudioApplicationAdapter app, SceneEditorDocument document) {
        super("Transform Selection");
        this.app = app;
        this.document = document;
        selection = new PlacementSelection(document);
        setName("transform-selection");
        mode.setItems("Move", "Rotate", "Scale");
        pivot.setItems("Selection bounds center", "World point", "Individual origins");
        ChangeListener update = new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                refresh();
            }
        };
        mode.addListener(update);
        pivot.addListener(update);
        setModal(true);
        addCloseButton();
        button("Cancel", false);
        button("Apply", true);
        key(Input.Keys.ENTER, true);
        key(Input.Keys.ESCAPE, false);
        refresh();
    }

    void open() {
        show(app.getUiStage());
        app.getUiStage().setKeyboardFocus(dx);
        dx.selectAll();
    }

    private void row(String label, Actor input) {
        getContentTable().add(new VisLabel(label)).left().pad(5);
        getContentTable().add(input).width(215).pad(5).row();
    }

    private void refresh() {
        var table = getContentTable();
        table.clearChildren();
        row("Operation", mode);
        if (mode.getSelectedIndex() == 0) {
            row("Delta X (world units)", dx);
            row("Delta Y (world units)", dy);
        } else {
            if (mode.getSelectedIndex() == 1) {
                row("Degrees (+ clockwise)", angle);
            } else {
                row("Factor (1 = 100%)", factor);
            }
            row("Pivot", pivot);
            if (pivot.getSelectedIndex() == 1) {
                row("World X", x);
                row("World Y", y);
            }
        }
        error.setText("");
        error.setWrap(true);
        table.add(error).colspan(2).width(396).pad(5).row();
        pack();
        if (getStage() != null) {
            centerWindow();
        }
    }

    private static double number(VisTextField field) {
        return Double.parseDouble(field.getText().trim().replace(',', '.'));
    }

    private GroupTransform action() {
        if (mode.getSelectedIndex() == 0) {
            return GroupTransform.translate(number(dx), number(dy));
        }
        Pivot kind = switch (pivot.getSelectedIndex()) {
            case 0 -> Pivot.BOUNDS_CENTER;
            case 1 -> Pivot.WORLD_POINT;
            default -> Pivot.INDIVIDUAL;
        };
        boolean rotate = mode.getSelectedIndex() == 1;
        return GroupTransform.around(rotate ? Mode.ROTATE : Mode.SCALE, number(rotate ? angle : factor), kind,
                kind == Pivot.WORLD_POINT ? new GroupTransform.Point(number(x), number(y)) : null);
    }

    @Override
    protected void result(Object answer) {
        if (finished || !Boolean.TRUE.equals(answer)) {
            finished = true;
            return;
        }
        var align = app.getCanvas().getAlignService();
        if (!selection.current(app) || align == null || !align.canEditSelection()) {
            reject("The document or selection changed. Reopen Transform Selection.");
            return;
        }
        try {
            var operation = new SceneBatch.Transform(selection.targets, action());
            new SceneBatch(document.context()).group(selection.revision, operation, align.placement());
            finished = true;
        } catch (NumberFormatException invalid) {
            reject("Enter finite numbers in all visible fields.");
        } catch (SceneBatch.Invalid | EntityPlacementService.Invalid invalid) {
            reject(switch (invalid.getMessage()) {
                case "PHYSICS_LOCKED" -> "Physics prevents this transformation.";
                case "LAYER_LOCKED" -> "A selected layer is locked.";
                case "INVALID_FACTOR", "INVALID_SCALE" -> "Use a positive scale factor within the supported range.";
                case "INVALID_COORDINATES", "UNREPRESENTABLE_TRANSFORM" -> "The values are outside the supported precision.";
                case "PLACEMENT_LIMIT" -> "Select at most 64 objects or reduce the selected hierarchy.";
                case "UNSUPPORTED_REPEAT" -> "Disable Repeat before rotating a hierarchy.";
                default -> "These objects cannot be transformed together. Check the selection and its bounds.";
            });
        } catch (AtomicCommand.Failure failed) {
            finished = true;
            reject("The edit could not be completed. Check the scene before continuing.");
        }
    }

    private void reject(String message) {
        error.setText(message);
        pack();
        cancel();
    }
}
