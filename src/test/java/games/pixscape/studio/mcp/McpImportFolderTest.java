package games.pixscape.studio.mcp;

import games.pixscape.studio.service.asset.ImageImportSource;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

public class McpImportFolderTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    private Path root;
    private Path folder;
    private Path project;
    private Path settings;
    private int port;
    private McpController controller;
    private ClientProfiles profiles;
    private final AtomicBoolean failSave = new AtomicBoolean();
    private final AtomicBoolean failListen = new AtomicBoolean();

    @Before
    public void setup() throws Exception {
        root = temp.getRoot().toPath().toRealPath();
        folder = Files.createDirectory(root.resolve("Dépôt d'images"));
        project = Files.createDirectories(root.resolve("games/test"));
        settings = root.resolve("mcp/settings.json");
        profiles = new ClientProfiles(settings.getParent(), root.resolve("codex/config.toml"),
                root.resolve("claude/.claude.json"));
        try (var socket = reserve()) {
            port = socket.getLocalPort();
        }
        controller = new McpController(profiles, Runnable::run, (number, source, rights, log) -> {
            if (failSave.getAndSet(false)) {
                try {
                    Files.writeString(settings, "concurrent change");
                } catch (java.io.IOException failure) {
                    throw new AssertionError(failure);
                }
            } else if (failListen.getAndSet(false)) {
                return null;
            }
            return StudioMcpServer.listen(number, Runnable::run, () -> null, log, source, rights);
        }, message -> {}, project.toString(), false);
    }

    private ServerSocket reserve() throws Exception {
        return new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
    }

    @After
    public void stop() throws Exception {
        controller.close();
        get(controller.finished());
    }

    private static <T> T get(CompletableFuture<T> task) throws Exception {
        return task.get(20, TimeUnit.SECONDS);
    }

    private McpOptions enabled(Path path) {
        return new McpOptions(true, false, port, true, true, true, path.toString());
    }

    private void apply(McpOptions options) throws Exception {
        get(controller.apply(options, project.toString()));
    }

    private String rejected(McpOptions options, McpController.Field field) {
        var failure = assertThrows(ExecutionException.class, () -> apply(options));
        assertTrue(failure.getCause() instanceof McpController.SettingsFailure);
        assertEquals(field, ((McpController.SettingsFailure) failure.getCause()).field());
        return failure.getCause().getMessage();
    }

    @Test
    public void customFolderMustExistOutsideGameAndProtectedProfiles() throws Exception {
        var missing = root.resolve("absent");
        var regular = Files.createFile(root.resolve("file"));
        var inside = Files.createDirectory(project.resolve("assets"));
        for (var invalid : List.of(missing, regular, Path.of("relative"), root.getRoot(), project,
                project.getParent(), inside, Files.createDirectory(settings.getParent()),
                Files.createDirectory(root.resolve("codex")), Files.createDirectory(root.resolve("claude")))) {
            rejected(enabled(invalid), McpController.Field.DIRECTORY);
            assertFalse(controller.running());
            assertFalse(Files.exists(settings));
        }
        assertFalse(Files.exists(missing));
        assertThrows(IllegalArgumentException.class, () -> enabled(Path.of("")));
        assertThrows(IllegalArgumentException.class, () -> new McpOptions(true, true, 65536, true, true, false, ""));
    }

    @Test
    public void samePortRevalidatesWithoutRevokingLiveAccessAndAllowsDisable() throws Exception {
        apply(enabled(folder));
        get(controller.confirm(get(controller.preview("other", false, false, "", "")), ""));
        String token = profiles.token("other");
        var bytes = Files.readAllBytes(settings);
        Files.delete(folder);
        rejected(enabled(folder), McpController.Field.DIRECTORY);
        assertTrue(controller.running());
        assertEquals(token, profiles.token("other"));
        assertArrayEquals(bytes, Files.readAllBytes(settings));
        assertTrue(get(controller.test()).contains("38 tools"));
        apply(new McpOptions(false, true, port, true, true, true, folder.toString()));
        assertFalse(controller.running());
        assertFalse(controller.options().autoStart());
        assertThrows(ExecutionException.class, () -> get(controller.lifecycle("start", "")));
        apply(new McpOptions(true, false, port, true, true, false, folder.toString()));
        assertTrue(get(controller.test()).contains("32 tools"));
        assertEquals(folder.toString(), controller.options().directory());
        assertFalse(Files.exists(folder));
        rejected(enabled(folder), McpController.Field.DIRECTORY);
        assertTrue(get(controller.test()).contains("32 tools"));
    }

    @Test
    public void neverConsultsDisabledPathEvenWhenInvalidForHost() throws Exception {
        var invalid = new McpOptions(true, false, port, false, false, false, "left\0right");
        apply(invalid);
        assertEquals(invalid, controller.options());
        assertTrue(get(controller.test()).contains("10 tools"));
    }

    @Test
    public void occupiedPortPreservesOptionsAndAccessUntilSuccessfulChange() throws Exception {
        var witness = Files.writeString(folder.resolve("keep.txt"), "preserve");
        apply(enabled(folder));
        get(controller.confirm(get(controller.preview("other", false, false, "", "")), ""));
        String token = profiles.token("other");
        int before = port;
        try (var socket = reserve()) {
            port = socket.getLocalPort();
            rejected(enabled(folder), McpController.Field.PORT);
            assertEquals(before, controller.options().port());
            assertEquals(token, profiles.token("other"));
            assertTrue(get(controller.test()).contains("38 tools"));
        }
        apply(enabled(folder));
        assertEquals(port, controller.options().port());
        assertNull(profiles.token("other"));
        assertEquals("preserve", Files.readString(witness));
    }

    @Test
    public void listenFailureRestoresButConcurrentProfileChangeFailsClosed() throws Exception {
        var original = enabled(folder);
        apply(original);
        var change = new McpOptions(true, false, port, false, false, false, "");
        failListen.set(true);
        rejected(change, McpController.Field.PORT);
        assertEquals(original, controller.options());
        assertTrue(get(controller.test()).contains("38 tools"));
        failSave.set(true);
        assertTrue(rejected(change, McpController.Field.SETTINGS).contains("could not be restored"));
        assertFalse(controller.running());
    }

    @Test
    public void saveFailureOnNewPortLeavesOldListenerRunning() throws Exception {
        var original = enabled(folder);
        apply(original);
        try (var socket = reserve()) {
            port = socket.getLocalPort();
        }
        failSave.set(true);
        assertTrue(rejected(enabled(folder), McpController.Field.SETTINGS).contains("save"));
        assertEquals(original, controller.options());
        assertTrue(get(controller.test()).contains("38 tools"));
    }

    @Test
    public void replacedDirectoryAtSamePathMustNotReuseThePreviousInput() throws Exception {
        var before = new ImageImportSource(folder);
        var other = Files.createDirectory(root.resolve("replacement"));
        var next = new ImageImportSource(other);
        assertFalse(before.sameDirectory(next));
        assertTrue(before.sameDirectory(new ImageImportSource(folder)));
        Files.move(folder, root.resolve("old"));
        Files.move(other, folder);
        var replacement = new ImageImportSource(folder);
        // Some Windows file systems report the same creation timestamp at coarse resolution.
        if (!replacement.sameDirectory(before)) {
            assertThrows(ImageImportSource.Rejected.class, () -> before.checkProject(project));
        }
        replacement.checkProject(project);
    }

    @Test
    public void manualCodexFallbackIsTypedAndDoesNotWrite() throws Exception {
        apply(enabled(folder));
        var config = Files.createDirectory(root.resolve("codex")).resolve("config.toml");
        Files.writeString(config, "invalid = [");
        var failure = assertThrows(ExecutionException.class,
                () -> get(controller.preview("codex", false, false, "", "")));
        assertEquals(McpController.Field.MANUAL_CODEX,
                ((McpController.SettingsFailure) failure.getCause()).field());
        assertEquals("invalid = [", Files.readString(config));
    }

    @Test
    public void projectChangeRechecksExistingSource() throws Exception {
        var source = new ImageImportSource(folder);
        source.checkProject(project);
        assertThrows(ImageImportSource.Rejected.class, () -> source.checkProject(folder));
        assertThrows(ImageImportSource.Rejected.class, () -> source.checkProject(root));
        assertEquals("mcp-imports", ImageImportSource.defaultDirectory().getFileName().toString());
    }
}
