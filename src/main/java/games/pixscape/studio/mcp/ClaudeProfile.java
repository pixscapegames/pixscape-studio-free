package games.pixscape.studio.mcp;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Claude Code owns its JSON. Studio never writes this file, including during compensation. */
final class ClaudeProfile {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path file;
    private final ClientVault vault;
    private final String project;

    ClaudeProfile(Path file, ClientVault vault, String project) {
        this.file = file;
        this.vault = vault;
        this.project = project;
    }

    private static ObjectNode parse(byte[] bytes) throws IOException {
        if (bytes == null) {
            return JSON.createObjectNode();
        }
        if (JSON.readTree(bytes) instanceof ObjectNode obj && (!obj.has("mcpServers") || obj.get("mcpServers").isObject())) {
            return obj;
        }
        throw new IOException("Unknown Claude Code profile format. Use Other MCP Client.");
    }

    private Set<String> competing(ObjectNode profile) throws IOException {
        var names = new HashSet<String>();
        for (var scope : profile.path("projects")) {
            names.addAll(scope.path("mcpServers").propertyNames());
        }
        if (!project.isBlank()) {
            for (var base = Path.of(project); base != null; base = base.getParent()) {
                names.addAll(parse(ProfileFiles.read(base.resolve(".mcp.json"))).path("mcpServers").propertyNames());
            }
        }
        var policy = Path.of(System.getenv().getOrDefault("ProgramData", "C:\\ProgramData"), "ClaudeCode");
        if (Files.exists(policy.resolve("managed-mcp.json")) || Files.exists(policy.resolve("managed-settings.json"))
                || Files.exists(policy.resolve("managed-settings.d"))) {
            throw new IOException("Managed Claude Code configuration. Check your administrator's policy.");
        }
        return names;
    }

    private static boolean owns(ObjectNode root, ClientLink link) {
        return JSON.readTree(link.block()).equals(root.path("mcpServers").path(link.name()));
    }

    boolean detected(ClientLink link) throws IOException {
        return file.toString().equals(link.target()) && owns(parse(ProfileFiles.read(file)), link);
    }

    ClientChange preview(ClientLink old, int port, boolean remove, Path exe) throws IOException {
        var bytes = ProfileFiles.read(file);
        var root = parse(bytes);
        var names = competing(root);
        var digest = ProfileFiles.fingerprint(bytes);
        if (old != null && (!file.toString().equals(old.target()) || names.contains(old.name()) || !owns(root, old))) {
            throw new IOException("Conflict: entry, scope or profile changed. Revoke separately.");
        }
        if (remove && old == null) {
            throw new IOException("No user entry to remove.");
        }
        if (remove || old != null && old.usable(port)) {
            return new ClientChange(old, digest, remove, !remove, exe);
        }
        if (old != null) {
            throw new IOException("Remove the stale Claude Code entry first, then configure again.");
        }
        names.addAll(root.path("mcpServers").propertyNames());
        String name = "pixscape";
        for (int i = 2; names.contains(name); i++) {
            if (i > 9999) {
                throw new IOException("No free server name.");
            }
            name = "pixscape-" + i;
        }
        String id = ClientLink.newId();
        String block = JSON.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("type", "http",
                "url", "http://127.0.0.1:" + port + "/mcp", "headersHelper", vault.command("claude", id, port, name)));
        return new ClientChange(new ClientLink("claude", id, name, port, file.toString(), block,
                true, true, bytes == null), digest, false, false, exe);
    }

    private static ObjectNode others(ObjectNode root, String name) {
        var copy = root.deepCopy();
        if (copy.get("mcpServers") instanceof ObjectNode servers) {
            servers.remove(name);
            if (servers.isEmpty()) {
                copy.remove("mcpServers");
            }
        }
        return copy;
    }

    Runnable apply(ClientChange plan) throws IOException {
        var exe = plan.executable();
        LocalCli.compatible(exe, "claude");
        return execute(plan, true);
    }

    private Runnable execute(ClientChange plan, boolean compensate) throws IOException {
        var before = ProfileFiles.read(file);
        var root = parse(before);
        var link = plan.link();
        String name = link.name();
        if (!plan.fingerprint().equals(ProfileFiles.fingerprint(before)) || competing(root).contains(name)
                || (plan.remove() || plan.unchanged() ? !owns(root, link) : root.path("mcpServers").has(name))) {
            throw new IOException("Claude Code configuration changed. Review again.");
        }
        if (plan.unchanged()) {
            return () -> {};
        }
        var args = plan.remove() ? List.of("mcp", "remove", name, "--scope", "user")
                : List.of("mcp", "add-json", name, link.block(), "--scope", "user");
        try {
            LocalCli.run(plan.executable(), args, false);
        } catch (IOException uncertain) {
            // A timeout may follow a successful write. Only the resulting profile decides.
        }
        byte[] after = ProfileFiles.read(file);
        var updated = parse(after);
        if (!others(root, name).equals(others(updated, name)) || competing(updated).contains(name)
                || (plan.remove() ? updated.path("mcpServers").has(name) : !owns(updated, link))) {
            throw new IOException("Cannot verify Claude Code user entry or other settings. Inspect before retrying.");
        }
        return () -> {
            if (compensate) {
                try {
                    execute(new ClientChange(link, ProfileFiles.fingerprint(after), !plan.remove(), false, plan.executable()), false);
                } catch (IOException failure) {
                    throw new IllegalStateException("Profile changed. Check Claude Code.");
                }
            }
        };
    }
}
