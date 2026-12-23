package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Graphics;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.InputMultiplexer;
import com.badlogic.gdx.backends.headless.mock.graphics.MockGraphics;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.InputListener;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.Group;
import com.badlogic.gdx.scenes.scene2d.utils.Layout;
import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.hud.document.*;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.configuration.EditorSettings;
import games.pixscape.studio.document.HudScreenEditorDocument;
import games.pixscape.studio.service.hud.HudEditorSession;
import games.pixscape.studio.ui.hud.HudTestInputRouter;
import games.pixscape.studio.ui.widget.DockSplitPane;
import games.pixscape.studio.ui.widget.VisUiTestBootstrap;
import org.junit.*;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class DockResizeInputTest {
    @Rule
    public TemporaryFolder temporary = new TemporaryFolder();

    @BeforeClass
    public static void loadSkin() {
        VisUiTestBootstrap.loadSkin();
    }

    @AfterClass
    public static void unloadSkin() {
        VisUiTestBootstrap.unloadSkin();
    }

    private Graphics previous;
    private String previousHome;

    @Before
    public void setup() {
        previousHome = System.getProperty("user.home");
        System.setProperty("user.home", temporary.getRoot().getAbsolutePath());
        EditorSettings.load();
        previous = Gdx.graphics;
        Gdx.graphics = new MockGraphics() {
            @Override
            public int getWidth() {
                return 1200;
            }

            @Override
            public int getHeight() {
                return 800;
            }
        };
    }

    @After
    public void restore() {
        Gdx.graphics = previous;
        System.setProperty("user.home", previousHome);
        EditorSettings.load();
    }

    @Test
    public void initialRatiosBecomeStableLogicalSizesAcrossRepeatedResizeAndRestore() throws Exception {
        try (DockingTestFixture f = DockingTestFixture.create()) {
            assertEquals(.24f, f.splits[0].getSplit(), 0);
            assertEquals(.625f, f.splits[1].getSplit(), 0);
            assertEquals(.80f, f.splits[3].getSplit(), 0);
            float left = f.left.getWidth(), right = f.rightTop.getWidth(), bottom = f.bottom.getHeight();
            float width = f.editorHost.getWidth(), height = f.editorHost.getHeight();
            for (int i = 0; i < 50; i++) {
                f.resize(1920 + i, 1080);
                assertSizes(f, left, right, bottom);
                assertEquals(width + 720 + i, f.editorHost.getWidth(), 0);
                assertEquals(height + 280, f.editorHost.getHeight(), 0);
                f.resize(1200, 800);
                assertSizes(f, left, right, bottom);
            }
            f.manager.savePanelSizes();
            assertFalse(Files.exists(settingsFile()));
        }
    }

    @Test
    public void changingOnlyTheLeftWidthKeepsTheOriginalRightWidthOnRestart() throws Exception {
        float right;
        try (DockingTestFixture f = DockingTestFixture.create()) {
            f.studioStage.addActor(f.shell);
            right = f.rightTop.getWidth();
            drag(f, 0, 33, 0);
            f.resize(550, 265);
            assertTrue(f.rightTop.getWidth() < right);
            f.manager.savePanelSizes();
        }
        EditorSettings.load();
        try (DockingTestFixture f = DockingTestFixture.create()) {
            assertEquals(right, f.rightTop.getWidth(), 0);
        }
    }

    @Test
    public void manualSizesSurviveSmallWindowFloatingPanelAndReload() throws Exception {
        float left, right, bottom;
        try (DockingTestFixture f = DockingTestFixture.create()) {
            f.studioStage.addActor(f.shell);
            float initialRight = f.rightTop.getWidth();
            drag(f, 0, 33, 0);
            assertEquals(initialRight, f.rightTop.getWidth(), 0);
            drag(f, 1, -24, 0);
            drag(f, 3, 0, -42);
            left = f.left.getWidth();
            right = f.rightTop.getWidth();
            bottom = f.bottom.getHeight();
            assertFalse(Files.exists(settingsFile()));
            f.resize(550, 265);
            validateLayout(f.shell);
            assertEquals(550, f.splits[0].getWidth(), 0);
            assertTrue("Left " + f.left.getWidth() + " vs " + left, f.left.getWidth() < left);
            assertTrue("Right " + f.rightTop.getWidth() + " vs " + right, f.rightTop.getWidth() < right);
            assertTrue("Bottom " + f.bottom.getHeight() + " vs " + bottom, f.bottom.getHeight() < bottom);
            assertTrue("Width " + f.editorHost.getWidth(), f.editorHost.getWidth() >= 240);
            assertTrue("Height " + f.editorHost.getHeight(), f.editorHost.getHeight() >= 160);
            f.manager.hide(f.items);
            f.placeOnFloatingStage(f.items);
            f.items.setSize(900, 600);
            f.resize(1500, 900);
            f.manager.dockToDefault(f.items);
            f.resize(1500, 900);
            assertSizes(f, left, right, bottom);
            f.resize(550, 265);
            f.manager.hide(f.assets);
            f.manager.savePanelSizes();
        }
        EditorSettings.load();
        try (DockingTestFixture f = DockingTestFixture.create()) {
            assertSizes(f, left, right, bottom);
        }
    }

    @Test
    public void invalidSizesFallBackAndOversizedPreferencesRecoverWhenSpaceReturns() throws Exception {
        Files.createDirectories(settingsFile().getParent());
        Files.writeString(settingsFile(), """
                {"dockLeftWidth":"bad","dockRightWidth":2147483647,"dockAssetsHeight":950,"gridOnTop":true}
                """);
        EditorSettings.load();
        assertTrue(EditorSettings.get().gridOnTop);
        try (DockingTestFixture f = DockingTestFixture.create()) {
            assertEquals(.24f, f.splits[0].getSplit(), 0);
            assertEquals(.625f, f.splits[1].getSplit(), 0);
            assertTrue(f.editorHost.getHeight() >= 160);
            f.resize(1600, 1300);
            assertEquals(950, f.bottom.getHeight(), 0);
        }
    }

    private Path settingsFile() {
        return temporary.getRoot().toPath().resolve(".pixscape-studio/pixscape-studio.json");
    }

    private static void assertSizes(DockingTestFixture f, float left, float right, float bottom) {
        assertEquals(left, f.left.getWidth(), 0);
        assertEquals(right, f.rightTop.getWidth(), 0);
        assertEquals(right, f.rightBottom.getWidth(), 0);
        assertEquals(bottom, f.bottom.getHeight(), 0);
    }

    private static void drag(DockingTestFixture f, int index, int dx, int dy) {
        DockSplitPane split = f.splits[index];
        Vector2 p = handle(f, split, index < 2);
        int x = Math.round(p.x), y = Math.round(p.y);
        assertTrue(f.studioStage.touchDown(x, y, 0, 0));
        assertTrue(f.studioStage.touchDragged(x + dx, y + dy, 0));
        assertTrue(f.studioStage.touchUp(x + dx, y + dy, 0, 0));
        validateLayout(f.shell);
        assertTrue(split.isManuallySized());
    }

    @Test
    public void escapeCancelsNativeResizeBeforeHudTestAndOtherwiseKeepsItsNormalRoute() throws Exception {
        try (DockingTestFixture f = DockingTestFixture.create()) {
            HudEditorSession hud = new HudEditorSession(AssetMetaDatabase::new, () -> f.floatingStage.getBatch());
            try {
                HudScreenAsset asset = new HudScreenAsset();
                asset.documentId = "hud/main.json";
                hud.open(new FileHandle(temporary.newFolder()), new HudScreenEditorDocument("hud/main", "Main", asset,
                        new HudDocumentV1(new HudNode("root", HudNodeKind.GROUP))));
                assertTrue(hud.enterTestMode());
                f.studioStage.getViewport().update(1200, 800, true);
                f.studioStage.addActor(f.shell);
                f.resize(1200, 800);
                int[] hudEscapes = {0}, studioEscapes = {0};
                hud.testStage().addListener(escapeCounter(hudEscapes));
                f.studioStage.addListener(escapeCounter(studioEscapes));
                InputMultiplexer inputs = StudioApplicationAdapter.createInputMultiplexer(f.manager,
                        new HudTestInputRouter(hud, f.studioStage), f.studioStage, f.floatingStage);
                assertNull(f.studioStage.getKeyboardFocus());
                assertTrue(inputs.keyDown(Input.Keys.ESCAPE));
                assertEquals(1, hudEscapes[0]);
                for (DockSplitPane split : f.splits) {
                    split.validate();
                    boolean horizontal = split == f.splits[0] || split == f.splits[1];
                    Vector2 p = handle(f, split, horizontal);
                    Vector2 stagePoint = f.studioStage.screenToStageCoordinates(new Vector2(Math.round(p.x), Math.round(p.y)));
                    assertSame("Handle at " + p + " for " + split.getWidth() + "x" + split.getHeight(),
                            split, f.studioStage.hit(stagePoint.x, stagePoint.y, true));
                    assertTrue("Native handle press at " + p, inputs.touchDown(Math.round(p.x), Math.round(p.y), 0, 0));
                    assertNull(f.studioStage.getKeyboardFocus());
                    float before = split.getSplit();
                    inputs.touchDragged(Math.round(p.x) + 15, Math.round(p.y) + 15, 0);
                    assertNotEquals(before, split.getSplit(), 0);
                    float cancelled = split.getSplit();
                    assertTrue(inputs.keyDown(Input.Keys.ESCAPE));
                    assertFalse(split.isManuallySized());
                    assertEquals("Escape must not reach HUD during resize", 1, hudEscapes[0]);
                    assertEquals(0, studioEscapes[0]);
                    inputs.touchDragged(Math.round(p.x) + 60, Math.round(p.y) + 60, 0);
                    inputs.touchUp(Math.round(p.x) + 60, Math.round(p.y) + 60, 0, 0);
                    assertEquals(cancelled, split.getSplit(), 0);
                    p = handle(f, split, horizontal);
                    inputs.touchDown(Math.round(p.x), Math.round(p.y), 0, 0);
                    inputs.touchDragged(Math.round(p.x) + 10, Math.round(p.y) + 10, 0);
                    inputs.touchUp(Math.round(p.x) + 10, Math.round(p.y) + 10, 0, 0);
                    assertNotEquals("New resize and normal release still work", cancelled, split.getSplit(), 0);
                }
                inputs.keyDown(Input.Keys.ESCAPE);
                assertEquals("Normal releases leave Escape available to HUD", 2, hudEscapes[0]);
                hud.exitTestMode();
                inputs.keyDown(Input.Keys.ESCAPE);
                assertEquals(1, studioEscapes[0]);
            } finally {
                hud.dispose();
            }
        }
    }

    private static InputListener escapeCounter(int[] count) {
        return new InputListener() {
            @Override
            public boolean keyDown(InputEvent event, int key) {
                if (key != Input.Keys.ESCAPE) return false;
                count[0]++;
                return true;
            }
        };
    }

    private static Vector2 handle(DockingTestFixture f, DockSplitPane split, boolean horizontal) {
        f.resize(1200, 800);
        validateLayout(f.shell);
        Vector2 p = horizontal
                ? new Vector2(split.getFirstWidgetBounds().width + split.getStyle().handle.getMinWidth() / 2, split.getHeight() / 2)
                : new Vector2(split.getWidth() / 2, split.getSecondWidgetBounds().height + split.getStyle().handle.getMinHeight() / 2);
        return f.studioStage.stageToScreenCoordinates(split.localToStageCoordinates(p));
    }

    private static void validateLayout(Actor actor) {
        if (actor instanceof Layout layout) layout.validate();
        if (actor instanceof Group group) for (Actor child : group.getChildren()) validateLayout(child);
    }
}
