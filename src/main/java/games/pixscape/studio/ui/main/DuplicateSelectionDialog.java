package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Input;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisTextField;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.history.commands.AtomicCommand;
import games.pixscape.studio.service.ClipboardService;
import games.pixscape.studio.service.entitygraph.SelectionDuplication;
import games.pixscape.studio.ui.modal.StudioDialog;

final class DuplicateSelectionDialog extends StudioDialog {
    private final StudioApplicationAdapter app;
    private final SceneEditorDocument document;
    private final PlacementSelection selection;
    // Keep uncommitted text, including decimal commas, until both offsets can be validated together.
    private final VisTextField dx = new VisTextField(Float.toString(ClipboardService.PASTE_STEP_X));
    private final VisTextField dy = new VisTextField(Float.toString(ClipboardService.PASTE_STEP_Y));
    private final VisLabel error = new VisLabel("");
    private boolean finished;

    DuplicateSelectionDialog(StudioApplicationAdapter app, SceneEditorDocument document) {
        super("Duplicate Selection");
        this.app = app;
        this.document = document;
        selection = new PlacementSelection(document);
        setName("duplicate-selection");
        setModal(true);
        addCloseButton();
        var table = getContentTable();
        table.add(new VisLabel("Offset X (world units)")).left().pad(5);
        table.add(dx).width(180).pad(5).row();
        table.add(new VisLabel("Offset Y (world units)")).left().pad(5);
        table.add(dy).width(180).pad(5).row();
        error.setWrap(true);
        table.add(error).colspan(2).width(360).pad(5).row();
        button("Cancel", false);
        button("Duplicate", true);
        key(Input.Keys.ENTER, true);
        key(Input.Keys.ESCAPE, false);
        pack();
    }

    void open() {
        show(app.getUiStage());
        app.getUiStage().setKeyboardFocus(dx);
        dx.selectAll();
    }

    private static float offset(VisTextField field) {
        float value = Float.parseFloat(field.getText().trim().replace(',', '.'));
        if (!Float.isFinite(value)) {
            throw new NumberFormatException();
        }
        return value;
    }

    @Override
    protected void result(Object answer) {
        if (finished || !Boolean.TRUE.equals(answer)) {
            finished = true;
            return;
        }
        var canvas = app.getCanvas();
        if (!selection.current(app) || canvas.getAlignService() == null || !canvas.getAlignService().canEditSelection()) {
            reject("The document or selection changed. Reopen Duplicate Selection.");
            return;
        }
        var context = document.context();
        var ids = context.selectionService().getSelectionSnapshot();
        try {
            var result = SelectionDuplication.apply(context, selection.revision, ids, offset(dx), offset(dy),
                    canvas.getClipboardService()::prepareDuplicate);
            finished = true;
            context.selectionService().replaceTreeSelectionIfAllowed(result.copies());
        } catch (NumberFormatException invalid) {
            reject("Enter finite numbers for both offsets.");
        } catch (SelectionDuplication.Invalid invalid) {
            reject(switch (invalid.getMessage()) {
                case "FORWARD_LIGHT_LIMIT" -> "The copies exceed the active light limit.";
                case "LAYER_LOCKED" -> "A selected layer is locked.";
                case "COPY_LIMIT" -> "Select up to 32 roots or reduce the size of the hierarchy.";
                case "MEMBER_REQUIRES_ROOT" -> "Select the owning Game Object to duplicate its members.";
                case "INVALID_COORDINATES" -> "The offset is outside the supported range.";
                default -> "These objects cannot be duplicated together.";
            });
        } catch (AtomicCommand.Failure failed) {
            reject("Duplication failed. Check the scene before continuing.");
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            reject("Check assets, Physics and object references outside the selection.");
        }
    }

    private void reject(String message) {
        error.setText(message);
        pack();
        cancel();
    }
}