package games.pixscape.studio.automation;

import games.pixscape.runtime.hud.HudScreenAssetId;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.document.EditorDocumentKey;
import games.pixscape.studio.document.EditorDocumentManager;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.document.HudScreenEditorDocument;
import games.pixscape.studio.service.hud.HudScreenCatalog;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/** Studio-thread publication and bounded handles for one client's project listing. */
final class HudCatalogSession {
    private final EditorDocumentManager documents;
    private final Supplier<String> allocate;
    private final Map<String, String> refs = new HashMap<>();
    private final LinkedHashMap<String, String> screens = new LinkedHashMap<>(128, 0.75f, true);
    private final Map<HudScreenEditorDocument, String> instances = new java.util.WeakHashMap<>();
    private final WeakReference<ProjectConfig> owner;
    final Path root;
    final String identity;
    HudScreenCatalog listing;
    int nextOffset;
    int limit;
    String scene;

    HudCatalogSession(EditorDocumentManager documents, Supplier<String> allocate, ProjectConfig project, Path root) {
        this.documents = documents;
        this.allocate = allocate;
        this.owner = new WeakReference<>(project);
        this.root = root;
        this.identity = allocate.get();
    }

    boolean matches(ProjectConfig project, Path path) {
        return owner.get() == project && root.equals(path);
    }

    void publish(HudScreenCatalog catalog) {
        if (listing != catalog) {
            listing = catalog;
            refs.clear();
            screens.clear();
            nextOffset = 0;
        }
    }

    String resolve(String screenRef) {
        return screens.get(screenRef);
    }

    String instance(HudScreenEditorDocument tab) {
        return tab == null ? null : instances.computeIfAbsent(tab, ignored -> allocate.get());
    }

    HudScreenEditorDocument open(String id) {
        var key = new EditorDocumentKey(EditorDocumentType.HUD_SCREEN, id);
        return documents.find(key) instanceof HudScreenEditorDocument tab ? tab : null;
    }

    Map<String, Object> row(String name) {
        String id = HudScreenAssetId.DIRECTORY + "/" + name;
        String ref = refs.computeIfAbsent(id, ignored -> allocate.get());
        screens.put(ref, id);
        if (screens.size() > 4096) {
            refs.remove(screens.pollFirstEntry().getValue());
        }
        var tab = open(id);
        return Map.of("name", name, "screenRef", ref, "open", tab != null, "dirty", tab != null && tab.isDirty());
    }
}
