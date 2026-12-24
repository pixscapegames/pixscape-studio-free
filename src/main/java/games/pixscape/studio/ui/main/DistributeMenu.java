package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Input;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.utils.IntSet;
import com.kotcrab.vis.ui.widget.MenuItem;
import com.kotcrab.vis.ui.widget.PopupMenu;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisTextField;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.AlignService.Operation;
import games.pixscape.studio.service.EntityPlacementService;
import games.pixscape.studio.ui.modal.Dialogs;
import games.pixscape.studio.ui.modal.StudioDialog;

final class DistributeMenu extends MenuItem {
    private final StudioApplicationAdapter app;
    private final PopupMenu menu = new PopupMenu();
    private final MenuItem[] actions = new MenuItem[6];

    DistributeMenu(StudioApplicationAdapter app) {
        super("Distribute");
        this.app = app;
        setSubMenu(menu);
        actions[0] = item("Horizontal centers", Operation.DISTRIBUTE_HORIZONTAL, false);
        actions[1] = item("Vertical centers", Operation.DISTRIBUTE_VERTICAL, false);
        menu.addSeparator();
        actions[2] = item("Horizontal gaps", Operation.SPACE_HORIZONTAL, false);
        actions[3] = item("Vertical gaps", Operation.SPACE_VERTICAL, false);
        menu.addSeparator();
        actions[4] = item("Set horizontal gap…", Operation.SPACE_HORIZONTAL, true);
        actions[5] = item("Set vertical gap…", Operation.SPACE_VERTICAL, true);
        refresh(false);
    }

    private MenuItem item(String label, Operation operation, boolean explicit) {
        var item = new MenuItem(label);
        menu.addItem(item);
        item.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (item.isDisabled() || !(app.getEditorDocumentManager().activeDocument() instanceof SceneEditorDocument doc)
                        || !app.getCanvas().isAttached(doc.context())) {
                    return;
                }
                if (explicit) {
                    new GapDialog(doc, operation).open();
                } else {
                    execute(operation, null);
                }
            }
        });
        return item;
    }

    void refresh(boolean enabled) {
        int count = enabled && app.getEditorDocumentManager().activeDocument() instanceof SceneEditorDocument doc
                && app.getCanvas().isAttached(doc.context())
                ? app.getCanvas().getAlignService().independentCountAfterEcsStep() : 0;
        setDisabled(count < 2);
        for (int i = 0; i < actions.length; i++) {
            actions[i].setDisabled(count < (i < 4 ? 3 : 2));
        }
    }

    private void execute(Operation operation, Double gap) {
        try {
            app.getCanvas().getAlignService().execute(operation, gap);
        } catch (EntityPlacementService.Invalid invalid) {
            String message = invalid.missingSpace == null
                    ? "This placement cannot be represented. Check the selection and coordinates."
                    : "Missing " + invalid.missingSpace + " world units. Use Set "
                    + (operation.horizontal() ? "horizontal" : "vertical") + " gap to move the last object.";
            Dialogs.showOKDialog(app.getUiStage(), "Cannot distribute", message);
        }
    }

    private final class GapDialog extends StudioDialog {
        private final SceneEditorDocument document;
        private final SceneEditorContext context;
        private final long generation;
        private final int attachment;
        private final long revision;
        private final IntSet stableIds = new IntSet();
        private final Operation operation;
        private final VisTextField field = new VisTextField("0");
        private final VisLabel error = new VisLabel("");
        private boolean finished;

        GapDialog(SceneEditorDocument document, Operation operation) {
            super(operation.horizontal() ? "Set horizontal gap" : "Set vertical gap");
            this.document = document;
            this.operation = operation;
            context = document.context();
            generation = context.generation();
            attachment = context.attachCount();
            revision = context.historyManager().getMutationRevision();
            for (int entity : context.selectionService().getSelectionSnapshot().toArray()) {
                stableIds.add(context.identityRegistry().getStableId(entity));
            }
            field.setName("placement-gap");
            getContentTable().defaults().pad(6).left();
            getContentTable().add(new VisLabel("Gap (world units)"));
            getContentTable().add(field).width(160).row();
            getContentTable().add(error).colspan(2).row();
            button("Cancel", false);
            button("Apply", true);
            key(Input.Keys.ENTER, true);
            key(Input.Keys.ESCAPE, false);
            setModal(true);
        }

        void open() {
            show(app.getUiStage());
            app.getUiStage().setKeyboardFocus(field);
            field.selectAll();
        }

        private boolean current() {
            if (document != app.getEditorDocumentManager().activeDocument() || document.isClosed()
                    || !app.getCanvas().isAttached(context) || document.context() != context
                    || generation != context.generation() || attachment != context.attachCount()
                    || revision != context.historyManager().getMutationRevision() || !context.historyManager().isIdle()) {
                return false;
            }
            var selection = context.selectionService().getSelectionSnapshot();
            if (selection.size != stableIds.size || selection.size < 2) {
                return false;
            }
            var registry = context.identityRegistry();
            for (int i = 0; i < selection.size; i++) {
                int entity = selection.get(i);
                int stable = registry.getStableId(entity);
                if (stable <= 0 || !stableIds.contains(stable) || registry.findByStableId(stable) != entity) {
                    return false;
                }
            }
            return true;
        }

        @Override
        protected void result(Object result) {
            if (finished || !Boolean.TRUE.equals(result)) {
                finished = true;
                return;
            }
            double gap;
            try {
                gap = Double.parseDouble(field.getText().trim().replace(',', '.'));
            } catch (NumberFormatException invalid) {
                gap = Double.NaN;
            }
            if (!Double.isFinite(gap) || gap < 0 || gap > Float.MAX_VALUE) {
                error.setText("Enter a finite, nonnegative distance.");
                pack();
                cancel();
                return;
            }
            finished = true;
            if (current()) {
                execute(operation, gap);
            }
        }
    }
}
