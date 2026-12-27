package games.pixscape.studio.ui.modal;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.ui.Button;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener.ChangeEvent;
import com.badlogic.gdx.scenes.scene2d.utils.Disableable;
import com.badlogic.gdx.utils.Array;
import com.kotcrab.vis.ui.FocusManager;
import com.kotcrab.vis.ui.Focusable;
import com.kotcrab.vis.ui.VisUI;
import com.kotcrab.vis.ui.widget.VisCheckBox;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisScrollPane;
import com.kotcrab.vis.ui.widget.VisTable;
import com.kotcrab.vis.ui.widget.VisTextButton;
import com.kotcrab.vis.ui.widget.VisTextField;
import com.kotcrab.vis.ui.widget.file.FileChooser;
import com.kotcrab.vis.ui.widget.file.FileChooserAdapter;
import com.kotcrab.vis.ui.widget.tabbedpane.Tab;
import com.kotcrab.vis.ui.widget.tabbedpane.TabbedPane;
import com.kotcrab.vis.ui.widget.tabbedpane.TabbedPaneAdapter;
import games.pixscape.studio.mcp.ClientChange;
import games.pixscape.studio.mcp.McpController;
import games.pixscape.studio.mcp.McpOptions;
import games.pixscape.studio.service.asset.ImageImportSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Global settings. A draft can be discarded without reverting an explicitly confirmed client action. */
public final class StudioSettingsWindow extends StudioModalWindow {
    private static final Color RUNNING = new Color(0.52f, 0.88f, 0.68f, 1);
    private static final Color ACCENT = new Color(0.44f, 0.83f, 0.98f, 1);
    private static final Color ERROR = new Color(1f, 0.62f, 0.55f, 1);
    private final McpController controller;
    private final String project;
    private final VisTable content = new VisTable();
    private final VisScrollPane scroll = new VisScrollPane(content);
    private final VisLabel state = new VisLabel("");
    private final VisLabel activity = new VisLabel("");
    private final VisLabel result = new VisLabel("");
    private final VisCheckBox enabled = new VisCheckBox("Enable MCP server");
    private final VisCheckBox auto = new VisCheckBox("Start automatically when Studio opens");
    private final VisCheckBox view = new VisCheckBox("Control view");
    private final VisCheckBox edit = new VisCheckBox("Edit scenes and HUDs");
    private final VisCheckBox assets = new VisCheckBox("Create and import assets");
    private final VisTextField port = new VisTextField();
    private final VisTextField directory = new VisTextField();
    private final VisTextField codex = new VisTextField();
    private final VisTextField claude = new VisTextField();
    private final VisCheckBox codexSession = new VisCheckBox("Session only (no Windows vault)");
    private final VisCheckBox otherSession = new VisCheckBox("Session only (no Windows vault)");
    private final VisTable portHint = new VisTable();
    private final VisTable folderHint = new VisTable();
    private final VisTable header = new VisTable();
    private final VisTable footer = new VisTable();
    private final ArrayList<Actor> focus = new ArrayList<>();
    private final TabbedPane sections = tabs("MCP Server", "Permissions", "AI Clients");
    private final TabbedPane clients = tabs("OpenAI Codex (Local)", "Claude Code (Local)", "Other MCP Client");
    private final String standard = ImageImportSource.defaultDirectory().toString();
    private McpOptions saved;
    private String client = "codex";
    private boolean busy;
    private boolean applying;
    private boolean reviewing;
    private boolean discarding;
    private boolean locked;
    private boolean closing;
    private float width;
    private float height;
    private String note = "";
    private String portError = "";
    private String folderError = "";
    private Actor returnTo;
    private StudioFileChooser chooser;

    public StudioSettingsWindow(McpController controller, String project) {
        super("Studio Settings  /  AI Integration");
        this.controller = controller;
        this.project = project;
        setName("studio-settings");
        scroll.setScrollingDisabled(true, false);
        scroll.setFadeScrollBars(false);
        scroll.setFlickScroll(false);
        scroll.setSmoothScrolling(false);
        content.top().left();
        pad(40, 20, 14, 20);
        state.setWrap(true);
        result.setWrap(true);
        activity.setWrap(true);
        result.setName("result");
        state.setName("server-status");
        // Native VisUI controls match the shader tab style and the Studio modal skin.
        var frame = new VisTable();
        frame.setBackground(VisUI.getSkin().getDrawable("tabbed-pane-frame"));
        frame.pad(10, 14, 10, 4);
        frame.add(scroll).minSize(0).grow();
        add(state).growX().padTop(10).padBottom(10).row();
        add(header).growX().row();
        add(frame).minSize(0).grow().padTop(-1).row();
        add(footer).growX().padTop(12).row();
        var autoStyle = new VisCheckBox.VisCheckBoxStyle(auto.getStyle());
        autoStyle.disabledFontColor = Color.LIGHT_GRAY;
        auto.setStyle(autoStyle);
        for (var field : List.of(directory, port, codex, claude)) {
            field.setOnlyFontChars(false);
            field.setFocusTraversal(false);
            field.setEnterKeyFocusTraversal(false);
            field.setProgrammaticChangeEvents(true);
        }
        load();
        changed(view, null);
        changed(edit, null);
        changed(auto, null);
        changed(enabled, () -> auto.setDisabled(!enabled.isChecked()));
        changed(assets, () -> {
            page();
            focus(assets);
        });
        changed(codexSession, () -> {
            page();
            focus(codexSession);
        });
        changed(port, () -> {
            portError = "";
            hints();
        });
        changed(directory, () -> {
            folderError = "";
            hints();
        });
        page();
        addCaptureListener(event -> {
            if (!(event instanceof InputEvent key)) {
                return false;
            }
            if (busy && key.getType() == InputEvent.Type.touchDown
                    && (applying || key.getTarget().isDescendantOf(header) || key.getTarget().isDescendantOf(content))) {
                event.cancel();
                return true;
            }
            if (key.getType() != InputEvent.Type.keyDown || !keyDown(key)) {
                return false;
            }
            event.stop();
            return true;
        });
    }

    private void changed(Actor actor, Runnable action) {
        actor.addListener(event -> {
            if (event instanceof ChangeEvent && event.getTarget() == actor && !busy) {
                note = "";
                if (action != null) {
                    action.run();
                }
            }
            return false;
        });
    }

    private TabbedPane tabs(String... names) {
        var pane = new TabbedPane("shader-tabs");
        for (String name : names) {
            pane.add(new Tab(false, false) {
                @Override
                public String getTabTitle() {
                    return name;
                }

                @Override
                public VisTable getContentTable() {
                    return content;
                }
            });
        }
        pane.switchTab(0);
        int index = 0;
        for (var cell : pane.getTabsPane().getChildren()) {
            var button = (VisTextButton) ((VisTable) cell).getChildren().first();
            button.setName(names[index++]);
            button.pad(4, 12, 4, 12);
            button.setFocusBorderEnabled(true);
        }
        pane.addListener(new TabbedPaneAdapter() {
            @Override
            public void switchedTab(Tab tab) {
                if (pane == clients) {
                    note = "";
                }
                page();
                focus(findActor(tab.getTabTitle()));
            }
        });
        return pane;
    }

    private void tabRow(TabbedPane pane) {
        header.add(pane.getTabsPane()).padTop(pane == clients ? 6 : 0).left().growX().row();
        for (var tab : pane.getTabs()) {
            focus.add(header.findActor(tab.getTabTitle()));
        }
    }

    private boolean keyDown(InputEvent key) {
        int code = key.getKeyCode();
        if (code == Input.Keys.ESCAPE) {
            if (discarding || reviewing && !busy) {
                back();
            } else {
                close();
            }
        } else if (busy) {
            return true;
        } else if (code == Input.Keys.TAB) {
            int index = focus.indexOf(getStage().getKeyboardFocus());
            int delta = Gdx.input.isKeyPressed(Input.Keys.SHIFT_LEFT) || Gdx.input.isKeyPressed(Input.Keys.SHIFT_RIGHT) ? -1 : 1;
            if (index < 0 && delta < 0) {
                index = 0;
            }
            for (int i = 0; i < focus.size(); i++) {
                index = Math.floorMod(index + delta, focus.size());
                Actor next = focus.get(index);
                if (next.getStage() != null && !(next instanceof Disableable d && d.isDisabled())) {
                    focus(next);
                    break;
                }
            }
        } else if (code == Input.Keys.ENTER || code == Input.Keys.SPACE) {
            if (key.getTarget() instanceof Button button && !button.isDisabled()) {
                for (var pane : List.of(sections, clients)) {
                    if (button.isDescendantOf(pane.getTabsPane())) {
                        for (var tab : pane.getTabs()) {
                            if (tab.getTabTitle().equals(button.getName())) {
                                pane.switchTab(tab);
                                return true;
                            }
                        }
                    }
                }
                button.toggle();
            } else if (code == Input.Keys.ENTER && (key.getTarget() == directory || key.getTarget() == port)) {
                apply();
            } else {
                return false;
            }
        } else {
            return false;
        }
        return true;
    }

    private void focus(Actor actor) {
        if (actor == null || getStage() == null || actor.getStage() != getStage()) {
            return;
        }
        if (actor instanceof Focusable widget) {
            FocusManager.switchFocus(getStage(), widget);
        }
        getStage().setKeyboardFocus(actor);
        if (actor.isDescendantOf(content)) {
            validate();
            scroll.validate();
            content.validate();
            Vector2 pos = actor.localToAscendantCoordinates(content, new Vector2());
            scroll.scrollTo(pos.x, pos.y, actor.getWidth(), actor.getHeight(), false, true);
            scroll.updateVisualScroll();
        }
    }

    private String initialDirectory() {
        return saved.directory().isEmpty() ? standard : saved.directory();
    }

    private void load() {
        locked = controller.locked();
        saved = controller.options();
        enabled.setChecked(saved.enabled());
        auto.setChecked(saved.autoStart());
        auto.setDisabled(!enabled.isChecked());
        port.setText(Integer.toString(saved.port()));
        view.setChecked(saved.view());
        edit.setChecked(saved.edit());
        assets.setChecked(saved.assets());
        directory.setText(initialDirectory());
        portError = "";
        folderError = "";
    }

    private boolean dirty() {
        return saved.enabled() != enabled.isChecked() || saved.autoStart() != auto.isChecked()
                || !port.getText().equals(Integer.toString(saved.port())) || saved.view() != view.isChecked()
                || saved.edit() != edit.isChecked() || saved.assets() != assets.isChecked()
                || !directory.getText().equals(initialDirectory());
    }

    @Override
    public void act(float delta) {
        super.act(delta);
        if (getStage() == null || closing) {
            return;
        }
        if (locked != controller.locked()) {
            load();
            page();
        }
        if (width != getStage().getWidth() || height != getStage().getHeight()) {
            width = getStage().getWidth();
            height = getStage().getHeight();
            setSize(Math.min(760, width - 18), Math.min(622, height - 18));
            centerWindow();
            if (chooser == null) {
                Actor current = getStage().getKeyboardFocus();
                focus(current != null && current.isDescendantOf(this) ? current : this);
                getStage().setScrollFocus(scroll);
            }
        }
        if (chooser != null && chooser.getStage() == null) {
            chooser = null;
            getStage().setScrollFocus(scroll);
            focus(directory);
        }
        boolean running = controller.running();
        state.setColor(running ? RUNNING : Color.LIGHT_GRAY);
        String status = running ? "Server running" : locked ? "Server unavailable" : "Server stopped";
        state.setText(status + "    |    " + controller.options().url() + "    |    Streamable HTTP");
        if (activity.getStage() != null) {
            activity.setText(controller.clientStatus(client) + "\n" + controller.diagnostic());
        }
        result.setText(busy ? "Working..." : !note.isEmpty() ? note : !controller.status().isEmpty()
                ? controller.status() : dirty() ? "Unapplied settings" : "");
    }

    private <T extends Actor> T control(T actor, String id) {
        actor.setName(id);
        focus.add(actor);
        return actor;
    }

    private VisTextButton button(String title, Runnable action) {
        var button = control(new VisTextButton(title), title);
        button.addListener(event -> {
            if (event instanceof ChangeEvent && event.getTarget() == button && (!busy || title.equals("Close"))) {
                action.run();
            }
            return false;
        });
        return button;
    }

    private void buttons(int indent, VisTextButton... actions) {
        var row = new VisTable();
        for (var button : actions) {
            row.add(button).width(button.getPrefWidth() + 24).height(28).padRight(8);
        }
        content.add(row).padLeft(indent).padTop(6).row();
    }

    private void title(String text) {
        var label = new VisLabel(text);
        label.setColor(ACCENT);
        content.add(label).padTop(10).row();
    }

    private void help(int indent, String message) {
        var label = new VisLabel(message);
        label.setColor(Color.LIGHT_GRAY);
        label.setWrap(true);
        content.add(label).growX().padLeft(indent).row();
    }

    private void field(Actor actor, String id, int indent) {
        if (actor instanceof VisCheckBox box) {
            box.left();
        }
        content.add(control(actor, id)).growX().minWidth(0).padTop(8).padLeft(indent).row();
    }

    private void clearPage() {
        header.clearChildren();
        content.clearChildren();
        footer.clearChildren();
        content.defaults().left().padRight(12).padBottom(4);
        scroll.setScrollY(0);
        focus.clear();
        if (getStage() != null) {
            getStage().setKeyboardFocus(this);
            getStage().setScrollFocus(scroll);
        }
    }

    private void page() {
        clearPage();
        reviewing = false;
        discarding = false;
        if (locked) {
            title("MCP Server");
            help(0, "Global controls are unavailable. No client profiles will be changed.");
        } else {
            tabRow(sections);
            switch (sections.getTabs().indexOf(sections.getActiveTab(), true)) {
                case 0 -> server();
                case 1 -> permissions();
                default -> clients();
            }
        }
        footer.add(result).minWidth(0).growX().padRight(10);
        if (!locked) {
            footer.add(button("Apply", this::apply)).size(100, 30).padRight(8);
        }
        footer.add(button("Close", this::close)).size(100, 30);
    }

    private void server() {
        title("Local server");
        field(enabled, "enabled", 0);
        field(auto, "auto", 20);
        help(20, "Automatic start requires the MCP server to be enabled.");
        title("Connection");
        var network = new VisTable();
        network.add(new VisLabel("Port")).padRight(12);
        network.add(control(port, "port")).width(88).height(24);
        network.add(new VisLabel("1024 - 65535    |    IPv4 loopback only")).padLeft(12);
        content.add(network).padTop(6).row();
        content.add(portHint).growX().row();
        hints();
        title("Server controls");
        help(0, "These actions use the applied settings. Apply changes before using them.");
        buttons(0, lifecycle("Start"), lifecycle("Stop"), lifecycle("Restart"));
        help(0, "Closing this window leaves a running server active.");
    }

    private void permissions() {
        title("All clients and all open projects");
        help(0, "Read access to scenes, assets and viewport captures is included when connected.");
        field(view, "view", 0);
        help(20, "Move the camera and frame entities.");
        field(edit, "edit", 0);
        help(20, "Edit scene objects and active HUD properties. Undo supported edits.");
        field(assets, "assets", 0);
        help(20, "Import images and create animations and particle effects, including previews.");
        if (assets.isChecked()) {
            content.add(new VisLabel("Asset import folder:")).padLeft(20).padTop(6).row();
            var row = new VisTable();
            row.add(control(directory, "import")).minWidth(0).growX().height(26);
            row.add(button("Browse...", this::browse)).width(94).height(28).padLeft(8);
            content.add(row).growX().padLeft(20).row();
            content.add(folderHint).growX().padLeft(20).row();
            hints();
            buttons(20, button("Open folder", () -> waitFor(controller.openFolder(directory.getText(), project),
                    message -> {
                        folderError = "";
                        hints();
                        note = message;
                        focus(directory);
                    })), button("Reset to default", () -> {
                directory.setText(standard);
                folderError = "";
                hints();
                focus(directory);
            }));
            help(20, "Your AI client places files here for Studio to import. Keep this folder outside your game project.");
        }
    }

    private void browse() {
        chooser = new StudioFileChooser(FileChooser.Mode.OPEN);
        chooser.setSelectionMode(FileChooser.SelectionMode.DIRECTORIES);
        chooser.setMultiSelectionEnabled(false);
        chooser.setSize(Math.min(800, width - 18), Math.min(600, height - 18));
        chooser.setListener(new FileChooserAdapter() {
            @Override
            public void selected(Array<FileHandle> files) {
                if (files.size == 1 && getStage() != null && !closing) {
                    directory.setText(files.first().file().getAbsolutePath());
                }
            }
        });
        getStage().addActor(chooser.fadeIn());
        chooser.centerWindow();
    }

    private int portValue() {
        try {
            return Integer.parseInt(port.getText());
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    private void hints() {
        portHint.clearChildren();
        folderHint.clearChildren();
        if (!portError.isEmpty()) {
            hint(portHint, portError);
        }
        int number = portValue();
        if (number >= 1024 && number <= 65535 && number != saved.port()) {
            hint(portHint, "Changing the port revokes existing access. Reconfigure each client afterwards.");
        }
        if (!folderError.isEmpty()) {
            hint(folderHint, folderError);
        }
    }

    private void hint(VisTable target, String message) {
        var label = new VisLabel(message);
        label.setColor(ERROR);
        label.setWrap(true);
        target.add(label).growX().row();
    }

    private void invalid(McpController.Field field, String message) {
        note = "";
        if (field == McpController.Field.PORT) {
            portError = message;
            sections.switchTab(0);
            hints();
            focus(port);
        } else if (field == McpController.Field.DIRECTORY && assets.isChecked()) {
            folderError = message;
            sections.switchTab(1);
            hints();
            focus(directory);
        } else {
            note = message;
        }
    }

    private void apply() {
        int number = portValue();
        if (number < 1024 || number > 65535) {
            invalid(McpController.Field.PORT, "Enter a port between 1024 and 65535.");
            return;
        }
        String path = directory.getText();
        if (assets.isChecked() && path.isBlank()) {
            invalid(McpController.Field.DIRECTORY, "Choose an import folder or reset to the default.");
            return;
        }
        if (!assets.isChecked() && saved.directory().isEmpty() && path.equals(standard)) {
            path = "";
        }
        var draft = new McpOptions(enabled.isChecked(), auto.isChecked(), number, view.isChecked(),
                edit.isChecked(), assets.isChecked(), path);
        applying = true;
        waitFor(controller.apply(draft, project), message -> {
            load();
            page();
            note = message;
            focus(findActor("Apply"));
        });
    }

    private VisTextButton lifecycle(String caption) {
        return button(caption, () -> run(controller.lifecycle(caption.toLowerCase(java.util.Locale.ROOT), project)));
    }

    private void clients() {
        tabRow(clients);
        client = switch (clients.getTabs().indexOf(clients.getActiveTab(), true)) {
            case 0 -> "codex";
            case 1 -> "claude";
            default -> "other";
        };
        boolean other = client.equals("other");
        boolean isCodex = client.equals("codex");
        String name = isCodex ? "Codex" : "Claude Code";
        title("Connection status");
        content.add(activity).growX().row();
        title("Configuration");
        if (other) {
            help(0, "Add a local Streamable HTTP server with Bearer authentication. Copy the token separately.");
            help(0, controller.generic());
            buttons(0, button("Copy URL", () -> copy(controller.options().url())),
                    button("Copy configuration", () -> copy(controller.generic())));
            field(otherSession, "temporary", 0);
            buttons(0, button("Create access", () -> preview(false)), button("Copy token", () ->
                    review("Copy hidden token?", "Other apps and clipboard history can read this secret. "
                            + "Clear the clipboard after pasting.", "Copy token now", () ->
                            run(controller.copyToken(value -> Gdx.app.getClipboard().setContents(value))))));
        } else {
            help(0, "User profile on this computer. Review before confirming, then reconnect your client.");
            var field = isCodex ? codex : claude;
            field.setMessageText("Optional: absolute path to a trusted " + client + ".exe");
            field(field, "executable", 0);
            if (isCodex) {
                field(codexSession, "temporary", 0);
            }
            buttons(0, button("Detect " + name, () -> waitFor(controller.detect(client, field.getText(), project),
                            message -> review(name + " detection", message, null, null))),
                    button("Configure " + name, () -> preview(false)), button("Copy configuration", () -> preview(false)));
            if (isCodex && codexSession.isChecked()) {
                buttons(0, button("Launch session", () -> review("Launch Codex?", "Only a new process started "
                        + "by Studio can inherit session access. Existing instances are unaffected.",
                        "Launch", () -> run(controller.launch(codex.getText())))));
            }
        }
        title("Access & diagnostics");
        buttons(0, button("Test connection", () -> run(controller.test())));
        help(0, "This tests a Studio handshake only. Client activity is tracked separately.");
        title("Manage access");
        var rotate = button("Rotate token", () -> change(true));
        var revoke = button("Revoke access", () -> change(false));
        if (other) {
            buttons(0, rotate, revoke);
        } else {
            buttons(0, rotate, revoke, button("Remove configuration", () -> preview(true)));
        }
    }

    private void preview(boolean remove) {
        String exe = switch (client) {
            case "codex" -> codex.getText();
            case "claude" -> claude.getText();
            default -> "";
        };
        boolean session = client.equals("other") ? otherSession.isChecked() : client.equals("codex") && codexSession.isChecked();
        waitFor(controller.preview(client, remove, !session, exe, project), this::preview);
    }

    private void preview(ClientChange change) {
        review("Review configuration", change.preview(), change.remove() ? "Confirm removal" : "Confirm configuration",
                () -> run(controller.confirm(change, project)));
        buttons(0, button("Copy snippet", () -> copy(change.snippet())));
    }

    private void copy(String value) {
        Gdx.app.getClipboard().setContents(value);
        note = "Copied without credentials.";
    }

    private void change(boolean rotate) {
        review(rotate ? "Rotate token?" : "Revoke access?", "This invalidates the current token and all open sessions "
                + "for " + client + ". Other clients keep their access.", rotate ? "Confirm rotation" : "Confirm revocation",
                () -> run(controller.changeKey(client, rotate)));
    }

    private void review(String heading, String body, String label, Runnable confirm) {
        returnTo = getStage().getKeyboardFocus();
        clearPage();
        reviewing = true;
        title(heading);
        help(0, body);
        footer.add(result).growX().minWidth(0).padRight(10);
        var cancel = button(confirm == null ? "Back" : "Cancel", this::back);
        footer.add(cancel).size(100, 30);
        if (confirm != null) {
            footer.add(button(label, confirm)).height(30).padLeft(8).minWidth(156);
        }
        focus(cancel);
    }

    private void back() {
        String target = returnTo == null ? null : returnTo.getName();
        page();
        Actor previous = target == null ? null : findActor(target);
        focus(previous == null || previous == this ? findActor(sections.getActiveTab().getTabTitle()) : previous);
    }

    @Override
    protected void close() {
        if (applying || closing || chooser != null || busy && dirty()) {
            return;
        }
        if (discarding) {
            back();
        } else if (dirty()) {
            review("Discard unapplied settings?", "The server and permission changes you made here have not been applied.",
                    "Discard changes", this::dismiss);
            discarding = true;
            VisTextButton keep = findActor("Cancel");
            keep.setText("Keep editing");
            keep.setName("Keep editing");
        } else {
            dismiss();
        }
    }

    private void dismiss() {
        closing = true;
        fadeOut();
    }

    private void run(CompletableFuture<String> future) {
        waitFor(future, message -> {
            if (reviewing) {
                back();
            }
            note = message;
        });
    }

    private <T> void waitFor(CompletableFuture<T> task, Consumer<T> success) {
        busy = true;
        for (var field : List.of(directory, port, codex, claude)) {
            field.setDisabled(true);
        }
        task.whenComplete((value, error) -> Gdx.app.postRunnable(() -> {
            if (getStage() == null || closing) {
                return;
            }
            busy = false;
            applying = false;
            for (var field : List.of(directory, port, codex, claude)) {
                field.setDisabled(false);
            }
            if (error == null) {
                success.accept(value);
            } else if (error instanceof McpController.SettingsFailure failure) {
                if (failure.field() == McpController.Field.MANUAL_CODEX) {
                    var snippet = "[mcp_servers.pixscape]\nurl = \"" + controller.options().url()
                            + "\"\nbearer_token_env_var = \"PIXSCAPE_LOCAL_TOKEN\"";
                    review("Manual Codex configuration", failure.getMessage() + "\n\n" + snippet
                            + "\n\nChoose a free name. Use Other MCP Client for a separate token. "
                            + "Supply it to the client process only. Do not put it in TOML.", null, null);
                    buttons(0, button("Copy snippet", () -> copy(snippet)));
                } else {
                    invalid(failure.field(), failure.getMessage());
                }
            } else {
                note = error.getMessage();
            }
        }));
    }
}
