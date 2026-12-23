package games.pixscape.studio.ui.preview;

import games.pixscape.studio.ui.main.Resolution;
import org.junit.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.*;

public class PreviewLauncherCommandTest {
    @Test
    public void childCommandUsesTheCurrentJvmClasspathAndKeepsArgumentsAtomic() {
        Path export = Path.of("Game assets").toAbsolutePath();
        Path childLog = Path.of("Studio project", ".pixscape", "preview", "desktop", "preview-session-a-child.log");
        List<String> command = PreviewLauncher.commandFor("session-a",
                export, "Scene one", new Resolution(1280, 720), 4, true, false, childLog);

        assertEquals(PreviewLauncher.javaExecutable().toString(), command.get(0));
        assertFalse(command.stream().anyMatch(argument -> argument.startsWith("-Dpixscape.poc.")));
        var player = command.indexOf(PreviewDesktopApplication.class.getName());
        var options = PreviewDesktopApplication.Arguments.parse(
                command.subList(player + 1, command.size()).toArray(String[]::new));
        assertFalse(options.vsync());
        assertTrue(options.forwardLighting());
        assertTrue(command.contains("-Dpixscape.preview.session=session-a"));
        assertTrue(command.contains("-Dpixscape.preview.diagnosticLog=" + childLog.toAbsolutePath()));
        assertEquals(export, options.userRoot());
        assertEquals("session-a", options.sessionId());
        assertEquals(System.getProperty("java.class.path"), command.get(command.indexOf("-cp") + 1));
        assertEquals(PreviewDesktopApplication.class.getName(), command.get(command.indexOf("-cp") + 2));
        assertEquals("Scene one", command.get(command.indexOf("--scene") + 1));
    }
}
