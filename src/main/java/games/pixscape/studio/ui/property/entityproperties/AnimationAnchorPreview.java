package games.pixscape.studio.ui.property.entityproperties;

import com.badlogic.gdx.Input;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.Batch;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.InputListener;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.utils.Array;
import com.kotcrab.vis.ui.VisUI;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisTable;
import com.kotcrab.vis.ui.widget.VisTextButton;
import games.pixscape.runtime.animation.AnimationGeometry;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AnimationClipMeta;
import games.pixscape.studio.service.asset.StudioAnimationAssets;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;
import games.pixscape.studio.ui.widget.SimpleSelectBox;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.ui.property.entityproperties.AnimationClipsDialog.Row;
import games.pixscape.studio.ui.widget.SimpleFloatField;

import java.util.Objects;

/** Borrowed full frames. A gesture edits the dialog copy only, until OK publishes the asset. */
final class AnimationAnchorPreview extends VisTable {
    private final HistoryManager history = new HistoryManager(100);
    private final VisLabel info = new VisLabel("");
    private final SimpleFloatField xField = new SimpleFloatField().useExactText();
    private final SimpleFloatField yField = new SimpleFloatField().useExactText();
    private StudioAssetVisualResolver resolver;
    private int assetId;
    private Texture current;
    private Row selected;
    private int index;
    private float zoom = .5f;
    private Texture pinned;
    private float pinnedX, pinnedY;
    private boolean pinnedFlip;
    private boolean committing;

    AnimationAnchorPreview() {
        super(true);
        var tools = new VisTable(true);
        tools.add(new VisLabel("Asset anchor (px)   X"));
        tools.add(xField).width(78);
        tools.add(new VisLabel("Y"));
        tools.add(yField).width(78);
        action(tools, "Auto", () -> change(null, null));
        action(tools, "Bottom center", () -> change(frame().getWidth() * .5f, 0f));
        action(tools, "Undo", history::undo);
        action(tools, "Redo", history::redo);
        add(tools).row();
        add(new Canvas()).width(540).height(230).row();
        var controls = new VisTable(true);
        action(controls, "<", () -> step(-1));
        controls.add(info).width(270);
        action(controls, ">", () -> step(1));
        action(controls, "-", () -> setZoom(zoom * .5f));
        action(controls, "+", () -> setZoom(zoom * 2f));
        action(controls, "Pin / clear", this::pin);
        add(controls).row();
        xField.bind(() -> available() ? sourceX() : null, x -> change(x, sourceY()));
        yField.bind(() -> available() ? sourceY() : null, y -> change(sourceX(), y));
    }

    private void action(VisTable table, String text, Runnable task) {
        // A text action is required here for the compact modal toolbar.
        var button = new VisTextButton(text);
        table.add(button);
        button.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (available()) {
                    commit();
                    task.run();
                }
            }
        });
    }

    private record Comparison(String name, int asset, AnimationClipMeta clip) {
        @Override
        public String toString() {
            return name;
        }
    }

    boolean bind(StudioAssetVisualResolver resolver, int assetId, Array<AnimationAssetMeta> assets) {
        this.resolver = resolver;
        this.assetId = assetId;
        loadFrame();
        if (!available()) {
            return false;
        }
        // Build choices once. Borrow just the selected frame from the shared manifest.
        Array<Comparison> choices = new Array<>();
        choices.add(new Comparison("No overlay", 0, null));
        for (AnimationAssetMeta asset : assets) {
            if (asset.isUserVisible()) {
                for (String name : StudioAnimationAssets.orderedClipNames(asset)) {
                    choices.add(new Comparison(asset.logicalPath() + " / " + name, asset.id(), asset.clips.get(name)));
                }
            }
        }
        var comparison = new SimpleSelectBox<Comparison>();
        comparison.setItems(choices);
        comparison.bind(null, choice -> {
            pinned = null;
            if (choice != null && choice.clip != null) {
                var clip = choice.clip;
                var visual = resolver.resolveFrame(choice.asset, null, clip.start);
                if (visual != null) {
                    pinned = visual.texture();
                    pinnedFlip = clip.flipX;
                    pinnedX = AnimationGeometry.anchor(clip.anchorX, pinned.getWidth(), pinnedFlip);
                    pinnedY = AnimationGeometry.anchor(clip.anchorY, pinned.getHeight(), false);
                }
            }
        });
        var compare = new VisTable(true);
        compare.add(new VisLabel("Compare saved clip"));
        compare.add(comparison).width(340);
        add(compare).row();
        return true;
    }

    private void loadFrame() {
        if (resolver != null) {
            var visual = resolver.resolveFrame(assetId, null, index);
            current = visual == null ? null : visual.texture();
            refresh();
        }
    }

    void select(Row row) {
        commit();
        selected = row;
        index = row.startModel.getValue();
        loadFrame();
    }

    void clearHistory() {
        history.clear();
    }

    void commit() {
        if (available()) {
            committing = true;
            try {
                xField.commit();
                yField.commit();
            } finally {
                committing = false;
            }
            refresh();
        }
    }

    private boolean available() {
        return selected != null && current != null;
    }

    private Texture frame() {
        return current;
    }

    private float sourceX() {
        return AnimationGeometry.anchor(selected.clip.anchorX, frame().getWidth(), false);
    }

    private float sourceY() {
        return AnimationGeometry.anchor(selected.clip.anchorY, frame().getHeight(), false);
    }

    private float shownX() {
        return AnimationGeometry.anchor(selected.clip.anchorX, frame().getWidth(), selected.flipBox.isChecked());
    }

    private void refresh() {
        if (available()) {
            info.setText(selected.nameField.getText() + "  #" + index + "  " + frame().getWidth() + " x "
                    + frame().getHeight() + " px  " + (selected.clip.anchorX == null ? "Auto" : "Fixed")
                    + "  " + zoom + "x");
            xField.refresh();
            yField.refresh();
        }
    }

    private void step(int direction) {
        int start = selected.startModel.getValue(), end = selected.endModel.getValue();
        index += start <= end ? direction : -direction;
        if (index < Math.min(start, end) || index > Math.max(start, end)) {
            index = direction > 0 ? start : end;
        }
        loadFrame();
    }

    private void setZoom(float value) {
        zoom = Math.max(.125f, Math.min(4f, value));
        refresh();
    }

    private void pin() {
        pinned = pinned == null ? frame() : null;
        pinnedX = shownX();
        pinnedY = sourceY();
        pinnedFlip = selected.flipBox.isChecked();
    }

    private void change(Float x, Float y) {
        Row row = selected;
        Float oldX = row.clip.anchorX, oldY = row.clip.anchorY;
        if (Objects.equals(x, oldX) && Objects.equals(y, oldY)) {
            return;
        }
        history.execute(new Command() {
            @Override
            public String label() {
                return "Edit clip anchor";
            }

            @Override
            public void redo() {
                apply(x, y);
            }

            @Override
            public void undo() {
                apply(oldX, oldY);
            }

            private void apply(Float px, Float py) {
                row.clip.anchorX = px;
                row.clip.anchorY = py;
                if (selected != row) {
                    selected = row;
                    index = row.startModel.getValue();
                    loadFrame();
                }
                if (!committing) {
                    refresh();
                }
            }
        });
    }

    private final class Canvas extends Actor {
        private int pointer = -1;
        private float dx, dy;

        Canvas() {
            setName("anchorCanvas");
            addListener(new InputListener() {
                @Override
                public boolean touchDown(InputEvent event, float x, float y, int id, int button) {
                    if (!available() || pointer >= 0 || button != Input.Buttons.LEFT) {
                        return false;
                    }
                    commit();
                    pointer = id;
                    move(x, y);
                    return true;
                }

                @Override
                public void touchDragged(InputEvent event, float x, float y, int id) {
                    if (pointer == id) {
                        move(x, y);
                    }
                }

                @Override
                public void touchUp(InputEvent event, float x, float y, int id, int button) {
                    if (pointer != id) {
                        return;
                    }
                    pointer = -1;
                    if (!event.isTouchFocusCancel()) {
                        move(x, y);
                        change(sourceX() + (selected.flipBox.isChecked() ? -dx : dx) / zoom, sourceY() + dy / zoom);
                    }
                    dx = dy = 0;
                }
            });
        }

        private void move(float x, float y) {
            dx = x - getWidth() * .5f;
            dy = y - getHeight() * .5f;
        }

        @Override
        public void draw(Batch batch, float alpha) {
            if (!available()) {
                return;
            }
            batch.flush();
            if (!clipBegin()) {
                return;
            }
            float color = batch.getPackedColor();
            float cx = getX() + getWidth() * .5f, cy = getY() + getHeight() * .5f;
            var white = VisUI.getSkin().getDrawable("white");
            batch.setColor(.13f, .15f, .18f, alpha);
            white.draw(batch, getX(), getY(), getWidth(), getHeight());
            batch.setColor(1f, 1f, 1f, alpha);
            image(batch, frame(), cx - shownX() * zoom, cy - sourceY() * zoom, selected.flipBox.isChecked());
            if (pinned != null) {
                batch.setColor(.35f, .85f, 1f, .45f * alpha);
                image(batch, pinned, cx - pinnedX * zoom, cy - pinnedY * zoom, pinnedFlip);
            }
            batch.setColor(1f, .7f, .12f, alpha);
            white.draw(batch, cx + dx - 10, cy + dy - 1, 21, 2);
            white.draw(batch, cx + dx - 1, cy + dy - 10, 2, 21);
            batch.setPackedColor(color);
            batch.flush();
            clipEnd();
        }

        private void image(Batch batch, Texture texture, float x, float y, boolean flip) {
            batch.draw(texture, x, y, texture.getWidth() * zoom, texture.getHeight() * zoom,
                    flip ? 1f : 0f, 1f, flip ? 0f : 1f, 0f);
        }
    }
}
