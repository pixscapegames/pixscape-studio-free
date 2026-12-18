package games.pixscape.studio.service;

import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphEntry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/** Session-owned data only. Replacing the copy also invalidates pending paste intents. */
public final class SceneClipboard {
    private final Map<String, Integer> counts = new HashMap<>();
    private EntityGraph graph = EntityGraph.empty();
    private String origin;
    private long revision;

    void replace(EntityGraph graph, String origin) {
        this.graph = graph;
        this.origin = origin;
        counts.clear();
        revision++;
    }

    EntityGraph graph() {
        return graph;
    }

    EntityGraph forDestination(String destination) {
        if (destination == null || Objects.equals(destination, origin)) {
            return graph;
        }
        var entries = new ArrayList<EntityGraphEntry>(graph.size());
        for (var source : graph.entries()) {
            var copy = new EntityGraphEntry(source.sourceEntityId(), source.parentSourceEntityId(),
                    source.gameObjectRoot(), source.gameObjectSourceAssetId(), source.initializer(),
                    source.customProperties());
            copy.initializer().bindClipboardAtlas(origin, destination);
            entries.add(copy);
        }
        return new EntityGraph(entries);
    }

    long revision() {
        return revision;
    }

    int step(String destination) {
        return counts.getOrDefault(destination, Objects.equals(origin, destination) ? 1 : 0);
    }

    void pasted(String destination) {
        counts.put(destination, step(destination) + 1);
    }
}
