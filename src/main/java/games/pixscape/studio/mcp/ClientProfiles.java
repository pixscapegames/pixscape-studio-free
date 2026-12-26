package games.pixscape.studio.mcp;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Serial, local settings transactions. Only this object retains decrypted client keys. */
final class ClientProfiles {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES).build();
    private final Path file;
    private final ClientVault vault;
    private final Path codex;
    private final Path claude;
    private final Map<String, String> tokens = new HashMap<>();
    private byte[] original;
    private volatile McpPreferences state = new McpPreferences(McpOptions.DEFAULT, Map.of());

    ClientProfiles(Path root, Path codex, Path claude) {
        this.codex = codex;
        this.claude = claude;
        this.file = root.resolve("settings.json");
        vault = new ClientVault(root);
    }

    McpPreferences state() {
        return state;
    }

    boolean load() throws IOException {
        original = ProfileFiles.read(file);
        if (original == null) {
            return true;
        }
        var parsed = JSON.readValue(original, McpPreferences.class);
        var links = new HashMap<>(parsed.links());
        boolean unlocked = true;
        for (var link : parsed.links().values()) {
            if (link.active()) {
                if (link.persistent()) {
                    try {
                        tokens.put(link.client(), vault.load(link));
                        continue;
                    } catch (IOException failure) {
                        unlocked = false;
                    }
                }
                links.put(link.client(), link.revoked());
            }
        }
        state = new McpPreferences(parsed.options(), links);
        return unlocked;
    }

    private void save(McpOptions options, Map<String, ClientLink> links) throws IOException {
        var next = new McpPreferences(options, links);
        var bytes = JSON.writeValueAsBytes(next);
        if (!next.equals(JSON.readValue(bytes, McpPreferences.class))) {
            throw new IOException("Cannot verify preferences.");
        }
        ProfileFiles.replace(file, original, bytes);
        original = bytes;
        state = next;
    }

    void check() throws IOException {
        if (!Arrays.equals(ProfileFiles.read(file), original)) {
            throw new IOException("Studio settings changed in another instance. Reopen Studio.");
        }
    }

    boolean protectedDirectory(Path path) {
        Path home = Path.of(System.getProperty("user.home"));
        return file.startsWith(path) || path.startsWith(file.getParent())
                || codex.startsWith(path) || codex.isAbsolute() && path.startsWith(codex.getParent())
                || claude.startsWith(path) || path.startsWith(home.resolve(".claude"))
                || claude.isAbsolute() && !home.equals(claude.getParent()) && path.startsWith(claude.getParent());
    }

    void authorize(McpAccess access) {
        tokens.forEach(access::replace);
    }

    void saveOptions(McpOptions options) throws IOException {
        var links = new HashMap<>(state.links());
        boolean moved = options.port() != state.options().port();
        if (moved) {
            links.replaceAll((key, link) -> link.revoked());
        }
        save(options, links);
        if (moved) {
            tokens.clear();
            for (var entry : links.values()) {
                discard(entry);
            }
        }
    }

    private void discard(ClientLink link) {
        if (link != null && link.persistent()) {
            try {
                vault.remove(link);
            } catch (IOException ignored) {
                // A tombstone in the verified preferences prevents reactivation.
            }
        }
    }

    String inspect(String client, String selected, String project) throws IOException {
        Path exe = LocalCli.find(client, selected);
        var link = state.links().get(client);
        boolean isCodex = client.equals("codex");
        Path path = isCodex ? codex : claude;
        ProfileFiles.check(path);
        boolean detected = link != null && (isCodex ? new CodexProfile(path, vault).detected(link)
                : new ClaudeProfile(path, vault, project).detected(link));
        String status = "User profile " + (Files.exists(path) ? "found" : "absent") + " • " + path
                + "\nConfiguration detected: " + (detected ? "yes" : link == null ? "no managed entry" : "conflict")
                + "\nCLI: " + (exe == null ? "not found. Select an installation or copy a snippet." : exe);
        if (exe != null) {
            try {
                status += "\nCLI " + LocalCli.compatible(exe, client) + " • helper supported. Desktop not verified.";
            } catch (IOException incompatible) {
                status += "\n" + (incompatible.getClass() == IOException.class ? incompatible.getMessage()
                        : "CLI inaccessible. Select an installation or use Other MCP Client.");
            } catch (RuntimeException incompatible) {
                status += "\nCompatibility unknown. Try Other MCP Client.";
            }
        }
        return status;
    }

    ClientChange preview(String client, boolean remove, boolean persistent, String selected,
                         String project) throws IOException {
        check();
        var old = state.links().get(client);
        int port = state.options().port();
        if (client.equals("other")) {
            if (remove) {
                throw new IOException("Use Revoke access.");
            }
            return new ClientChange(new ClientLink(client, ClientLink.newId(), "pixscape", port, "",
                    generic(), true, persistent, false), "", false, false, null);
        }
        Path exe = LocalCli.find(client, selected);
        return switch (client) {
            case "codex" -> new CodexProfile(codex, vault).preview(old, port, remove, persistent, exe);
            case "claude" -> new ClaudeProfile(claude, vault, project).preview(old, port, remove, exe);
            default -> throw new IOException("Unknown client.");
        };
    }

    String generic() {
        return "{ \"type\": \"http\", \"url\": \"" + state.options().url()
                + "\", \"headers\": { \"Authorization\": \"Bearer <YOUR_TOKEN>\" } }";
    }

    String apply(ClientChange plan, String project) throws IOException {
        check();
        var link = plan.link();
        String key = link.client();
        var old = state.links().get(key);
        if (plan.remove() ? !link.equals(old) : link.port() != state.options().port() || !state.options().enabled()) {
            throw new IOException("Settings changed. Review again.");
        }
        if (key.equals("codex") && !plan.remove() && link.persistent() && plan.executable() != null) {
            LocalCli.compatible(plan.executable(), key);
        }
        Runnable rollback = switch (key) {
            case "codex" -> new CodexProfile(codex, vault).apply(plan, old);
            case "claude" -> new ClaudeProfile(claude, vault, project).apply(plan);
            default -> () -> {};
        };
        if (plan.unchanged()) {
            return "Already configured. No changes.";
        }
        var links = new HashMap<>(state.links());
        String token = plan.remove() ? null : ClientVault.token();
        try {
            if (plan.remove()) {
                links.remove(key);
            } else {
                if (link.persistent()) {
                    vault.store(link, token);
                }
                links.put(key, link);
            }
            save(state.options(), links);
        } catch (IOException | RuntimeException failure) {
            if (!plan.remove()) {
                discard(link);
            }
            rollback.run();
            throw failure;
        }
        if (plan.remove()) {
            tokens.remove(key);
        } else {
            tokens.put(key, token);
        }
        discard(old);
        return plan.remove() ? "Configuration removed. Access revoked."
                : key.equals("other") ? "Access created. Copy token separately."
                : "Configuration detected. Reconnect or reopen the client.";
    }

    void changeKey(String client, boolean rotate) throws IOException {
        check();
        ClientLink link = state.links().get(client);
        if (link == null || !link.active()) {
            throw new IOException("No active access. Configure first.");
        }
        if (rotate) {
            if (client.equals("codex") && !new CodexProfile(codex, vault).detected(link)
                    || client.equals("claude") && !new ClaudeProfile(claude, vault, "").detected(link)) {
                throw new IOException("Profile conflict. Revoke separately.");
            }
            var token = ClientVault.token();
            if (link.persistent()) {
                var old = ProfileFiles.read(vault.file(link));
                try {
                    vault.store(link, token);
                } catch (IOException failure) {
                    ProfileFiles.replace(vault.file(link), ProfileFiles.read(vault.file(link)), old);
                    throw failure;
                }
            }
            tokens.put(client, token);
        } else {
            var links = new HashMap<>(state.links());
            links.put(client, link.revoked());
            save(state.options(), links);
            tokens.remove(client);
            discard(link);
        }
    }

    String token(String client) {
        return tokens.get(client);
    }

    void launch(String selected) throws IOException {
        var link = state.links().get("codex");
        if (link == null || !link.active() || link.persistent() || !new CodexProfile(codex, vault).detected(link)) {
            throw new IOException("Configure session-only Codex access first.");
        }
        vault.launchSession(LocalCli.find("codex", selected), tokens.get("codex"));
    }

    void clear() {
        tokens.clear();
    }
}
