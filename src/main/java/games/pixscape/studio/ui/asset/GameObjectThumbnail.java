package games.pixscape.studio.ui.asset;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.TextureRegion;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.Stage;
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane;
import com.badlogic.gdx.scenes.scene2d.utils.TextureRegionDrawable;
import com.badlogic.gdx.utils.Disposable;
import com.badlogic.gdx.utils.Scaling;
import com.kotcrab.vis.ui.widget.VisImage;
import games.pixscape.studio.service.gameobject.GameObjectPreviewWriter;
import games.pixscape.studio.service.gameobject.GameObjectThumbnailService;

/** A stable tile actor. A refresh replaces only its owned drawable; drag ghosts own separate pixels. */
final class GameObjectThumbnail extends VisImage implements Disposable {
    private final GameObjectThumbnailService service;
    private final FileHandle source;
    private final FileHandle preview;
    private final Vector2 point = new Vector2();
    private Texture texture;
    private boolean refresh;
    private boolean disposed;

    GameObjectThumbnail(GameObjectThumbnailService service, FileHandle source, FileHandle preview) {
        this.service = service;
        this.source = source;
        this.preview = preview;
        setScaling(Scaling.fit);
        reload();
        if (service != null) {
            service.watch(source, preview, this, ignored -> refresh = true);
        }
    }

    private void reload() {
        Texture replacement = null;
        if (preview.exists()) {
            try {
                replacement = new Texture(preview);
            } catch (RuntimeException ignored) {
                // Corrupt previews are diagnosed/repaired asynchronously by the service.
            }
        }
        if (replacement == null && texture == null) {
            var pixels = GameObjectPreviewWriter.placeholder();
            try {
                replacement = new Texture(pixels);
            } finally {
                pixels.dispose();
            }
        }
        if (replacement != null) {
            Texture previous = texture;
            texture = replacement;
            texture.setFilter(Texture.TextureFilter.Linear, Texture.TextureFilter.Linear);
            setDrawable(new TextureRegionDrawable(new TextureRegion(texture)));
            if (previous != null) {
                previous.dispose();
            }
        }
    }

    @Override
    public void act(float delta) {
        super.act(delta);
        if (disposed) {
            return;
        }
        if (refresh) {
            refresh = false;
            reload();
        }
        if (service != null) {
            service.setVisible(source, this, inViewport());
        }
    }

    private boolean inViewport() {
        if (getStage() == null) {
            return false;
        }
        for (Actor ancestor = this; ancestor != null; ancestor = ancestor.getParent()) {
            if (!ancestor.isVisible()) {
                return false;
            }
            if (ancestor instanceof ScrollPane pane) {
                localToAscendantCoordinates(pane, point.set(0, 0));
                if (point.y + getHeight() < 0 || point.y > pane.getHeight()
                        || point.x + getWidth() < 0 || point.x > pane.getWidth()) {
                    return false;
                }
            }
        }
        return true;
    }

    @Override
    protected void setStage(Stage stage) {
        if (stage == null && service != null) {
            service.setVisible(source, this, false);
        }
        super.setStage(stage);
    }

    @Override
    public void dispose() {
        if (disposed) {
            return;
        }
        disposed = true;
        if (service != null) {
            service.unwatch(source, this);
        }
        setDrawable((com.badlogic.gdx.scenes.scene2d.utils.Drawable) null);
        if (texture != null) {
            texture.dispose();
            texture = null;
        }
    }
}
