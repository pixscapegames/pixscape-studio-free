package games.pixscape.studio.ui.preview;

import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.io.StudioFs;

import java.nio.file.Path;
import java.util.Locale;

public enum PreviewTarget {
    DESKTOP,
    HTML;

    Path directory(ProjectConfig cfg) {
        return StudioFs.requireStudioProjectDir(cfg).file().toPath().toAbsolutePath().normalize()
                .resolve(".pixscape").resolve("preview").resolve(name().toLowerCase(Locale.ROOT));
    }
}