package games.pixscape.studio.mcp;

import com.badlogic.gdx.utils.viewport.Viewport;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.hud.HudAuthoringSession;

import java.util.function.Consumer;

/** One render pass holds the original request, even across cancellation or server replacement. */
public interface RenderCapture {
    default Consumer<HudAuthoringSession> hud() {
        return null;
    }

    /** A null scene means that the World pass was unavailable or skipped. */
    void finish(SceneEditorContext scene, Viewport viewport);
}
