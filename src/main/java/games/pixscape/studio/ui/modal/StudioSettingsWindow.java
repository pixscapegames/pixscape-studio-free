package games.pixscape.studio.ui.modal;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.ui.Button;
import com.badlogic.gdx.scenes.scene2d.utils.ChangeListener.ChangeEvent;
import com.badlogic.gdx.math.Vector2;
import com.kotcrab.vis.ui.widget.VisCheckBox;
import com.kotcrab.vis.ui.widget.VisLabel;
import com.kotcrab.vis.ui.widget.VisScrollPane;
import com.kotcrab.vis.ui.widget.VisTable;
import com.kotcrab.vis.ui.widget.VisTextButton;
import com.kotcrab.vis.ui.widget.VisTextField;
import games.pixscape.studio.mcp.ClientChange;
import games.pixscape.studio.mcp.McpController;
import games.pixscape.studio.mcp.McpOptions;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/** Global settings. A draft can be discarded without reverting an explicitly confirmed client action. */
public final class StudioSettingsWindow extends StudioModalWindow {
    private static final Color RUNNING = new Color(0.52f, 0.88f, 0.68f, 1);
    private static final Color ACCENT = new Color(0.44f, 0.83f, 0.98f, 1);
    private final McpController controller;
    private final String project;
    private final VisTable content = new VisTable();
    private final VisScrollPane scroll = new VisScrollPane(content);
    private final VisLabel state = new VisLabel("");
    private final VisLabel activity = new VisLabel("");
    private final VisLabel result = new VisLabel("");
    private final VisCheckBox enabled = new VisCheckBox("Enable MCP server");
    private final VisCheckBox auto = new VisCheckBox("Start automatically when Studio opens");
    private final VisCheckBox view = new VisCheckBox("Control view - frame entities and move the camera");
    private final VisCheckBox edit = new VisCheckBox("Edit scenes - selection, layers, batches, previews, delete and Undo");
    private final VisCheckBox assets = new VisCheckBox("Create and import assets, including previews");
    private final VisTextField port = new VisTextField();
    private final VisTextField directory = new VisTextField();
    private final VisTextField codex = new VisTextField();
    private final VisTextField claude = new VisTextField();
    private final VisCheckBox temporary = new VisCheckBox("Session only (no Windows vault)");
    private final ArrayList<Actor> focus = new ArrayList<>();
    private boolean clients;
    private String client = "codex";
    private boolean busy;
    private boolean reviewing;
    private boolean locked;
    private float width;
    private float height;
    private String note = "";

    public StudioSettingsWindow(McpController controller, String project) {
        super("Studio Settings  /  AI Integration");
        this.controller = controller;
        this.project = project;
        setName("studio-settings");
        scroll.setScrollingDisabled(true, false);
        scroll.setFadeScrollBars(false);
        scroll.setFlickScroll(false);
        content.top().left();
        padTop(40);
        defaults().pad(6, 18, 6, 18);
        state.setWrap(true);
        result.setWrap(true);
        activity.setWrap(true);
        add(state).growX().row();
        add(scroll).minSize(0).grow().row();
        add(result).growX().padBottom(14);
        temporary.addListener(event -> {
            if (event instanceof ChangeEvent && client.equals("codex")) {
                Gdx.app.postRunnable(this::page);
            }
            return false;
        });
        load();
        page();
        addCaptureListener(event -> {
            if (!(event instanceof InputEvent key) || key.getType() != InputEvent.Type.keyDown) {
                return false;
            }
            int code = key.getKeyCode();
            if (code == Input.Keys.ESCAPE) {
                if (reviewing && !busy) {
                    page();
                } else {
                    fadeOut();
                }
            } else if (code == Input.Keys.TAB && !focus.isEmpty()) {
                int index = focus.indexOf(getStage().getKeyboardFocus());
                int delta = Gdx.input.isKeyPressed(Input.Keys.SHIFT_LEFT) || Gdx.input.isKeyPressed(Input.Keys.SHIFT_RIGHT) ? -1 : 1;
                Actor actor = focus.get(Math.floorMod(index + delta, focus.size()));
                getStage().setKeyboardFocus(actor);
                Vector2 pos = actor.localToAscendantCoordinates(content, new Vector2());
                scroll.scrollTo(pos.x, pos.y, actor.getWidth(), actor.getHeight(), false, true);
            } else if ((code == Input.Keys.ENTER || code == Input.Keys.SPACE)
                    && key.getTarget() instanceof Button button && !button.isDisabled()) {
                button.toggle();
            } else {
                return false;
            }
            event.stop();
            return true;
        });
    }

    private void load() {
        locked = controller.locked();
        var values = controller.options();
        enabled.setChecked(values.enabled());
        auto.setChecked(values.autoStart());
        port.setText(Integer.toString(values.port()));
        view.setChecked(values.view());
        edit.setChecked(values.edit());
        assets.setChecked(values.assets());
        directory.setText(values.directory());
    }

    @Override
    public void act(float delta) {
        super.act(delta);
        if (getStage() == null) {
            return;
        }
        if (locked != controller.locked()) {
            load();
            page();
        }
        if (width != getStage().getWidth() || height != getStage().getHeight()) {
            width = getStage().getWidth();
            height = getStage().getHeight();
            setSize(Math.min(744, width - 18), Math.min(646, height - 18));
            centerWindow();
            getStage().setKeyboardFocus(this);
            getStage().setScrollFocus(scroll);
        }
        boolean running = controller.running();
        state.setColor(running ? RUNNING : Color.LIGHT_GRAY);
        state.setText((running ? "Server running" : "Server stopped") + "    " + controller.options().url()
                + "    |    Streamable HTTP");
        activity.setText(controller.clientStatus(client) + "\n" + controller.diagnostic());
        result.setText(busy ? "Checking..." : !note.isEmpty() ? note : controller.status().isEmpty()
                ? "Esc to close. Unapplied settings will be discarded." : controller.status());
    }

    private <T extends Actor> T control(T actor, String id) {
        actor.setName(id);
        focus.add(actor);
        return actor;
    }

    private VisTextButton button(String title, Runnable action) {
        var button = control(new VisTextButton(title), title);
        if (title.equals(clients ? "AI Clients" : "MCP Server") || title.equals(switch (client) {
            case "codex" -> "OpenAI Codex (Local)";
            case "claude" -> "Claude Code (Local)";
            default -> "Other MCP Client";
        })) {
            button.getLabel().setColor(ACCENT);
        }
        button.addListener(event -> {
            if (event instanceof ChangeEvent && event.getTarget() == button && !busy) {
                action.run();
            }
            return false;
        });
        return button;
    }

    private void buttons(VisTextButton... actions) {
        var row = new VisTable();
        for (var button : actions) {
            row.add(button).minWidth(0).growX().height(29).padRight(5);
        }
        content.add(row).growX().padTop(4).row();
    }

    private void title(String text) {
        var label = new VisLabel(text);
        label.setColor(ACCENT);
        content.add(label).left().padTop(10).row();
    }

    private void text(String message) {
        var label = new VisLabel(message);
        label.setWrap(true);
        content.add(label).growX().padTop(4).row();
    }

    private void field(Actor actor, String id) {
        if (actor instanceof VisCheckBox box) {
            box.left();
        }
        content.add(control(actor, id)).growX().minWidth(0).padTop(6).row();
    }

    private void clearPage() {
        content.clearChildren();
        content.defaults().left().padRight(12).padBottom(3);
        scroll.setScrollY(0);
        focus.clear();
        note = "";
        if (getStage() != null) {
            getStage().setKeyboardFocus(this);
            getStage().setScrollFocus(scroll);
        }
    }

    private void page() {
        clearPage();
        reviewing = false;
        if (locked) {
            title("MCP Server");
            text(controller.status());
            text("Global controls are unavailable. No client profiles will be changed.");
        } else {
            buttons(button("MCP Server", () -> switchTab(false)), button("AI Clients", () -> switchTab(true)));
            if (clients) {
                clients();
            } else {
                server();
            }
        }
        buttons(button("Close", this::fadeOut));
    }

    private void switchTab(boolean next) {
        clients = next;
        page();
    }

    private void server() {
        title("Local server");
        field(enabled, "enabled");
        field(auto, "auto");
        var network = new VisTable();
        network.add(new VisLabel("Port   ")).left();
        network.add(control(port, "port")).width(90);
        network.add(new VisLabel("   1024 - 65535    |    IPv4 loopback only")).expandX().left();
        content.add(network).growX().padTop(4).row();
        buttons(lifecycle("Start"), lifecycle("Stop"), lifecycle("Restart"));
        text("Start and Stop take effect immediately. Closing this window leaves the server running.");
        title("Permissions for all clients and all open projects");
        text("Read scenes, assets and viewport captures whenever access is enabled.");
        field(view, "view");
        field(edit, "edit");
        field(assets, "assets");
        directory.setMessageText("Absolute import folder outside the project");
        field(directory, "import");
        text("Changing the port revokes existing access. Reconfigure each client afterwards.");
        buttons(button("Apply", () -> {
            try {
                var draft = new McpOptions(enabled.isChecked(), auto.isChecked(), Integer.parseInt(port.getText()),
                        view.isChecked(), edit.isChecked(), assets.isChecked(), directory.getText().strip());
                waitFor(controller.apply(draft, project), message -> {
                    load();
                    note = message;
                });
            } catch (IllegalArgumentException invalid) {
                note = "Check the port and supply an import folder if asset creation is enabled.";
            }
        }));
    }

    private VisTextButton lifecycle(String caption) {
        return button(caption, () -> run(controller.lifecycle(caption.toLowerCase(java.util.Locale.ROOT), project)));
    }

    private void clients() {
        buttons(select("OpenAI Codex (Local)", "codex"), select("Claude Code (Local)", "claude"),
                select("Other MCP Client", "other"));
        boolean other = client.equals("other");
        boolean isCodex = client.equals("codex");
        String name = isCodex ? "Codex" : "Claude Code";
        title(other ? "Other MCP Client  /  pixscape" : name + "  /  user scope");
        content.add(activity).growX().row();
        if (other) {
            text("On this PC, add a Streamable HTTP server. Paste the URL and choose Bearer authentication. "
                    + "Create access, then copy the token separately into the client's secret field.");
            title("Example only - formats vary");
            text(controller.generic());
            buttons(button("Copy URL", () -> copy(controller.options().url())),
                    button("Copy configuration", () -> copy(controller.generic())));
            field(temporary, "temporary");
            buttons(button("Create access", () -> preview(false)), button("Copy token", () ->
                    review("Copy hidden token?", "Other apps and clipboard history can read this secret. "
                            + "Clear the clipboard after pasting.", "Copy token now", () ->
                            run(controller.copyToken(value -> Gdx.app.getClipboard().setContents(value))))));
        } else {
            text("Local client only. Review the user profile change before confirming. Reopen or reconnect afterwards.");
            var field = isCodex ? codex : claude;
            field.setMessageText("Optional: absolute path to a trusted " + client + ".exe");
            field(field, "executable");
            buttons(button("Detect " + name, () -> waitFor(controller.detect(client, field.getText(), project),
                            message -> review(name + " detection", message, null, null))),
                    button("Configure " + name, () -> preview(false)));
            if (isCodex) {
                field(temporary, "temporary");
                if (temporary.isChecked()) {
                    buttons(button("Launch session", () -> review("Launch Codex?", "Only a new process started "
                            + "by Studio can inherit session access. Existing instances are unaffected.",
                            "Launch", () -> run(controller.launch(codex.getText())))));
                }
            }
            buttons(button("Copy configuration", () -> preview(false)), button("Remove configuration", () -> preview(true)));
        }
        title("Access and diagnosis");
        buttons(button("Test connection", () -> run(controller.test())),
                button("Rotate token", () -> change(true)), button("Revoke access", () -> change(false)));
        text("Test connection runs a Studio handshake only. Client activity is tracked separately.");
    }

    private VisTextButton select(String label, String key) {
        return button(label, () -> {
            client = key;
            page();
        });
    }

    private void preview(boolean remove) {
        String exe = client.equals("codex") ? codex.getText() : claude.getText();
        waitFor(controller.preview(client, remove, !temporary.isChecked(), exe, project), this::preview);
    }

    private void preview(ClientChange change) {
        review("Review configuration", change.preview(), change.remove() ? "Confirm removal" : "Confirm configuration",
                () -> run(controller.confirm(change, project)));
        buttons(button("Copy snippet", () -> copy(change.snippet())));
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
        clearPage();
        reviewing = true;
        title(heading);
        text(body);
        if (confirm == null) {
            buttons(button("Back", this::page));
        } else {
            buttons(button("Cancel", this::page), button(label, confirm));
        }
    }

    private void run(CompletableFuture<String> future) {
        waitFor(future, message -> {
            page();
            note = message;
        });
    }

    private <T> void waitFor(CompletableFuture<T> task, Consumer<T> success) {
        busy = true;
        task.whenComplete((value, error) -> Gdx.app.postRunnable(() -> {
            busy = false;
            if (getStage() == null) {
                return;
            }
            if (error == null) {
                success.accept(value);
            } else {
                note = error.getMessage();
                if (client.equals("codex") && (note.contains("TOML") || note.contains("MCP table"))) {
                    var snippet = "[mcp_servers.pixscape]\nurl = \"" + controller.options().url()
                            + "\"\nbearer_token_env_var = \"PIXSCAPE_LOCAL_TOKEN\"";
                    review("Manual Codex configuration", note + "\n\n" + snippet
                            + "\n\nChoose a free name. Use Other MCP Client for a separate token. "
                            + "Supply it to the client process only. Do not put it in TOML.", null, null);
                    buttons(button("Copy snippet", () -> copy(snippet)));
                }
            }
        }));
    }
}
