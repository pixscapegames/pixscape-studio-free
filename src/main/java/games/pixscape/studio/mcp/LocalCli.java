package games.pixscape.studio.mcp;

import tools.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Only invoke an absolute native executable, from a neutral, private working directory. */
final class LocalCli {
    private static final ObjectMapper JSON = new ObjectMapper();

    private LocalCli() {
    }

    static Path find(String client, String selected) throws IOException {
        String name = client + (File.separatorChar == '\\' ? ".exe" : "");
        if (!selected.isBlank()) {
            var path = Path.of(selected);
            if (!path.isAbsolute() || !path.getFileName().toString().equalsIgnoreCase(name)
                    || !Files.isRegularFile(path) || !Files.isExecutable(path)) {
                throw new IOException("Choose a trusted, absolute path to " + name);
            }
            return path.normalize();
        }
        var dirs = new ArrayList<String>();
        dirs.add(Path.of(System.getProperty("user.home"), ".local", "bin").toString());
        dirs.addAll(List.of(java.util.Objects.toString(System.getenv("PATH"), "").split(Pattern.quote(File.pathSeparator))));
        for (String dir : dirs) {
            try {
                Path path = Path.of(dir).resolve(name);
                if (path.isAbsolute() && !path.getParent().equals(Path.of("").toAbsolutePath())
                        && Files.isRegularFile(path) && Files.isExecutable(path)) {
                    return path.normalize();
                }
            } catch (IllegalArgumentException ignored) {
                // A stale PATH entry is not a client.
            }
        }
        return null;
    }

    static String run(Path exe, List<String> args, boolean probe) throws IOException {
        if (exe == null) {
            throw new IOException("CLI not found. Select a local executable or use Other MCP Client.");
        }
        var dir = Files.createTempDirectory("pixscape-cli-");
        try {
            var command = new ArrayList<String>();
            command.add(exe.toString());
            command.addAll(args);
            var pb = new ProcessBuilder(command).directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            if (probe) {
                pb.environment().put("CODEX_HOME", dir.toString());
                Files.writeString(dir.resolve("config.toml"), "cli_auth_credentials_store = \"file\"\n"
                        + "mcp_oauth_credentials_store = \"file\"\n[mcp_servers.pixscape]\n"
                        + "url = \"http://127.0.0.1:37651/mcp\"\nhttp_headers_helper = \"probe-only\"\n");
            }
            var process = pb.start();
            try {
                process.getOutputStream().close();
                var result = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                    try (var stream = process.getInputStream()) {
                        return stream.readNBytes(65536);
                    } catch (IOException failure) {
                        return new byte[0];
                    }
                });
                if (process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0) {
                    return new String(result.get(2, TimeUnit.SECONDS), java.nio.charset.StandardCharsets.UTF_8);
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException ignored) {
                // No untrusted CLI output in diagnostics.
            } finally {
                process.destroyForcibly();
            }
            throw new IOException("Client command failed or timed out. Check configuration before retrying.");
        } finally {
            if (probe) {
                Files.deleteIfExists(dir.resolve("config.toml"));
            }
            try (var paths = Files.walk(dir)) {
                for (var entry : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }

    static String compatible(Path exe, String client) throws IOException {
        var match = Pattern.compile("\\b(\\d+)\\.(\\d+)\\.(\\d+)(?:-[A-Za-z0-9.]+)?")
                .matcher(run(exe, List.of("--version"), client.equals("codex")));
        if (!match.find()) {
            throw new IOException("Unknown CLI version. Use Other MCP Client.");
        }
        if (client.equals("codex")) {
            var info = JSON.readTree(run(exe, List.of("mcp", "get", "pixscape", "--json"), true));
            // Codex redacts helper commands even when reading our disposable probe.
            var helper = info.path("transport").path("http_headers_helper").asString("");
            if (!helper.equals("probe-only") && !helper.equals("<redacted>")) {
                throw new IOException("CLI helper not detected. Try session only or Other MCP Client.");
            }
        } else if (Integer.parseInt(match.group(1)) < 2 || Integer.parseInt(match.group(1)) == 2
                && (Integer.parseInt(match.group(2)) < 1 || Integer.parseInt(match.group(2)) == 1
                && Integer.parseInt(match.group(3)) < 238)) {
            throw new IOException("Use Claude Code 2.1.238+ for user-scope helper isolation, or Other MCP Client.");
        }
        return match.group();
    }
}
