package games.pixscape.studio.service.spatial;

import com.badlogic.gdx.utils.Array;
import games.pixscape.runtime.render.TiledRenderState;
import games.pixscape.runtime.render.lighting.RoundedWallSupport;
import games.pixscape.runtime.tiled.TiledLayerData;
import org.junit.Test;

import static org.junit.Assert.*;

public class TiledSelectionOrderTest {
    private final TiledRenderState state = new TiledRenderState(16);
    private final TiledLayerData map = new TiledLayerData(2, 1, 16, 16, 4);

    public TiledSelectionOrderTest() {
        map.setTile(0, 0, 1);
        map.setTile(1, 0, 2);
        var chunk = map.getChunk(0, 0);
        chunk.renderRefStartIndex = state.registerRefs(2);
        chunk.renderRefCount = 2;
        for (int i = 0; i < 2; i++) {
            chunk.setRenderableLocalIndex(i, true);
            state.setLocalRenderDataForRef(chunk.renderRefStartIndex + i, 1 + i, 0, 0, 0, 0, 0, 0L,
                    0, 0, 0, 32, 32, 32, 32, 0, 0, 0, 1, 1, 1, 1, (byte) 0);
        }
    }

    private int top() {
        var order = state.prepareOrderForLayer(2, map);
        order.prepare(state);
        int start = map.tiledRenderRefForTile(0, 0);
        int[] refs = { start, start + 1 };
        order.filterVisible(state, refs, 0, 2);
        return refs[1] - start;
    }

    private void reinsert() {
        var chunk = map.getChunk(0, 0);
        chunk.setRenderableLocalIndex(0, false);
        chunk.setRenderableLocalIndex(0, true);
        state.orderForLayer(2).invalidate();
    }

    @Test
    public void standaloneArrivalExpiresWithThePublishedSlice() {
        int start = map.tiledRenderRefForTile(0, 0);
        assertEquals(1, top());
        state.addVisibleRef(start + 1);
        state.addLocalTileLayer(2, 0, 0, 0, 0, 1);
        state.addVisibleRef(start);
        state.appendVisibleTileLayerRefs(2, 1, 1);
        assertEquals(0, pick());
        state.visible[start] = false;
        assertEquals(1, pick());
        state.visible[start] = true;
        state.clearVisibleRefs();
        assertEquals(1, pick());
    }

    private int pick() {
        var hit = new SpatialCellPicker.Result();
        assertTrue(SpatialCellPicker.pickTopmostVisibleOccupiedSprite(map, state, 4, 4, hit));
        return hit.gx;
    }

    @Test
    public void equalSpritesFollowPublicationEvenBeforeRebuild() {
        assertEquals(1, top());
        assertEquals(1, pick());
        reinsert();
        assertEquals(0, top());
        assertEquals(0, pick());
        state.orderForLayer(2).invalidate();
        assertEquals(0, pick());
        state.removeOrderForLayer(2);
        assertEquals(0, pick());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void equalCornerHandlesFollowPublication() throws Exception {
        var overlay = new CornerProfileOverlay();
        var layer = CornerProfileOverlay.class.getDeclaredField("map");
        layer.setAccessible(true);
        layer.set(overlay, map);
        var field = CornerProfileOverlay.class.getDeclaredField("corners");
        field.setAccessible(true);
        var corners = (Array<CornerProfileOverlay.Corner>) field.get(overlay);
        var support = new RoundedWallSupport(3648, 3136, 128, 30.07935f, 0, 157.34424f, 6,
                new float[]{384, 3264, 384, 3776, 640, 3776, 640, 3264});
        for (int i = 0; i < 2; i++) {
            var target = new CornerProfileEditSession.Target(-1, i, 0, i + 1, i);
            corners.add(new CornerProfileOverlay.Corner(target, support, 0, 6, 0, 0, 32, 32));
        }
        float x = corners.first().x(0), y = corners.first().y(0);
        assertEquals(top(), overlay.pickHandle(-1, x, y, .1f, state).gx());
        reinsert();
        assertEquals(top(), overlay.pickHandle(-1, x, y, .1f, state).gx());
    }
}
