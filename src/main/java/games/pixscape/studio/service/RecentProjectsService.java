package games.pixscape.studio.service;

import games.pixscape.studio.configuration.EditorSettings;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

public final class RecentProjectsService {
    public static final int MAX_RECENT_PROJECTS = 5;

    public List<String> getRecentProjects() {
        ArrayList<String> projects = ensureList();
        keepMostRecentByName(projects);
        return List.copyOf(projects);
    }

    public void addRecentProject(String path) {
        String normalized = normalize(path);
        if (normalized.isBlank()) {
            return;
        }

        ArrayList<String> projects = ensureList();
        projects.add(0, normalized);
        keepMostRecentByName(projects);
        EditorSettings.save();
    }

    public void removeRecentProject(String path) {
        String normalized = normalize(path);
        if (normalized.isBlank()) {
            return;
        }

        ArrayList<String> projects = ensureList();
        keepMostRecentByName(projects);
        if (projects.remove(normalized)) {
            EditorSettings.save();
        }
    }

    public void clearRecentProjects() {
        ArrayList<String> projects = ensureList();
        if (projects.isEmpty()) return;
        projects.clear();
        EditorSettings.save();
    }

    public static String normalize(String path) {
        if (path == null) return "";
        String trimmed = path.trim();
        if (trimmed.isEmpty()) return "";
        return Path.of(trimmed).toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    // Paths are newest first. Keep the full path of the first occurrence of each menu name.
    private static void keepMostRecentByName(ArrayList<String> projects) {
        var names = new HashSet<Path>();
        projects.removeIf(path -> {
            if (names.size() >= MAX_RECENT_PROJECTS || path == null || path.isBlank()) {
                return true;
            }
            try {
                Path name = Path.of(path).getFileName();
                return name == null || !names.add(name);
            } catch (InvalidPathException invalid) {
                return true;
            }
        });
    }

    private ArrayList<String> ensureList() {
        EditorSettings settings = EditorSettings.get();
        if (settings.recentProjectPaths == null) {
            settings.recentProjectPaths = new ArrayList<>();
        }
        return settings.recentProjectPaths;
    }
}
