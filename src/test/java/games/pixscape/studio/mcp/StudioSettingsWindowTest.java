package games.pixscape.studio.mcp;

import com.badlogic.gdx.Input;
import com.badlogic.gdx.graphics.g2d.Batch;
import com.badlogic.gdx.scenes.scene2d.Stage;
import com.badlogic.gdx.scenes.scene2d.ui.Button;
import com.badlogic.gdx.utils.viewport.ScreenViewport;
import com.kotcrab.vis.ui.widget.VisCheckBox;
import com.kotcrab.vis.ui.widget.VisImageButton;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisTextField;
import games.pixscape.studio.service.asset.ImageImportSource;
import games.pixscape.studio.ui.modal.StudioSettingsWindow;
import games.pixscape.studio.ui.widget.VisUiTestBootstrap;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class StudioSettingsWindowTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();
    private StudioSettingsWindow window;
    private Stage stage;
    private McpController controller;
    private Path settings;

    @Before
    public void setup() throws Exception {
        VisUiTestBootstrap.loadSkin();
        var root = temp.getRoot().toPath().toRealPath();
        settings = root.resolve("settings");
        controller = new McpController(new ClientProfiles(settings, root.resolve("codex/config.toml"),
                root.resolve("claude/config.json")), Runnable::run, (p, source, rights, log) -> {
            throw new AssertionError("Unexpected server start");
        }, message -> {}, "", false);
        controller.lifecycle("stop", "").get(10, TimeUnit.SECONDS);
        var batch = (Batch) Proxy.newProxyInstance(Batch.class.getClassLoader(), new Class[]{Batch.class},
                (proxy, method, arguments) -> null);
        stage = new Stage(new ScreenViewport(), batch);
        stage.getViewport().update(1280, 720, true);
        window = new StudioSettingsWindow(controller, "");
        stage.addActor(window);
        stage.act();
    }

    @After
    public void cleanup() throws Exception {
        controller.close();
        controller.finished().get(10, TimeUnit.SECONDS);
        stage.dispose();
        VisUiTestBootstrap.unloadSkin();
    }

    private void hit(String name) {
        Button button = window.findActor(name);
        assertNotNull(name, button);
        stage.setKeyboardFocus(button);
        stage.keyDown(Input.Keys.ENTER);
        stage.keyUp(Input.Keys.ENTER);
        stage.act();
    }

    private VisTextField field(String name) {
        return window.findActor(name);
    }

    @Test
    public void initialDraftIsCleanAndCollapsedAndHiddenFolderCannotReceiveFocus() {
        assertEquals("", ((VisLabel) window.findActor("result")).getText().toString());
        assertTrue(((VisCheckBox) window.findActor("auto")).isDisabled());
        hit("Permissions");
        assertNull(field("import"));
        hit("assets");
        var folder = field("import");
        assertEquals(ImageImportSource.defaultDirectory().toString(), folder.getText());
        folder.setText("");
        stage.setKeyboardFocus(folder);
        ((VisCheckBox) window.findActor("assets")).toggle();
        assertNull(field("import"));
        assertEquals("assets", stage.getKeyboardFocus().getName());
        stage.keyDown(Input.Keys.TAB);
        assertEquals("Apply", stage.getKeyboardFocus().getName());
        hit("assets");
        assertEquals("", folder.getText());
        hit("Reset to default");
        assertEquals(ImageImportSource.defaultDirectory().toString(), folder.getText());
        assertFalse(Files.exists(settings));
    }

    @Test
    public void invalidDraftReturnsToFieldAndRetainsOtherChoicesAcrossTabs() {
        hit("enabled");
        field("port").setText("99999");
        hit("Permissions");
        hit("edit");
        hit("assets");
        field("import").setText("");
        hit("AI Clients");
        hit("Apply");
        assertSame(field("port"), stage.getKeyboardFocus());
        assertTrue(((VisLabel) window.findActor("server-status")).getText().toString().contains("37651"));
        field("port").setText("5555");
        hit("Apply");
        assertSame(field("import"), stage.getKeyboardFocus());
        assertTrue(((VisCheckBox) window.findActor("edit")).isChecked());
        hit("MCP Server");
        hit("Permissions");
        assertEquals("", field("import").getText());
        assertFalse(Files.exists(settings));
        assertEquals(McpOptions.DEFAULT, controller.options());
    }

    @Test
    public void clientModesAndExecutablesAreIndependentAndSpaceInPathIsNotAnAction() {
        hit("AI Clients");
        field("executable").setText("first");
        hit("temporary");
        hit("Claude Code (Local)");
        assertEquals("", field("executable").getText());
        assertNull(window.findActor("temporary"));
        field("executable").setText("second");
        hit("Other MCP Client");
        assertFalse(((VisCheckBox) window.findActor("temporary")).isChecked());
        hit("OpenAI Codex (Local)");
        assertTrue(((VisCheckBox) window.findActor("temporary")).isChecked());
        assertEquals("first", field("executable").getText());
        var path = field("executable");
        stage.setKeyboardFocus(path);
        path.setCursorPosition(5);
        stage.keyDown(Input.Keys.SPACE);
        stage.keyTyped(' ');
        stage.keyUp(Input.Keys.SPACE);
        assertEquals("first ", path.getText());
        assertFalse(Files.exists(settings));
    }

    @Test
    public void closeCrossAndEscapeKeepEditingByDefault() {
        hit("enabled");
        hit("Close");
        assertEquals("Keep editing", stage.getKeyboardFocus().getName());
        stage.keyDown(Input.Keys.ESCAPE);
        assertNotNull(window.findActor("Apply"));
        stage.keyDown(Input.Keys.ESCAPE);
        hit("Keep editing");
        for (var child : window.getTitleTable().getChildren()) {
            if (child instanceof VisImageButton cross) {
                cross.toggle();
            }
        }
        assertEquals("Keep editing", stage.getKeyboardFocus().getName());
        hit("Discard changes");
        stage.act(1);
        stage.act(1);
        assertNull(window.getStage());
        assertFalse(Files.exists(settings));
    }
}
