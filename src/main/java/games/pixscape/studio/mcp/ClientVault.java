package games.pixscape.studio.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

/** Only the local helper sees DPAPI. Secrets cross private pipes, never arguments or the environment. */
final class ClientVault {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final Path helper;

    ClientVault(Path directory) {
        helper = directory.resolve("McpHeaders.exe");
    }

    static String token() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    Path file(ClientLink link) {
        return helper.resolveSibling(link.client() + "-" + link.id() + ".dpapi");
    }

    String command(String client, String id, int port, String name) throws IOException {
        String path = helper.toString();
        if (path.matches("(?s).*[!%\"\\r\\n].*")) {
            throw new IOException("Unsupported shell characters in the Studio profile path.");
        }
        if (client.equals("claude")) {
            path = path.replace('\\', '/').replace("$", "\\$").replace("\u0060", "\\\u0060");
        }
        return "\"" + path + "\" headers " + client + " " + id + " " + port + " " + name;
    }

    private byte[] resource() throws IOException {
        try (var input = ClientVault.class.getResourceAsStream("/mcp/McpHeaders.exe")) {
            if (java.io.File.separatorChar != '\\' || input == null) {
                throw new IOException("Windows DPAPI is unavailable. Use session-only access.");
            }
            return input.readAllBytes();
        }
    }

    void launchSession(Path exe, String token) throws IOException {
        if (exe == null || token == null) {
            throw new IOException("Configure session access and select Codex first.");
        }
        var binary = resource();
        ProfileFiles.replace(helper, ProfileFiles.read(helper), binary);
        var launcher = new ProcessBuilder(helper.toString(), "session", exe.toString())
                .directory(helper.getParent().toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            try (var pipe = launcher.getOutputStream()) {
                pipe.write(token.getBytes(StandardCharsets.US_ASCII));
            }
            if (!launcher.waitFor(5, TimeUnit.SECONDS) || launcher.exitValue() != 0) {
                throw new IOException("Cannot start Codex. Check the selected executable.");
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("Launch interrupted.");
        } finally {
            launcher.destroyForcibly();
        }
    }

    void store(ClientLink link, String secret) throws IOException {
        var binary = resource();
        ProfileFiles.replace(helper, ProfileFiles.read(helper), binary);
        String payload = secret + "\n" + link.target() + "\n" + link.block().stripLeading();
        var encrypted = Base64.getDecoder().decode(run(link, "seal",
                Base64.getEncoder().encodeToString(payload.getBytes(StandardCharsets.UTF_8))));
        Path file = file(link);
        ProfileFiles.replace(file, ProfileFiles.read(file), encrypted);
        if (!secret.equals(load(link))) {
            throw new IOException("Credential verification failed.");
        }
    }

    String load(ClientLink link) throws IOException {
        // An installation update can legitimately replace the bundled binary.
        ProfileFiles.replace(helper, ProfileFiles.read(helper), resource());
        String value = run(link, "open", "studio\n");
        if (!value.matches("[A-Za-z0-9_-]{43}")) {
            throw new IOException("Cannot unlock this association.");
        }
        return value;
    }

    void remove(ClientLink link) throws IOException {
        Path path = file(link);
        ProfileFiles.replace(path, ProfileFiles.read(path), null);
    }

    private String run(ClientLink link, String action, String input) throws IOException {
        if (!Arrays.equals(resource(), ProfileFiles.read(helper))) {
            throw new IOException("Reconfigure to restore the installed helper.");
        }
        ProfileFiles.check(file(link));
        var process = new ProcessBuilder(helper.toString(), action, link.client(), link.id(),
                Integer.toString(link.port()), link.name()).directory(helper.getParent().toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            try (var pipe = process.getOutputStream()) {
                pipe.write(input.getBytes(StandardCharsets.US_ASCII));
            }
            var result = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try (var stream = process.getInputStream()) {
                    return stream.readNBytes(65536);
                } catch (IOException failure) {
                    return new byte[0];
                }
            });
            if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Windows credential storage failed. Use session-only access.");
            }
            return new String(result.get(2, TimeUnit.SECONDS), StandardCharsets.US_ASCII);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
            throw new IOException("Cannot read protected credential.");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IOException("Credential operation interrupted.");
        } finally {
            process.destroyForcibly();
        }
    }
}
