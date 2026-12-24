package games.pixscape.studio.ui.property.entityproperties;

import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.ui.Button;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener;
import com.badlogic.gdx.utils.Array;
import com.kotcrab.vis.ui.VisUI;
import com.kotcrab.vis.ui.widget.*;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetDisplayInfo;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.commands.EditAnimationCommand;
import games.pixscape.studio.service.property.EntityPropertyService.Target;
import games.pixscape.studio.ui.config.CommonLayout;
import games.pixscape.studio.ui.widget.FloatField;

import java.util.function.Consumer;

import static games.pixscape.studio.service.property.AnimationProperties.*;

public final class AnimationPanel extends CollapsibleWidget {
    private final EntityPropertiesContext ctx;
    private final VisTable root = new VisTable(true);
    // Raw VisUI controls are required for stable display-item-to-asset-ID mapping and icon styles.
    private final VisSelectBox<AnimationItem> animationBox = new VisSelectBox<>();
    private final VisSelectBox<String> clipBox = new VisSelectBox<>();
    private final Button addButton = new Button(VisUI.getSkin(), "add");
    private final Button deleteButton = new Button(VisUI.getSkin(), "delete");
    private final FloatField fpsField;
    private final FloatField supportX, supportY;
    private final VisLabel nativeSize = new VisLabel("");
    private final VisCheckBox playingBox = new VisCheckBox("Playing");
    private final VisCheckBox loopBox = new VisCheckBox("Loop");

    private Target target;
    private int entityId = -1;
    private boolean internalRefresh;

    public AnimationPanel(EntityPropertiesContext ctx) {
        this.ctx = ctx;
        setTable(root);
        root.left().top().pad(5);
        root.defaults().top().left();

        fpsField = EntityPropertyBinding.floatField(ctx, () -> target, FPS, 2);
        supportX = EntityPropertyBinding.floatField(ctx, () -> target, SUPPORT_X, 4);
        supportY = EntityPropertyBinding.floatField(ctx, () -> target, SUPPORT_Y, 4);
        animationBox.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (internalRefresh) return;
                AnimationItem selected = animationBox.getSelected();
                if (selected != null) switchAnimation(selected.assetId);
            }
        });
        clipBox.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (internalRefresh) return;
                String selected = clipBox.getSelected();
                if (selected == null) return;
                target.write(CLIP, selected);
                refresh();
            }
        });
        addButton.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                showAddMenu();
            }
        });
        deleteButton.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                deleteActiveAnimation();
            }
        });
        playingBox.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (!internalRefresh) {
                    target.write(PLAYING, playingBox.isChecked());
                    refresh();
                }
            }
        });
        loopBox.addListener(new ChangeListener() {
            @Override
            public void changed(ChangeEvent event, Actor actor) {
                if (!internalRefresh) {
                    target.write(LOOP, loopBox.isChecked());
                    refresh();
                }
            }
        });

        root.add(new VisLabel("Animation:")).width(CommonLayout.LABEL_WIDTH).left();
        root.add(animationBox).width(CommonLayout.FIELD_WIDTH).left();
        root.add(addButton).left();
        root.add(deleteButton).left().row();

        root.add(new VisLabel("Clip:")).width(CommonLayout.LABEL_WIDTH).left();
        root.add(clipBox).width(CommonLayout.FIELD_WIDTH).left().colspan(3).row();

        root.add(new VisLabel("FPS:")).width(CommonLayout.LABEL_WIDTH).left();
        root.add(fpsField).width(CommonLayout.FIELD_WIDTH).left().colspan(3).row();
        root.add(playingBox).left().colspan(4).row();
        root.add(loopBox).left().colspan(4).row();
        root.add(new VisLabel("Reference")).left();
        root.add(nativeSize).colspan(3).left().row();
        root.add(new VisLabel("Support X (px)")).left();
        root.add(supportX).width(CommonLayout.FIELD_WIDTH).colspan(3).row();
        root.add(new VisLabel("Support Y (px)")).left();
        root.add(supportY).width(CommonLayout.FIELD_WIDTH).colspan(3).row();

        EventFlow.i().subscribe(EventFlow.AnimationChanged.class, event -> {
            if (event.entityId() == entityId) refresh();
        });
    }

    public void setEntityId(int entityId) {
        this.entityId = entityId;
        target = ctx.document.entityProperties().target(entityId);
        fpsField.setEntityId(entityId);
        refresh();
    }

    public void refresh() {
        internalRefresh = true;
        try {
            AnimationComponent animation = animation();
            AssetRefComponent assetRef = assetRef();
            boolean valid = animation != null && assetRef != null && target.describe(ASSET).editable();
            supportX.setEntityId(entityId);
            supportY.setEntityId(entityId);
            nativeSize.setText(valid && animation.reference != null
                    ? animation.reference.width + " x " + animation.reference.height + " px" : "");
            animationBox.setDisabled(!valid);
            clipBox.setDisabled(!valid);
            addButton.setDisabled(!valid);
            playingBox.setDisabled(!valid);
            loopBox.setDisabled(!valid);
            if (!valid) {
                animationBox.setItems();
                clipBox.setItems();
                deleteButton.setDisabled(true);
                playingBox.setChecked(false);
                loopBox.setChecked(false);
                return;
            }

            Array<AnimationItem> items = new Array<>();
            AnimationItem selectedItem = null;
            for (var choice : target.choices(ASSET)) {
                int assetId = (Integer) choice.value();
                AnimationItem item = new AnimationItem(choice.label(), assetId);
                items.add(item);
                if (assetId == assetRef.assetId) {
                    selectedItem = item;
                }
            }
            animationBox.setItems(items);
            animationBox.setSelected(selectedItem);
            deleteButton.setDisabled(items.size <= 1);
            refreshClipItems(animation);
            playingBox.setChecked(animation.playing);
            loopBox.setChecked(animation.loop);
            fpsField.refreshFromModel();
        } finally {
            internalRefresh = false;
        }
    }

    private void refreshClipItems(AnimationComponent animation) {
        Array<String> clips = new Array<>();
        for (var choice : target.choices(CLIP)) {
            clips.add((String) choice.value());
        }
        clipBox.setItems(clips);
        clipBox.setSelected(clips.contains(animation.currentClip, false)
                ? animation.currentClip
                : null);
    }

    private void showAddMenu() {
        AnimationComponent animation = animation();
        if (animation == null || getStage() == null) return;
        PopupMenu menu = new PopupMenu();
        int eligible = 0;
        for (AnimationAssetMeta meta : ctx.animationAssets.get()) {
            if (meta == null || meta.id() <= 0 || animation.animationAssetIds.contains(meta.id())) continue;
            MenuItem item = new MenuItem(AssetDisplayInfo.from(meta).displayName());
            item.addListener(new ChangeListener() {
                @Override
                public void changed(ChangeEvent event, Actor actor) {
                    addAnimation(meta);
                }
            });
            menu.addItem(item);
            eligible++;
        }
        if (eligible == 0) {
            MenuItem empty = new MenuItem("No animations available");
            empty.setDisabled(true);
            menu.addItem(empty);
        }
        Vector2 position = addButton.localToStageCoordinates(new Vector2(0f, 0f));
        menu.showMenu(getStage(), position.x, position.y);
    }

    private void addAnimation(AnimationAssetMeta meta) {
        AnimationComponent animation = animation();
        if (animation == null || meta == null || animation.animationAssetIds.contains(meta.id())) return;
        executeMutation(after -> {
            after.animationAssetIds.add(meta.id());
            initializeFromAsset(after, meta);
        });
    }

    private void switchAnimation(int assetId) {
        target.write(ASSET, assetId);
        refresh();
    }

    private void deleteActiveAnimation() {
        AnimationComponent animation = animation();
        AssetRefComponent assetRef = assetRef();
        if (animation == null || assetRef == null || animation.animationAssetIds.size <= 1) return;
        int removedId = assetRef.assetId;
        executeMutation(after -> {
            after.animationAssetIds.removeValue(removedId);
            int replacementId = after.animationAssetIds.first();
            AnimationAssetMeta replacement = animationMeta(replacementId);
            if (replacement == null) {
                throw new IllegalStateException("Remaining Animation asset is missing: " + replacementId);
            }
            initializeFromAsset(after, replacement);
        });
    }

    private void executeMutation(Consumer<EditAnimationCommand.Snapshot> mutation) {
        AnimationComponent animation = animation();
        AssetRefComponent assetRef = assetRef();
        if (animation == null || assetRef == null) return;
        EditAnimationCommand.Snapshot before = EditAnimationCommand.Snapshot.capture(animation, assetRef);
        EditAnimationCommand.Snapshot after = before.copy();
        mutation.accept(after);
        EditAnimationCommand command = new EditAnimationCommand(
                ctx.world,
                ctx.history.historyIds(),
                entityId,
                before,
                after,
                ctx.refreshAnimationPreview,
                ctx.markCurrentSceneSaveRequired
        );
        ctx.history.execute(command);
        refresh();
    }

    private AnimationComponent animation() {
        return entityId >= 0 && ctx.world.getEntityManager().isActive(entityId)
                ? ctx.mAnim.getSafe(entityId, null)
                : null;
    }

    private AssetRefComponent assetRef() {
        return entityId >= 0 && ctx.world.getEntityManager().isActive(entityId)
                ? ctx.mSpriteSource.getSafe(entityId, null)
                : null;
    }

    private AnimationAssetMeta animationMeta(int assetId) {
        return ctx.assetMetaLookup.apply(assetId) instanceof AnimationAssetMeta animation
                ? animation
                : null;
    }

    private record AnimationItem(String displayName, int assetId) {
        @Override
        public String toString() {
            return displayName;
        }
    }
}
