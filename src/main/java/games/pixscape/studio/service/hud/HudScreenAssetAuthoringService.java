package games.pixscape.studio.service.hud;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.studio.document.OpenEditorDocument;

import java.io.IOException;
import java.util.List;

/** Creates one new screen. Saving an existing screen has separate replacement semantics. */
public final class HudScreenAssetAuthoringService {
    public String create(FileHandle projectDir, String name) {
        return create(projectDir, name, List.of());
    }

    public String create(FileHandle projectDir, String name, Iterable<? extends OpenEditorDocument> documents) {
        if (projectDir == null) {
            throw new IllegalArgumentException("Project directory is required.");
        }
        try {
            var plan = HudScreenPublication.prepare(projectDir.file().toPath(), name, false, () -> {});
            HudScreenPublication.publish(plan, false,
                    () -> HudScreenPublication.checkOpen(plan.name(), documents), () -> {});
            return plan.id();
        } catch (IOException failure) {
            throw new IllegalStateException("Unable to create the HUD screen. Check both files.", failure);
        }
    }
}
