package games.pixscape.studio.ui.preview;

import games.pixscape.studio.configuration.ProjectConfig;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

/**
 * Small, append-only evidence log for one Preview session.
 *
 * <p>The child writes its own file rather than relying on Studio's pipe drainer: when either
 * process is terminated, facts already reached by the child remain available for diagnosis.</p>
 */
record PreviewDiagnosticLog(Path parent, Path child) {
    static final String CHILD_LOG_PROPERTY = "pixscape.preview.diagnosticLog";

    static PreviewDiagnosticLog create(ProjectConfig cfg, String sessionId) throws IOException {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId is blank");
        }
        Path directory = PreviewTarget.DESKTOP.directory(cfg);
        try {
            Files.createDirectories(directory);
            String prefix = "preview-" + sessionId;
            return new PreviewDiagnosticLog(
                    Files.createFile(directory.resolve(prefix + "-parent.log")),
                    Files.createFile(directory.resolve(prefix + "-child.log")));
        } catch (IOException ex) {
            throw new IOException("Cannot create Desktop preview logs in " + directory, ex);
        }
    }

    static void append(Path file, String event, String detail) {
        if (file == null) return;
        String line = Instant.now() + " " + event
                + (detail == null || detail.isBlank() ? "" : " " + singleLine(detail))
                + System.lineSeparator();
        try {
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
        } catch (IOException ignored) {
            // Diagnostics must never make an otherwise usable Preview fail.
        }
    }

    static void child(String event, String detail) {
        String value = System.getProperty(CHILD_LOG_PROPERTY);
        if (value == null || value.isBlank()) return;
        append(Path.of(value), event, detail);
    }

    static String codeSource(Class<?> type) {
        if (type == null || type.getProtectionDomain() == null
                || type.getProtectionDomain().getCodeSource() == null) return "unavailable";
        return type.getProtectionDomain().getCodeSource().getLocation().toString();
    }

    static String javaRuntime() {
        return "javaHome=" + System.getProperty("java.home", "unknown")
                + " javaVersion=" + System.getProperty("java.version", "unknown")
                + " javaVendor=" + System.getProperty("java.vendor", "unknown");
    }

    private static String singleLine(String value) {
        return value.replace('\r', ' ').replace('\n', ' ');
    }
}
