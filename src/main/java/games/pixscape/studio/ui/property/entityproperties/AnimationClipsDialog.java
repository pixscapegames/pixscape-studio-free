package games.pixscape.studio.ui.property.entityproperties;

import com.badlogic.gdx.Gdx;
import games.pixscape.studio.service.asset.StudioAssetVisualResolver;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.ui.Button;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.scenes.scene2d.utils.FocusListener;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.ObjectMap;
import com.kotcrab.vis.ui.VisUI;
import com.kotcrab.vis.ui.util.TableUtils;
import com.kotcrab.vis.ui.widget.*;
import com.kotcrab.vis.ui.widget.spinner.IntSpinnerModel;
import com.kotcrab.vis.ui.widget.spinner.Spinner;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AnimationClipMeta;
import games.pixscape.studio.ui.modal.StudioDialog;
import games.pixscape.studio.ui.widget.SimpleFloatField;

import java.util.HashSet;
import java.util.Objects;

public final class AnimationClipsDialog extends StudioDialog {

    private final AnimationAssetMeta animation;
    private final int frameMax;

    private final VisTable listTable = new VisTable(true);
    private final VisScrollPane scroll;
    private final Button addButton;
    private final SimpleFloatField fpsField = new SimpleFloatField();
    private float editedFps;

    private final Runnable onApplied;

    private final Array<Row> rows = new Array<>();
    private final AnimationAnchorPreview preview = new AnimationAnchorPreview();

    public AnimationClipsDialog withFrames(StudioAssetVisualResolver resolver, Array<AnimationAssetMeta> assets) {
        if (preview.bind(resolver, animation.id(), assets)) {
            getContentTable().row();
            getContentTable().add(preview).growX();
            pack();
            centerWindow();
        }
        return this;
    }

    public AnimationClipsDialog(AnimationAssetMeta animation, Runnable onApplied) {
        this(animation, onApplied, -1);
    }

    public AnimationClipsDialog(AnimationAssetMeta animation, Runnable onApplied, int frameMaxOverride) {
        super("Edit Animation Clips");
        this.animation = Objects.requireNonNull(animation, "animation");
        this.onApplied = onApplied;
        this.editedFps = animation.fps > 0f ? animation.fps : 12f;
        fpsField.bind(() -> editedFps, value -> editedFps = Math.max(0.1f, value));

        int max = 0;
        if (animation.clips != null) {
            for (ObjectMap.Entry<String, AnimationClipMeta> e : animation.clips) {
                if (e == null || e.value == null) continue;
                max = Math.max(max, Math.max(e.value.start, e.value.end));
            }
        }
        this.frameMax = Math.max(0, frameMaxOverride >= 0 ? frameMaxOverride : max);

        TableUtils.setSpacingDefaults(this);
        setModal(true);
        setResizable(true);

        scroll = new VisScrollPane(listTable);
        scroll.setFadeScrollBars(false);

        addButton = new Button(VisUI.getSkin(), "add");
        installTooltip(addButton, "Add clip");
        addButton.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                Row row = addRow("clip" + (rows.size + 1), 0, frameMax, false);
                refreshList();
                preview.select(row);
                focusAndRevealRow(row);
            }
        });

        buildUi();
        loadFromAsset();

        button("OK", true);
        button("Cancel", false);

        pack();
        centerWindow();
    }

    private void buildUi() {
        VisTable root = new VisTable(true);

        // Header
        root.add(new VisLabel("Frame range: 0 .. " + frameMax)).left().row();
        VisTable fpsRow = new VisTable(true);
        fpsRow.add(new VisLabel("Default FPS:"));
        fpsRow.add(fpsField).width(100f);
        root.add(fpsRow).left().row();

        // List
        root.add(scroll).grow().minHeight(220).row();

        getContentTable().add(root).grow();
    }

    private void loadFromAsset() {
        rows.clear();
        if (animation.clips != null) {
            for (ObjectMap.Entry<String, AnimationClipMeta> e : animation.clips) {
                String name = e.key;
                AnimationClipMeta c = e.value;
                if (name == null || name.isBlank() || c == null) continue;
                Row row = addRow(name, c.start, c.end, c.flipX);
                row.clip = c.copy();
                row.originalName = name;
            }
        }
        if (rows.size == 0) {
            addRow("default", 0, frameMax, false);
        }
        refreshList();
        Row selected = rows.first();
        for (Row row : rows) {
            if (Objects.equals(row.originalName, animation.currentClip)) {
                selected = row;
            }
        }
        preview.select(selected);
    }

    private Row addRow(String name, int start, int end, boolean flipX) {
        Row r = new Row(frameMax);
        r.nameField.setText(name != null ? name : "");
        r.startModel.setValue(clamp(start));
        r.endModel.setValue(clamp(end));
        r.flipBox.setChecked(flipX);
        r.previewButton.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                preview.select(r);
            }
        });
        r.nameField.addListener(new FocusListener() {
            @Override
            public void keyboardFocusChanged(FocusEvent event, Actor actor, boolean focused) {
                if (!focused) refreshList();
            }
        });
        ChangeListener rangeChanged = new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                preview.select(r);
                refreshList();
            }
        };
        r.flipBox.addListener(rangeChanged);
        r.startSpinner.addListener(rangeChanged);
        r.endSpinner.addListener(rangeChanged);
        installTooltip(r.removeButton, "Delete clip");
        r.removeButton.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                rows.removeValue(r, true);
                preview.clearHistory();
                if (rows.size == 0) {
                    addRow("default", 0, frameMax, false);
                }
                preview.select(rows.first());
                refreshList();
            }
        });
        rows.add(r);
        return r;
    }

    private void refreshList() {
        listTable.clear();

        // table header
        listTable.add(new VisLabel("Name")).left().pad(2);
        listTable.add(new VisLabel("Start")).left().pad(2);
        listTable.add(new VisLabel("End")).left().pad(2);
        listTable.add(new VisLabel("Source")).left().pad(2);
        listTable.add(new VisLabel("Flip")).left().pad(2);
        listTable.add(new VisLabel("")).right().pad(2).row();

        Array<Row> displayRows = new Array<>(rows);
        displayRows.sort((a, b) -> {
            int byStart = Integer.compare(a.startModel.getValue(), b.startModel.getValue());
            if (byStart != 0) return byStart;
            int byEnd = Integer.compare(a.endModel.getValue(), b.endModel.getValue());
            return byEnd != 0 ? byEnd : a.nameField.getText().compareTo(b.nameField.getText());
        });
        for (Row r : displayRows) {
            listTable.add(r.nameField).growX().pad(2);
            listTable.add(r.startSpinner).width(110).pad(2);
            listTable.add(r.endSpinner).width(110).pad(2);
            listTable.add(r.previewButton).pad(2);
            listTable.add(r.flipBox).center().pad(2);
            listTable.add(r.removeButton).right().pad(2).row();
        }

        listTable.add().colspan(5).expandX();
        listTable.add(addButton).right().pad(2).row();

        listTable.invalidateHierarchy();
    }

    private void focusAndRevealRow(Row row) {
        Runnable reveal = () -> {
            listTable.validate();
            scroll.validate();
            scroll.scrollTo(row.nameField.getX(), row.nameField.getY(),
                    row.nameField.getWidth(), row.nameField.getHeight(), false, false);
            scroll.updateVisualScroll();
            if (getStage() != null) getStage().setKeyboardFocus(row.nameField);
        };
        if (Gdx.app == null) {
            reveal.run();
        } else {
            Gdx.app.postRunnable(reveal);
        }
    }

    private static void installTooltip(Actor target, String text) {
        Tooltip tooltip = new Tooltip.Builder(text).target(target).build();
        tooltip.setAppearDelayTime(0f);
    }

    @Override
    protected void result(Object object) {
        boolean ok = Boolean.TRUE.equals(object);
        if (ok) {
            preview.commit();
            fpsField.commit();
            applyToAsset();
            if (onApplied != null) onApplied.run();
        }
        super.result(object);
    }

    private void applyToAsset() {
        animation.fps = editedFps;
        if (animation.clips == null) animation.clips = new ObjectMap<>();
        animation.clips.clear();

        String previousDefault = animation.currentClip;
        animation.renamedClips.clear();
        HashSet<String> used = new HashSet<>();

        for (int i = 0; i < rows.size; i++) {
            Row r = rows.get(i);

            String rawName = r.nameField.getText();
            String name = normalizeName(rawName);
            if (name == null) continue;

            // unique
            if (used.contains(name)) continue;
            used.add(name);

            int start = clamp(r.startModel.getValue());
            int end = clamp(r.endModel.getValue());

            AnimationClipMeta clip = r.clip.copy();
            clip.start = start;
            clip.end = end;
            if (r.originalName != null && !name.equals(r.originalName)) {
                animation.renamedClips.put(r.originalName, name);
            }
            if (r.originalName != null && r.originalName.equals(previousDefault)) {
                animation.currentClip = name;
            }
            clip.flipX = r.flipBox.isChecked();
            animation.clips.put(name, clip);
        }

        // Guarantee at least one clip
        if (animation.clips.size == 0) {
            animation.clips.put("default", new AnimationClipMeta(0, frameMax));
            animation.currentClip = "default";
        } else {
            // currentClip must exist
            if (animation.currentClip == null || animation.currentClip.isBlank()
                    || !animation.clips.containsKey(animation.currentClip)) {
                Array<String> names = new Array<>();
                for (String name : animation.clips.keys()) names.add(name);
                names.sort();
                animation.currentClip = names.first();
            }
        }
    }

    private int clamp(int v) {
        if (v < 0) return 0;
        return Math.min(v, frameMax);
    }

    private static String normalizeName(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        // no internal spaces (optional but convenient)
        s = s.replace(" ", "");
        return s;
    }

    // ---- row struct ----
    static final class Row {
        String originalName;
        AnimationClipMeta clip = new AnimationClipMeta();
        final VisTextButton previewButton = new VisTextButton("Anchor");
        final VisTextField nameField = new VisTextField();

        final IntSpinnerModel startModel;
        final IntSpinnerModel endModel;

        final Spinner startSpinner;
        final Spinner endSpinner;
        final VisCheckBox flipBox;
        final Button removeButton;

        Row(int frameMax) {
            nameField.setMessageText("clip");

            startModel = new IntSpinnerModel(0, 0, frameMax, 1);
            endModel = new IntSpinnerModel(frameMax, 0, frameMax, 1);

            startSpinner = new Spinner("", startModel);
            endSpinner = new Spinner("", endModel);
            flipBox = new VisCheckBox("");
            removeButton = new Button(VisUI.getSkin(), "delete");
        }
    }
}
