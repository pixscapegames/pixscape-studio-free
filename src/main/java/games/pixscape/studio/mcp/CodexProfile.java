package games.pixscape.studio.mcp;

import org.tomlj.Toml;
import org.tomlj.TomlTable;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/** Parse the entire TOML, but splice only a verified, Studio-owned block. */
final class CodexProfile {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path file;
    private final ClientVault vault;

    CodexProfile(Path file, ClientVault vault) {
        this.file = file;
        this.vault = vault;
    }

    static final class ManualConfiguration extends IOException {
        ManualConfiguration(String message) {
            super(message);
        }
    }

    private static String text(byte[] bytes) throws IOException {
        return bytes == null ? "" : StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
    }

    private static TomlTable parse(String text) throws IOException {
        var parsed = Toml.parse(text.startsWith("\ufeff") ? text.substring(1) : text);
        if (parsed.hasErrors()) {
            throw new ManualConfiguration("Invalid TOML. No changes. Use the manual configuration.");
        }
        Object servers = parsed.get("mcp_servers");
        if (servers != null && !(servers instanceof TomlTable)) {
            throw new ManualConfiguration("The MCP table is not editable. Use the manual configuration.");
        }
        return parsed.getTableOrEmpty("mcp_servers");
    }

    private static boolean owns(String original, ClientLink link) throws IOException {
        int start = original.indexOf(link.block());
        if (start < 0 || start != original.lastIndexOf(link.block()) || link.block().isBlank()) {
            return false;
        }
        var servers = parse(original);
        Object entry = servers.get(List.of(link.name()));
        var expected = parse(link.block()).get(List.of(link.name()));
        if (!(entry instanceof TomlTable table) || !(expected instanceof TomlTable wanted)
                || !wanted.keySet().equals(Set.of("url", link.persistent() ? "http_headers_helper" : "bearer_token_env_var"))
                || !table.toJson().equals(wanted.toJson())) {
            return false;
        }
        int offset = start + link.block().indexOf("[mcp_servers.");
        var position = servers.inputPositionOf(List.of(link.name()));
        return offset >= 0 && position != null && position.line() == 1 + original.substring(0, offset).chars()
                .filter(c -> c == '\n').count();
    }

    boolean detected(ClientLink link) throws IOException {
        return file.toString().equals(link.target()) && owns(text(ProfileFiles.read(file)), link);
    }

    ClientChange preview(ClientLink old, int port, boolean remove, boolean persistent, Path exe) throws IOException {
        byte[] bytes = ProfileFiles.read(file);
        String original = text(bytes);
        var table = parse(original);
        String digest = ProfileFiles.fingerprint(bytes);
        if (old != null && (!file.toString().equals(old.target()) || !owns(original, old))) {
            throw new IOException("Conflict: managed entry changed or profile moved. Revoke separately.");
        }
        if (remove) {
            if (old == null) {
                throw new IOException("No managed entry to remove.");
            }
            return new ClientChange(old, digest, true, false, exe);
        }
        if (old != null && old.usable(port) && old.persistent() == persistent) {
            return new ClientChange(old, digest, false, true, exe);
        }
        String name = old == null ? "pixscape" : old.name();
        if (old == null) {
            for (int i = 2; table.keySet().contains(name); i++) {
                if (i > 9999) {
                    throw new IOException("Choose a free name manually.");
                }
                name = "pixscape-" + i;
            }
        }
        var id = ClientLink.newId();
        String eol = original.contains("\r\n") ? "\r\n" : "\n";
        String base = without(original, old);
        String prefix = base.isEmpty() || base.endsWith("\n") ? "" : eol;
        String auth = persistent ? "http_headers_helper = " + JSON.writeValueAsString(vault.command("codex", id, port, name))
                : "bearer_token_env_var = \"PIXSCAPE_CODEX_SESSION\"";
        String block = prefix + "# Pixscape Studio " + id + eol + "[mcp_servers." + name + "]" + eol
                + "url = \"http://127.0.0.1:" + port + "/mcp\"" + eol + auth + eol + "# End Pixscape Studio" + eol;
        var link = new ClientLink("codex", id, name, port, file.toString(), block,
                true, persistent, old == null ? bytes == null : old.created());
        if (!owns(base + block, link)) {
            throw new ManualConfiguration("Unsafe TOML layout. Use the manual configuration.");
        }
        return new ClientChange(link, digest, false, false, exe);
    }

    private static String without(String original, ClientLink old) throws IOException {
        if (old == null) {
            return original;
        }
        if (!owns(original, old)) {
            throw new IOException("Conflict: the managed entry changed.");
        }
        int start = original.indexOf(old.block());
        String suffix = original.substring(start + old.block().length());
        String separator = old.block().substring(0, old.block().indexOf('#'));
        String result = original.substring(0, start) + (suffix.isEmpty() ? "" : separator) + suffix;
        if (parse(result).keySet().contains(old.name())) {
            throw new IOException("Conflicting MCP definitions.");
        }
        return result;
    }

    Runnable apply(ClientChange plan, ClientLink old) throws IOException {
        byte[] before = ProfileFiles.read(file);
        if (!ProfileFiles.fingerprint(before).equals(plan.fingerprint())) {
            throw new IOException("Codex profile changed. Preview again.");
        }
        if (plan.unchanged()) {
            return () -> {};
        }
        String base = without(text(before), old);
        var link = plan.link();
        String result = plan.remove() ? base : base + link.block();
        if (!plan.remove() && !owns(result, link)) {
            throw new ManualConfiguration("Unsafe TOML layout.");
        }
        byte[] after = result.isEmpty() && link.created() ? null : result.getBytes(StandardCharsets.UTF_8);
        ProfileFiles.replace(file, before, after);
        return () -> {
            try {
                ProfileFiles.replace(file, after, before);
            } catch (IOException changed) {
                throw new IllegalStateException("Profile changed during recovery. Check Codex.");
            }
        };
    }
}
