package games.pixscape.studio.ui.main;

import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.utils.Array;
import com.kotcrab.vis.ui.widget.VisSelectBox;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.document.HudScreenEditorDocument;
import games.pixscape.studio.document.OpenEditorDocument;
import games.pixscape.studio.document.SceneEditorDocument;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.StudioEditingModeService;
import games.pixscape.studio.ui.widget.VisUiTestBootstrap;
import games.pixscape.studio.ui.document.EditorDocumentHost;
import com.kotcrab.vis.ui.widget.VisTable;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class BottomMenuBarSceneControlsContractTest {
    @BeforeClass
    public static void loadSkin() {
        VisUiTestBootstrap.loadSkin();
    }

    @AfterClass
    public static void unloadSkin() {
        VisUiTestBootstrap.unloadSkin();
    }

    @Test
    public void atlasColorFollowsDisplayedHundredthsEvenForOnePage() {
        var status = new BottomMenuBar.AtlasStatus();
        double[] input = {.4999, .49996, .5, .7499, .74996, .75, 1};
        double[] display = {49.99, 50, 50, 74.99, 75, 75, 100};
        for (int i = 0; i < input.length; i++) {
            status.show(1, input[i]);
            assertEquals("Atlas: 1 page •", status.pages.getText().toString());
            assertEquals(String.format("%.2f%%", display[i]), status.percent.getText().toString());
            assertEquals(i == 0 ? Color.SALMON : i < 4 ? Color.ORANGE : Color.GREEN, status.percent.getColor());
            assertEquals(Color.WHITE, status.pages.getColor());
            assertEquals(Color.WHITE, status.occupied.getColor());
        }
    }

    @Test
    public void atlasUnknownAndEmptyClearThePreviousRate() {
        var status = new BottomMenuBar.AtlasStatus();
        status.show(1, .82);
        status.show(2, Double.NaN);
        assertEquals("Atlas: 2 pages •", status.pages.getText().toString());
        assertEquals("-", status.percent.getText().toString());
        assertEquals(Color.WHITE, status.percent.getColor());
        assertFalse(status.occupied.isVisible());
        status.show(0, Double.NaN);
        assertEquals("Atlas: 0 pages", status.pages.getText().toString());
        assertEquals("", status.percent.getText().toString());
        status.show(-1, Double.NaN);
        assertEquals("Atlas: -", status.pages.getText().toString());
    }

    @Test
    public void selectorProjectsTheCompleteCatalogWithoutAnyOpenDocuments() {
        ProjectConfig config = project("Tutorial", "Demo");
        config.setCurrentSceneByName("Tutorial");
        VisSelectBox<String> selector = new VisSelectBox<>("default");
        Array<String> items = new Array<>();

        BottomMenuBar.populateSceneSelector(selector, items, config);

        assertEquals(2, selector.getItems().size);
        assertTrue(selector.getItems().contains("Tutorial", false));
        assertTrue(selector.getItems().contains("Demo", false));
        assertEquals("Tutorial", selector.getSelected());
        assertNotNull(selector.getSelected());
        assertTrue(selector.getSelection().getRequired());
    }

    @Test
    public void selectingAnOpenInactiveSceneActivatesItsTabWithoutReopeningIt() {
        ProjectConfig config = project("Tutorial", "Demo");
        EditorDocumentManager documents = new EditorDocumentManager();
        SceneEditorDocument tutorial = open(documents, config, "Tutorial");
        SceneEditorDocument demo = open(documents, config, "Demo");
        config.setCurrentSceneByName("Demo");
        VisSelectBox<String> selector = new VisSelectBox<>("default");
        Array<String> items = new Array<>();
        BottomMenuBar.populateSceneSelector(selector, items, config);
        selector.setSelected("Tutorial");
        AtomicInteger opens = new AtomicInteger();
        AtomicInteger busyChanges = new AtomicInteger();
        AtomicInteger activations = trackActiveScene(documents, config);
        EditorDocumentHost host = new EditorDocumentHost(documents, new VisTable());
        tutorial.context().markExplicitSaveRequired();

        boolean opened = BottomMenuBar.navigateSceneFromSelector(
                config, documents, selector, items,
                ignored -> opens.incrementAndGet(),
                ignored -> busyChanges.incrementAndGet(),
                "Tutorial");

        assertFalse(opened);
        assertEquals(0, opens.get());
        assertEquals(0, busyChanges.get());
        assertSame(tutorial, documents.activeDocument());
        assertEquals(tutorial.key(), host.selectedKey());
        assertSame(tutorial, documents.find(tutorial.key()));
        assertEquals(2, documents.documents().size());
        assertEquals(2, host.documentTabCount());
        assertEquals("Tutorial", selector.getSelected());
        assertTrue(tutorial.isDirty());

        assertFalse(BottomMenuBar.navigateSceneFromSelector(config, documents, selector, items,
                ignored -> opens.incrementAndGet(), ignored -> busyChanges.incrementAndGet(), "Tutorial"));
        assertEquals(1, activations.get());
        assertEquals(0, opens.get());
        assertEquals(0, busyChanges.get());
        assertSame(demo, documents.find(demo.key()));
    }

    @Test
    public void unchangedSceneChoiceReactivatesItsOpenTabFromHud() {
        ProjectConfig config = project("Tutorial");
        EditorDocumentManager documents = new EditorDocumentManager();
        SceneEditorDocument tutorial = open(documents, config, "Tutorial");
        documents.openHudScreen("hud/main", "HUD");
        trackActiveScene(documents, config);
        EditorDocumentHost host = new EditorDocumentHost(documents, new VisTable());
        VisSelectBox<String> selector = new VisSelectBox<>("default");
        Array<String> items = new Array<>();
        BottomMenuBar.populateSceneSelector(selector, items, config);

        assertFalse(BottomMenuBar.navigateSceneFromSelector(config, documents, selector, items,
                ignored -> fail("An open Scene must not be reloaded"), selector::setDisabled, selector.getSelected()));

        assertSame(tutorial, documents.activeDocument());
        assertEquals(tutorial.key(), host.selectedKey());
        assertEquals("Tutorial", selector.getSelected());
        assertEquals(2, host.documentTabCount());
        assertFalse(selector.isDisabled());
    }

    @Test
    public void failedActivationRestoresSelectorAndKeepsThePreviousTab() {
        ProjectConfig config = project("Tutorial", "Demo");
        EditorDocumentManager documents = new EditorDocumentManager();
        open(documents, config, "Tutorial");
        SceneEditorDocument demo = open(documents, config, "Demo");
        config.setCurrentSceneByName("Demo");
        EditorDocumentHost host = new EditorDocumentHost(documents, new VisTable());
        documents.addListener(new EditorDocumentManager.Listener() {
            @Override
            public void validateActivation(OpenEditorDocument current) {
                throw new IllegalStateException("Attachment rejected");
            }
        });
        VisSelectBox<String> selector = new VisSelectBox<>("default");
        Array<String> items = new Array<>();
        BottomMenuBar.populateSceneSelector(selector, items, config);
        selector.setSelected("Tutorial");

        assertThrows(IllegalStateException.class, () -> BottomMenuBar.navigateSceneFromSelector(
                config, documents, selector, items,
                ignored -> fail("An open Scene must not be reloaded"), selector::setDisabled, "Tutorial"));

        assertSame(demo, documents.activeDocument());
        assertEquals(demo.key(), host.selectedKey());
        assertEquals("Demo", selector.getSelected());
        assertFalse(selector.isDisabled());
    }

    @Test
    public void selectingAClosedSceneOpensExactlyOneDocumentAndActivatesIt() {
        ProjectConfig config = project("Tutorial", "Demo");
        EditorDocumentManager documents = new EditorDocumentManager();
        open(documents, config, "Demo");
        config.setCurrentSceneByName("Demo");
        VisSelectBox<String> selector = new VisSelectBox<>("default");
        Array<String> items = new Array<>();
        BottomMenuBar.populateSceneSelector(selector, items, config);
        selector.setSelected("Tutorial");
        AtomicInteger opens = new AtomicInteger();

        boolean opened = BottomMenuBar.navigateSceneFromSelector(
                config,
                documents,
                selector,
                items,
                sceneName -> {
                    opens.incrementAndGet();
                    config.setCurrentSceneByName(sceneName);
                    open(documents, config, sceneName);
                },
                selector::setDisabled,
                "Tutorial");
        boolean duplicate = BottomMenuBar.navigateSceneFromSelector(
                config, documents, selector, items,
                ignored -> opens.incrementAndGet(), selector::setDisabled, "Tutorial");

        assertTrue(opened);
        assertFalse(duplicate);
        assertEquals(1, opens.get());
        assertEquals(2, documents.documents().size());
        assertEquals(EditorDocumentType.SCENE, documents.activeDocument().type());
        assertEquals(config.canonicalSceneTag("Tutorial"),
                documents.activeDocument().key().domainId());
        assertEquals("Tutorial", selector.getSelected());
        assertFalse(selector.isDisabled());
    }

    @Test
    public void closingTheOnlyScenePreservesNonNullSelectorAndAllowsSameChoiceToReopen() {
        ProjectConfig config = project("Tutorial");
        EditorDocumentManager documents = new EditorDocumentManager();
        SceneEditorDocument first = open(documents, config, "Tutorial");
        VisSelectBox<String> selector = new VisSelectBox<>("default");
        Array<String> items = new Array<>();
        BottomMenuBar.populateSceneSelector(selector, items, config);

        assertTrue(documents.closeNow(first.key()));
        BottomMenuBar.populateSceneSelector(selector, items, config);

        assertEquals("Tutorial", selector.getSelected());
        assertFalse(selector.isDisabled());
        assertTrue(BottomMenuBar.navigateSceneFromSelector(
                config,
                documents,
                selector,
                items,
                sceneName -> {
                    config.setCurrentSceneByName(sceneName);
                    open(documents, config, sceneName);
                },
                selector::setDisabled,
                selector.getSelected()));
        assertEquals(1, documents.documents().size());
        assertEquals("Tutorial", selector.getSelected());
        assertFalse(selector.isDisabled());
    }

    @Test
    public void selectorStaysEnabledAndPopulatedWithHudOrNoDocuments() {
        ProjectConfig config = project("Tutorial", "Demo");
        config.setCurrentSceneByName("Tutorial");
        EditorDocumentManager documents = new EditorDocumentManager();
        HudScreenEditorDocument hud = documents.openHudScreen("hud/main", "HUD");
        VisSelectBox<String> selector = new VisSelectBox<>("default");
        Array<String> items = new Array<>();

        BottomMenuBar.populateSceneSelector(selector, items, config);
        assertSame(hud, documents.activeDocument());
        assertFalse(selector.isDisabled());
        assertEquals(2, selector.getItems().size);
        assertEquals("Tutorial", selector.getSelected());

        assertTrue(documents.closeNow(hud.key()));
        BottomMenuBar.populateSceneSelector(selector, items, config);
        assertEquals(null, documents.activeDocument());
        assertFalse(selector.isDisabled());
        assertEquals(2, selector.getItems().size);
        assertEquals("Tutorial", selector.getSelected());
    }

    @Test
    public void popupListHasAnExplicitClickPathForAnUnchangedSelection() throws Exception {
        String source = Files.readString(Path.of(
                        "src/main/java/games/pixscape/studio/ui/main/BottomMenuBar.java"),
                StandardCharsets.UTF_8);

        assertTrue(source.contains("sceneSelectBox.getList().addListener(new ClickListener()"));
        assertFalse(source.contains("setRequired(false)"));
        assertFalse(source.contains("getSelection().clear()"));
        assertFalse(source.contains("lastValue"));
        assertFalse(source.contains("SceneSwitchWorkflow"));
    }

    private static ProjectConfig project(String... names) {
        ProjectConfig config = new ProjectConfig();
        for (String name : names) config.createSceneMeta(name);
        return config;
    }

    private static AtomicInteger trackActiveScene(EditorDocumentManager documents, ProjectConfig config) {
        AtomicInteger activations = new AtomicInteger();
        documents.addListener(new EditorDocumentManager.Listener() {
            @Override
            public void documentActivated(OpenEditorDocument previous, OpenEditorDocument current) {
                if (current instanceof SceneEditorDocument scene) {
                    config.setCurrentSceneByName(scene.title());
                }
                activations.incrementAndGet();
            }
        });
        return activations;
    }

    private static SceneEditorDocument open(EditorDocumentManager documents,
                                            ProjectConfig config,
                                            String sceneName) {
        String canonical = config.canonicalSceneTag(sceneName);
        return documents.openScene(
                canonical,
                sceneName,
                new SceneEditorContext(canonical, new StudioEditingModeService()));
    }
}
