package games.pixscape.studio.ui.modal;

import com.badlogic.gdx.scenes.scene2d.Stage;
import com.kotcrab.vis.ui.util.dialog.Dialogs;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisScrollPane;
import com.kotcrab.vis.ui.widget.VisTable;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.SpatialInsertion;
import games.pixscape.studio.service.entitygraph.EntityGraphInstantiationResult;
import java.util.function.Consumer;
import games.pixscape.studio.history.commands.SpatialLightingTransaction;

import java.util.List;
import java.util.function.BooleanSupplier;

/** One modal per user intent. Only the affirmative button owns a continuation. */
public final class LightingConversionDialog extends StudioDialog {
    private static final String STALE = "The document or the affected objects changed. Please try again.";
    private Runnable accept;

    private LightingConversionDialog(List<String> names, String action, boolean legacy, Runnable accept) {
        super(names.isEmpty() ? "Switch to Legacy lighting" : "Lighting surface conversion");
        this.accept = accept;
        setName("lighting-conversion");
        setModal(true);
        setResizable(false);
        var body = getContentTable();
        body.pad(16, 20, 12, 20);
        body.defaults().left();
        int count = names.size();
        if (count > 0) {
            body.add(new VisLabel(count == 1 ? "Spatial requires Sprite lighting for this visual."
                    : "Spatial requires Sprite lighting for these " + count + " visuals.")).padBottom(10).row();
            var rows = new VisTable();
            rows.top().left();
            for (String name : names) {
                var label = new VisLabel(name);
                label.setWrap(true);
                rows.add(label).left().width(344).pad(4, 12, 4, 0).row();
            }
            var scroll = new VisScrollPane(rows);
            scroll.setName("lighting-conversion-list");
            scroll.setScrollingDisabled(true, false);
            scroll.setFadeScrollBars(false);
            scroll.setOverscroll(false, false);
            body.add(scroll).width(380).height(Math.min(182, rows.getPrefHeight() + 8)).row();
            body.add(new VisLabel(count == 1 ? "This will change its surface from Ground to Sprite."
                    : "Their surfaces will change from Ground to Sprite.")).padTop(10).row();
        }
        if (legacy) {
            var warning = new VisLabel("Adding these lights also requires switching from Forward to Legacy rendering.");
            warning.setWrap(true);
            body.add(warning).width(380).padTop(8).row();
        }
        button("Cancel", false);
        button((count == 0 ? "Switch and " : "Convert and ") + action, true);
        getButtonsTable().padBottom(8);
        closeOnEscape();
    }

    @Override
    protected void result(Object value) {
        Runnable action = accept;
        accept = null;
        if (Boolean.TRUE.equals(value) && action != null) {
            action.run();
        }
    }

    public static void request(Stage stage, List<String> names, String action,
                               BooleanSupplier current, Runnable apply) {
        request(stage, names, action, false, current, apply);
    }

    public static void insert(Stage stage, SpatialInsertion.Intent intent, String action,
                              BooleanSupplier current, Consumer<EntityGraphInstantiationResult> created) {
        request(stage, intent.visuals(), action, intent.legacy(), current,
                () -> created.accept(intent.accept().get()));
    }

    private static void request(Stage stage, List<String> names, String action, boolean legacy,
                                BooleanSupplier current, Runnable apply) {
        if (names.isEmpty() && !legacy) {
            apply.run();
            return;
        }
        if (stage == null) {
            throw new IllegalStateException("A lighting conversion needs confirmation in the active document.");
        }
        new LightingConversionDialog(names, action, legacy, () -> {
            try {
                if (!current.getAsBoolean()) {
                    throw new IllegalStateException(STALE);
                }
                apply.run();
            } catch (IllegalArgumentException | IllegalStateException failure) {
                Dialogs.showOKDialog(stage, "Cannot " + action, failure.getMessage());
            }
        }).show(stage);
    }

    public static void execute(Stage stage, SpatialLightingTransaction change, String action,
                               HistoryManager history, BooleanSupplier current) {
        long revision = history.getMutationRevision();
        request(stage, change.visuals(), action, current, () -> {
            history.execute(change);
            if (history.getMutationRevision() == revision && !change.visuals().isEmpty()) {
                throw new IllegalStateException(STALE);
            }
        });
    }
}
