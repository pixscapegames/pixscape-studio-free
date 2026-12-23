package games.pixscape.studio.ui.widget;

import com.badlogic.gdx.graphics.g2d.Batch;
import com.badlogic.gdx.math.Rectangle;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.InputListener;
import com.badlogic.gdx.scenes.scene2d.Touchable;
import com.kotcrab.vis.ui.widget.VisSplitPane;

/**
 * Binary docking split. Only the handle and visible child
 * content participate in hit testing. VisUI still owns rendering and the resize gesture.
 *
 * <p>If the handle cannot fit with positive remaining space, children have zero bounds and
 * this entire split is neither drawn nor hit. The ratio survives until space is available.
 * Any size change cancels this split's gesture: VisUI's private drag origin cannot be rebased.
 * Outer docks can retain one panel's logical size. Other splits keep their native ratio.
 * Use a separate instance for each orientation.</p>
 */
public final class DockSplitPane extends VisSplitPane {
    private final boolean vertical;
    private final Rectangle handle = new Rectangle();
    private final Vector2 childPoint = new Vector2();
    private boolean resizeCancelled;
    private boolean keepSize;
    private boolean firstPanel;
    private boolean sizePending;
    private int panelMin;
    private int otherMin;
    private int desiredSize;
    private boolean manuallySized;
    private int dragStart;
    private boolean dragged;

    {
        // Registered after VisUI's listener: observe only handle presses it accepted.
        // Scene2D owns this focus too, so normal release, removal and cancellation end it.
        addListener(new InputListener() {
            @Override
            public boolean touchDown(InputEvent event, float x, float y, int pointer, int button) {
                if (event.getTarget() != DockSplitPane.this || !event.isHandled()) {
                    return false;
                }
                dragged = false;
                dragStart = panelSize(false);
                return true;
            }

            @Override
            public void touchDragged(InputEvent event, float x, float y, int pointer) {
                if (keepSize) {
                    dragged = true;
                    // VisUI has just updated its ratio. Constrain the preview only.
                    applySize(panelSize(true));
                }
            }

            @Override
            public void touchUp(InputEvent event, float x, float y, int pointer, int button) {
                resizeCancelled = event.isTouchFocusCancel();
                if (dragged && !resizeCancelled && panelSize(false) != dragStart) {
                    desiredSize = panelSize(false);
                    manuallySized = true;
                }
                dragged = false;
            }
        });
    }

    /**
     * Returns whether Scene2D actually cancelled an accepted separator gesture.
     */
    public boolean cancelResize() {
        resizeCancelled = false;
        if (getStage() != null) getStage().cancelTouchFocus(this);
        return resizeCancelled;
    }

    public DockSplitPane(Actor first, Actor second, boolean vertical) {
        super(first, second, vertical);
        this.vertical = vertical;
    }

    public DockSplitPane(Actor first, Actor second, boolean vertical, VisSplitPaneStyle style) {
        super(first, second, vertical, style);
        this.vertical = vertical;
    }

    public void keepPanelSize(boolean firstPanel, int savedSize) {
        this.firstPanel = firstPanel;
        keepSize = true;
        desiredSize = savedSize;
        sizePending = true;
    }

    public void setPanelMinimums(float panel, float other) {
        panelMin = (int) Math.ceil(panel);
        otherMin = (int) Math.ceil(other);
        sizePending = true;
        invalidate();
    }

    public boolean isManuallySized() {
        return manuallySized;
    }

    public int getDesiredSize() {
        return desiredSize;
    }

    private int available() {
        return (int) (vertical ? getHeight() - getStyle().handle.getMinHeight()
                : getWidth() - getStyle().handle.getMinWidth());
    }

    private int panelSize(boolean dragging) {
        int space = available();
        // Recover the pointer position during a drag, otherwise match VisUI's truncation.
        float position = space * getSplit();
        int first = dragging ? Math.round(position) : (int) position;
        return firstPanel ? first : space - first;
    }

    private void applySize(int requested) {
        int space = available();
        if (space <= 0) {
            return;
        }
        // Below the combined minima, share the remaining space without losing the target.
        int size = space < panelMin + otherMin
                ? Math.round(space * (float) panelMin / (panelMin + otherMin))
                : Math.clamp(requested, panelMin, space - otherMin);
        int first = firstPanel ? size : space - size;
        if ((int) (space * getSplit()) != first) {
            // VisUI truncates the first extent. Guard against division rounding down.
            float ratio = (float) first / space;
            setSplitAmount(space * ratio < first ? Math.nextUp(ratio) : ratio);
        }
    }

    private boolean hasSpace() {
        return getWidth() > 0 && getHeight() > 0
                && (vertical ? getHeight() > getStyle().handle.getMinHeight()
                : getWidth() > getStyle().handle.getMinWidth());
    }

    @Override
    public void layout() {
        if (!hasSpace()) {
            handle.set(0, 0, 0, 0);
            for (Actor child : getChildren()) child.setBounds(0, 0, 0, 0);
            return;
        }
        if (keepSize && sizePending && available() > 0) {
            sizePending = false;
            if (desiredSize == 0) {
                desiredSize = panelSize(false);
            }
            applySize(desiredSize);
        }
        super.layout();
        // Match VisUI's integer first extent without allocating its rectangle snapshots.
        if (vertical) {
            float height = getStyle().handle.getMinHeight();
            float space = getHeight() - height;
            handle.set(0, space - (int) (space * getSplit()), getWidth(), height);
        } else {
            float width = getStyle().handle.getMinWidth();
            handle.set((int) ((getWidth() - width) * getSplit()), 0, width, getHeight());
        }
    }

    @Override
    public Actor hit(float x, float y, boolean touchable) {
        if (!isVisible() || touchable && getTouchable() == Touchable.disabled) return null;
        validate();
        if (!hasSpace() || x < 0 || x >= getWidth() || y < 0 || y >= getHeight()) return null;
        if (handle.contains(x, y)) {
            return !touchable || getTouchable() == Touchable.enabled ? this : null;
        }
        // Group.hit permits overflowing descendants. Match the split's visible clipping areas.
        for (int i = getChildren().size - 1; i >= 0; i--) {
            Actor child = getChildren().get(i);
            if (x < child.getX() || x >= child.getRight()
                    || y < child.getY() || y >= child.getTop()) continue;
            child.parentToLocalCoordinates(childPoint.set(x, y));
            Actor target = child.hit(childPoint.x, childPoint.y, touchable);
            if (target != null) return target;
        }
        return null;
    }

    @Override
    public void draw(Batch batch, float parentAlpha) {
        validate();
        if (hasSpace()) super.draw(batch, parentAlpha);
    }

    @Override
    protected void sizeChanged() {
        super.sizeChanged();
        sizePending = true;
        // Cancellation delivers native touchUp; removing focus alone would strand draggingPointer.
        if (getStage() != null) getStage().cancelTouchFocus(this);
    }

    @Override
    public void setVertical(boolean vertical) {
        if (vertical != this.vertical) {
            throw new UnsupportedOperationException("Create a new DockSplitPane to change orientation.");
        }
    }
}
