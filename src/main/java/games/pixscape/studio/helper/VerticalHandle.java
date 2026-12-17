package games.pixscape.studio.helper;

import com.badlogic.gdx.graphics.Color;
import games.pixscape.studio.ui.config.EditorOverlayPalette;

/** World endpoints and screen-sized arrow shared by light height and sprite altitude. */
public final class VerticalHandle {
    private static final float OFFSET = 32f;
    private static final float HALF_HEIGHT = 7f;
    private static final float HALF_WIDTH = 4f;
    private static final float CROSS_HALF = 5f;
    static final float PICK_TOL_PX = 3f;

    private float x, topY, groundY, arrowY, pixel;

    public void light(float x, float topY, float groundY, float pixel) {
        this.x = x;
        this.topY = topY;
        this.groundY = groundY;
        this.pixel = pixel;
        arrowY = topY - OFFSET * pixel;
    }

    public void sprite(float x, float topY, float altitude, float pixel) {
        light(x, topY, topY - altitude, pixel);
        // Keep a short sprite's cross outside the hit box even at one world pixel.
        arrowY = Math.max(arrowY, groundY + (CROSS_HALF + HALF_HEIGHT + PICK_TOL_PX) * pixel);
    }

    public boolean hit(float mx, float my) {
        return overlaps((mx - x) / pixel, (my - arrowY) / pixel, 0f);
    }

    static boolean nearLightArrow(float dx, float dy, float margin) {
        return overlaps(dx, dy + OFFSET, margin);
    }

    private static boolean overlaps(float dx, float dy, float margin) {
        return Math.abs(dx) <= HALF_WIDTH + PICK_TOL_PX + margin
                && Math.abs(dy) <= HALF_HEIGHT + PICK_TOL_PX + margin;
    }

    public void draw(StudioDrawContext ctx, Color color) {
        var drawer = ctx.drawer;
        float p = pixel, half = CROSS_HALF * p;
        drawer.setColor(EditorOverlayPalette.SPATIAL_NEUTRAL_COLOR);
        if (Math.abs(topY - groundY) > p) {
            drawer.line(x, topY, x, groundY, p);
        }
        // Physical X and Y project to (1, .5) and (-1, .5) in Studio.
        drawer.line(x - half, groundY - half * .5f, x + half, groundY + half * .5f, p);
        drawer.line(x + half, groundY - half * .5f, x - half, groundY + half * .5f, p);
        drawer.setColor(color);
        float h = HALF_HEIGHT * p, w = HALF_WIDTH * p, thickness = 1.5f * p;
        drawer.line(x, arrowY - h, x, arrowY + h, thickness);
        for (int sign = -1; sign <= 1; sign += 2) {
            float tip = arrowY + sign * h;
            drawer.line(x - w, tip - sign * w, x, tip, thickness);
            drawer.line(x + w, tip - sign * w, x, tip, thickness);
        }
    }
}
