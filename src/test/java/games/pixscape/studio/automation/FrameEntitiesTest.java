package games.pixscape.studio.automation;

import com.badlogic.gdx.graphics.OrthographicCamera;
import com.badlogic.gdx.math.Rectangle;
import com.badlogic.gdx.math.Vector3;
import com.badlogic.gdx.utils.GdxNativesLoader;
import com.badlogic.gdx.utils.viewport.ScreenViewport;
import games.pixscape.runtime.component.AABBComponent;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.QuadDeformComponent;
import games.pixscape.runtime.component.VisibilityComponent;
import games.pixscape.runtime.render.GeometryDirty;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.automation.StudioAutomation.Viewport;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.service.AlignServiceTest.Fixture;
import games.pixscape.studio.service.CanvasView;
import games.pixscape.studio.service.CanvasView.Bounds;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class FrameEntitiesTest {
    private final Rectangle clear = new Rectangle(77, 89, 900, 800);
    private final StudioAutomation.Page page = new StudioAutomation.Page(0, 100);
    private Fixture f;
    private StudioAutomation studio;
    private String scene;
    private OrthographicCamera camera;
    private CanvasView view;
    private int moves;

    @Before
    public void start() throws Exception {
        GdxNativesLoader.load();
        f = new Fixture();
        var documents = new EditorDocumentManager();
        documents.openScene("placement-test", "Test", f.context);
        camera = new OrthographicCamera(1200, 800);
        camera.position.set(0, 0, 0);
        camera.update();
        var viewport = new ScreenViewport(camera);
        viewport.setScreenBounds(77, 89, 1200, 800);
        view = new CanvasView(viewport, () -> clear, pose -> {
            moves++;
            camera.position.set(pose.x(), pose.y(), 0);
            camera.zoom = pose.zoom();
            camera.update();
        });
        studio = new StudioAutomation(documents, ctx -> true, () -> null, () -> false, null,
                () -> true, () -> true, () -> true, view, () -> false);
        f.selection.setActivelayerId(f.context.layerService().getLayerEntity(0));
        scene = studio.scene(page).sceneRef();
    }

    @After
    public void close() {
        f.close();
    }

    private int mark(int id, EntityKind kind) {
        f.world.getMapper(EntityMetaComponent.class).create(id).kind = kind;
        f.context.identityRegistry().setName(id, "target-" + id + ".");
        f.dirty.geometry(id, GeometryDirty.ALL);
        return id;
    }

    private void publish() {
        f.process();
        f.context.recordProcessedFrame();
    }

    private String ref(int id) {
        var result = studio.entities(new StudioAutomation.Read(scene, null),
                new StudioAutomation.Filter(null, null, "target-" + id + "."), page);
        return (String) ((Map<?, ?>) ((List<?>) result.get("entities")).getFirst()).get("entityRef");
    }

    private Map<String, Object> frame(List<?> refs, Number padding) {
        return studio.frameEntities(scene, f.history.getMutationRevision(), studio.viewport(scene).viewId(), refs, padding);
    }

    private void reject(String code, List<?> refs, Number padding) {
        var before = studio.viewport(scene);
        int count = moves;
        assertEquals(code, assertThrows(Failure.class, () -> frame(refs, padding)).getMessage());
        assertEquals(before, studio.viewport(scene));
        assertEquals(count, moves);
    }

    // Independent check through LibGDX's live projection, not the fitting arithmetic.
    private void project(Bounds b, int padding) {
        for (double x : new double[]{b.minX(), b.maxX()}) {
            for (double y : new double[]{b.minY(), b.maxY()}) {
                var clip = new Vector3((float) x, (float) y, 0).prj(camera.combined);
                double px = 77 + (1.0 + clip.x) * 600;
                double py = 89 + (1.0 + clip.y) * 400;
                assertTrue(px >= clear.x + padding - .001 && px <= clear.x + clear.width - padding + .001);
                assertTrue(py >= clear.y + padding - .001 && py <= clear.y + clear.height - padding + .001);
            }
        }
    }

    @Test
    public void fullCanvasAndClearCenterDifferEvenWithNonzeroWindowOrigin() {
        int id = mark(f.sprite(-18, 116, 836, 368), EntityKind.SPRITE);
        publish();
        var targets = List.of(ref(id));
        var result = frame(targets, null);
        assertEquals(32, result.get("paddingPx"));
        assertEquals(new Bounds(-18, 116, 818, 484), result.get("bounds"));
        var after = (Viewport) result.get("after");
        assertEquals(550, after.x(), 0);
        assertEquals(300, after.y(), 0);
        assertEquals(1, after.zoom(), 0);
        assertEquals(32, -18 - after.clearArea().world().minX(), .001);
        assertEquals(216, after.clearArea().world().maxY() - 484, .001);
        project((Bounds) result.get("bounds"), 32);
        for (int i = 0; i < 100; i++) {
            assertEquals(false, frame(targets, 32).get("changed"));
        }
        assertEquals(1, moves);
        assertEquals(after, studio.viewport(scene));
    }

    @Test
    public void verticalLimitRulerOffsetAndAsymmetricBoundsUseNamedAxes() {
        int id = mark(f.sprite(-70, 15, 200, 50), EntityKind.SPRITE);
        publish();
        var targets = List.of(ref(id));
        clear.set(117, 89, 860, 114);
        var result = frame(targets, 32);
        assertEquals(new Bounds(-70, 15, 130, 65), result.get("bounds"));
        assertEquals(160, camera.position.x, 0);
        assertEquals(383, camera.position.y, 0);
        assertEquals(1, camera.zoom, 0);
        project((Bounds) result.get("bounds"), 32);
        clear.set(130, 144, 633, 471);
        frame(targets, 0);
        assertEquals(200.0 / 633, camera.zoom, .000001);
        project((Bounds) result.get("bounds"), 0);
        assertFalse((boolean) frame(targets, 0).get("changed"));
    }

    @Test
    public void limitsDegenerateAxesAndUnrepresentableProjection() {
        view.read();
        assertEquals(.1f, view.frame(new Bounds(-1, -1, 0, 0), 0).zoom(), 0);
        assertEquals(20, view.frame(new Bounds(0, -8000, 0, 8000), 0).zoom(), 0);
        assertEquals(20, view.frame(new Bounds(-9000, 0, 9000, 0), 0).zoom(), 0);
        assertNull(view.frame(new Bounds(-9001, 0, 9001, 0), 0));
        assertNull(view.frame(new Bounds(1e30, 0, 1e30, 0), 0));
        assertNull(view.frame(new Bounds(0, 0, Double.NaN, 0), 0));
        assertNull(view.frame(new Bounds(0, 0, 2, 1), Integer.MAX_VALUE));
        assertEquals(0, moves);
    }

    @Test
    public void nestedVisibleCompositionMatchesRotatedMirroredDeformedAnimation() {
        int root = mark(f.root(-80, 120), EntityKind.GAME_OBJECT);
        int inner = mark(f.root(112, 23), EntityKind.GAME_OBJECT);
        int actor = mark(f.target(1, 41, -32, 62, 81), EntityKind.ANIMATION);
        f.attach(inner, root);
        f.attach(actor, inner);
        f.t.get(root).rotationRad = .84f;
        f.t.get(inner).scaleX = f.t.get(inner).scaleY = 2;
        f.t.get(actor).originX = 12;
        f.t.get(actor).originY = 28;
        f.t.get(actor).scaleX = -1;
        f.world.getMapper(QuadDeformComponent.class).create(actor).trX = 12;
        var visual = f.world.getMapper(AnimationComponent.class).get(actor).visual;
        visual.left = -.2f;
        visual.width = .75f;
        publish();
        var expected = f.bounds(actor);
        var bounds = new Bounds(expected[0], expected[1], expected[2], expected[3]);
        assertEquals(bounds, frame(List.of(ref(root), ref(inner), ref(actor)), 32).get("bounds"));
        project(bounds, 32);
        f.world.getMapper(VisibilityComponent.class).create(inner).visible = false;
        publish();
        reject("TARGET_HIDDEN", List.of(ref(actor)), 32);
        reject("BOUNDS_UNAVAILABLE", List.of(ref(root)), 32);
    }

    @Test
    public void emitterPointKeepsZoomAndIsReported() {
        int emitter = f.world.create();
        f.t.create(emitter).x = 110;
        f.t.get(emitter).y = 45;
        f.world.getMapper(games.pixscape.runtime.component.EntityIndexComponent.class).create(emitter);
        f.context.identityRegistry().ensureStableId(emitter);
        mark(emitter, EntityKind.PARTICLE);
        f.world.getMapper(ParticleEmitterComponent.class).create(emitter);
        publish();
        var targets = List.of(ref(emitter));
        camera.zoom = .5f;
        camera.update();
        var result = frame(targets, null);
        assertEquals(targets, result.get("emitterPointRefs"));
        assertEquals(new Bounds(110, 45, 110, 45), result.get("bounds"));
        assertEquals(.5f, camera.zoom, 0);
        assertEquals(185, camera.position.x, .001);
        assertEquals(45, camera.position.y, .001);
    }

    @Test
    public void layerVisibilityAndMissingBoundsAreIndependentOfCulling() {
        int id = mark(f.sprite(-2000, 130, 120, 27), EntityKind.SPRITE);
        publish();
        var targets = List.of(ref(id));
        int layer = f.context.layerService().getLayerEntity(0);
        f.world.getMapper(VisibilityComponent.class).create(layer).visible = false;
        reject("TARGET_HIDDEN", targets, 0);
        f.world.getMapper(VisibilityComponent.class).get(layer).visible = true;
        assertTrue((boolean) frame(targets, 32).get("changed"));
        f.world.getMapper(AABBComponent.class).remove(id);
        reject("BOUNDS_UNAVAILABLE", targets, 0);
        f.world.delete(id);
        publish();
        reject("INVALID_REFERENCE", targets, 0);
    }

    @Test
    public void validateWholeListAndMarginBeforeAnyMovement() {
        var ids = new ArrayList<Integer>();
        for (int i = 0; i < 100; i++) {
            ids.add(mark(f.sprite(i * 20, -40, 10, 8), EntityKind.SPRITE));
        }
        publish();
        var targets = ids.stream().map(this::ref).toList();
        reject("INVALID_SELECTION", List.of(), 0);
        var tooMany = new ArrayList<>(targets);
        tooMany.add("extra");
        reject("INVALID_SELECTION", tooMany, 32);
        var badLast = new ArrayList<>(targets);
        badLast.set(99, "invalid");
        reject("INVALID_REFERENCE", badLast, 32);
        reject("DUPLICATE_REFERENCE", List.of(targets.getFirst(), targets.getFirst()), 0);
        for (Number padding : List.of(-1, .2, Double.POSITIVE_INFINITY, Double.NaN, Long.MAX_VALUE)) {
            reject("INVALID_PADDING", targets, padding);
        }
        reject("FRAME_IMPOSSIBLE", targets, Integer.MAX_VALUE);
        reject("FRAME_IMPOSSIBLE", targets, 400);
        clear.width = 0;
        reject("VIEWPORT_UNAVAILABLE", targets, 0);
        clear.width = 900;
        assertEquals(100, frame(targets, 0).get("targetCount"));
        var last = ids.getLast();
        f.world.getMapper(VisibilityComponent.class).get(last).visible = false;
        publish();
        reject("TARGET_HIDDEN", targets, 0);
        f.world.getMapper(VisibilityComponent.class).get(last).visible = true;
        publish();
        f.world.getMapper(AABBComponent.class).get(last).maxY = Float.NaN;
        reject("BOUNDS_UNAVAILABLE", targets, 0);
        f.world.getMapper(EntityMetaComponent.class).get(last).kind = EntityKind.POINT_LIGHT;
        reject("UNSUPPORTED_TARGET", targets, 0);
    }

    @Test
    public void staleContentAndUnpublishedBoundsAreDifferentFailures() {
        int id = mark(f.sprite(-20, 200, 30, 20), EntityKind.SPRITE);
        publish();
        var targets = List.of(ref(id));
        var before = studio.viewport(scene);
        studio.setProperties(scene, targets.getFirst(), before.revision(), Map.of("transform.x", 30));
        assertEquals("STALE_REVISION", assertThrows(Failure.class, () ->
                studio.frameEntities(scene, before.revision(), before.viewId(), targets, null)).getMessage());
        reject("BOUNDS_UNAVAILABLE", targets, 32);
        publish();
        assertEquals(new Bounds(30, 200, 60, 220), frame(targets, 32).get("bounds"));
        assertEquals("STALE_VIEW", assertThrows(Failure.class, () ->
                studio.frameEntities(scene, f.history.getMutationRevision(), before.viewId(), targets, 32)).getMessage());
    }
}
