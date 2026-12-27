package games.pixscape.studio.automation;

import games.pixscape.studio.service.gameobject.GameObjectCatalog;
import games.pixscape.studio.service.gameobject.GameObjectCatalog.Entry;
import games.pixscape.studio.service.gameobject.GameObjectCatalog.Source;
import games.pixscape.studio.service.gameobject.GameObjectInspection.Node;
import games.pixscape.studio.service.gameobject.GameObjectModel;
import games.pixscape.studio.service.gameobject.GameObjectRole;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/** Session-local namespace. Only immutable requests and detached results cross the Studio queue. */
public final class GameObjectReads {
    private final Map<Entry, String> handles = new HashMap<>();
    private final Map<String, Entry> assets = new HashMap<>();
    private final LinkedHashMap<List<String>, Continuation> pages = new LinkedHashMap<>();
    private String project;
    private List<Entry> observed;

    public record Request(String scene, long revision, String project, String view, String target,
                          int offset, int limit, List<Node> nodes, Entry asset) {
        private List<String> key() {
            return List.of(view, Objects.toString(target, ""));
        }

        /** Worker only. No World, document or mutable project metadata. */
        public FilesRead load() throws IOException {
            var catalog = new GameObjectCatalog(Path.of(project));
            if (asset != null) {
                return new FilesRead(List.of(), catalog.detail(asset), Map.of());
            }
            if (view.equals("catalog")) {
                return new FilesRead(catalog.scan(), null, Map.of());
            }
            var sources = new HashMap<String, Source>();
            for (var node : nodes.subList(offset, Math.min(nodes.size(), offset + limit))) {
                if (node.role().source() != null) {
                    sources.computeIfAbsent(node.role().source(), catalog::source);
                }
            }
            return new FilesRead(List.of(), null, Map.copyOf(sources));
        }

        public Map<Integer, Boolean> availability(Map<Integer, GameObjectModel.Resource> resources) throws IOException {
            if (resources.isEmpty()) {
                return Map.of();
            }
            var catalog = new GameObjectCatalog(Path.of(project));
            var status = new HashMap<Integer, Boolean>();
            resources.forEach((key, resource) -> status.put(key, catalog.available(resource)));
            return Map.copyOf(status);
        }
    }

    public record FilesRead(List<Entry> catalog, GameObjectModel model, Map<String, Source> sources) {}

    private record Continuation(long revision, int next, int limit, List<?> state) {}

    Entry resolve(String root, String ref) {
        if (!root.equals(project)) {
            project = root;
            handles.clear();
            observed = null;
            assets.clear();
            pages.clear();
        }
        return assets.get(ref);
    }

    private String handle(Entry entry, Supplier<String> reference) {
        String ref = handles.computeIfAbsent(entry, ignored -> reference.get());
        assets.put(ref, entry);
        return ref;
    }

    String published(String root, Entry entry, Supplier<String> reference) {
        resolve(root, "");
        observed = null;
        return handle(entry, reference);
    }

    static final class Rejected extends RuntimeException {
        Rejected(String code) {
            super(code);
        }
    }

    private static String label(String value) {
        String name = Objects.toString(value, "");
        if (name.length() > 256) {
            throw new Rejected("DATA_LIMIT");
        }
        if (name.contains("/") || name.contains("\\") || name.contains(":")) {
            throw new Rejected("INVALID_DATA");
        }
        return name;
    }

    private static void role(Map<String, Object> row, GameObjectRole role) {
        row.put("kind", role.kind());
        row.put("visual", role.visual());
        row.put("composition", role.composition());
        row.put("member", role.member());
    }

    private static Map<String, Object> hierarchy(Node n, Source source, IntFunction<String> entity,
                                                  IntFunction<String> layer) {
        var row = new LinkedHashMap<String, Object>();
        role(row, n.role());
        row.put("name", label(n.name()));
        row.put("entityRef", entity.apply(n.key()));
        row.put("rootRef", entity.apply(n.root()));
        row.put("queryRootRef", entity.apply(n.queryRoot()));
        if (n.parent() > 0) {
            row.put("parentRef", entity.apply(n.parent()));
        }
        row.put("rank", n.rank());
        row.put("depth", n.depth());
        row.put("childCount", n.childCount());
        row.put("layerRef", layer.apply(n.layer()));
        row.put("layerIndex", n.layerIndex());
        row.put("layerName", label(n.layerName()));
        row.put("zIndex", n.z());
        row.put("visible", n.visible());
        row.put("layerVisible", n.layerVisible());
        row.put("editorVisible", n.editorVisible());
        row.put("local", n.local());
        row.put("world", n.resolved());
        row.put("source", source == null ? "SCENE_ONLY" : source.status());
        if (source != null && source.name() != null) {
            row.put("sourceName", label(source.name()));
        }
        return row;
    }

    private static Map<String, Object> asset(GameObjectModel model, int index,
                                             Map<Integer, GameObjectModel.Resource> resources,
                                             Map<Integer, Boolean> available) {
        if (index >= model.items().size()) {
            var joint = model.joints().get(index - model.items().size());
            return Map.of("record", "joint", "key", "j" + joint.key(), "type", joint.type(),
                    "bodyA", "n" + joint.a(), "bodyB", "n" + joint.b(),
                    "sources", joint.sources().stream().map(i -> "j" + i).toList());
        }
        var item = model.items().get(index);
        var row = new LinkedHashMap<String, Object>();
        role(row, item.role());
        row.put("record", "node");
        row.put("key", "n" + item.key());
        if (item.parent() >= 0) {
            row.put("parent", "n" + item.parent());
        }
        row.put("name", label(item.name()));
        row.put("depth", item.depth());
        row.put("rank", item.rank());
        row.put("childCount", item.childCount());
        row.put("zIndex", item.z());
        row.put("visible", item.visible());
        row.put("local", item.local());
        row.put("footprint", item.footprint());
        row.put("representation", item.representation());
        row.put("body", item.body());
        row.put("shapes", item.shapes());
        row.put("objects", item.objects().stream().map(i -> "n" + i).toList());
        row.put("resources", item.resources().stream().map(i ->
                Map.of("type", resources.get(i).type(), "available", available.get(i))).toList());
        return row;
    }

    /** Keep only issued handles still present in the last observed catalog, including its content stamps. */
    Map<String, Object> page(Request request, FilesRead data, Map<Integer, GameObjectModel.Resource> resources,
                             Map<Integer, Boolean> available, IntFunction<String> entity,
                             IntFunction<String> layer, Supplier<String> reference) {
        var model = data.model;
        boolean catalog = request.view.equals("catalog");
        var nodes = request.nodes;
        int total = catalog ? data.catalog.size() : model != null ? model.items().size() + model.joints().size() : nodes.size();
        if (catalog && observed != data.catalog) {
            observed = data.catalog;
            var current = java.util.Set.copyOf(data.catalog);
            assets.values().removeIf(entry -> !current.contains(entry));
            handles.keySet().retainAll(current);
        }
        if (request.asset != null && !request.asset.equals(assets.get(request.target))) {
            throw new Rejected("INVALID_REFERENCE");
        }
        var key = request.key();
        var previous = pages.remove(key);
        List<?> state = catalog ? data.catalog : model != null ? List.of(request.asset) : nodes;
        int start = request.offset;
        if (start > 0 && !new Continuation(request.revision, start, request.limit, state).equals(previous)) {
            throw new Rejected("RESTART_PAGINATION");
        }
        int end = Math.min(total, start + request.limit);
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = start; i < end; i++) {
            if (catalog) {
                Entry entry = data.catalog.get(i);
                String ref = handle(entry, reference);
                rows.add(Map.of("name", label(entry.name()), "assetRef", ref));
            } else if (model != null) {
                rows.add(asset(model, i, resources, available));
            } else {
                Node node = nodes.get(i);
                String source = node.role().source();
                rows.add(hierarchy(node, source == null ? null : data.sources.get(source), entity, layer));
            }
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("sceneRef", request.scene);
        out.put("revision", request.revision);
        out.put("view", request.view);
        out.put("rows", List.copyOf(rows));
        out.put("total", total);
        out.put("offset", start);
        out.put("limit", request.limit);
        if (end < total) {
            out.put("nextOffset", end);
            pages.put(key, new Continuation(request.revision, end, request.limit, state));
            if (pages.size() > 16) {
                pages.pollFirstEntry();
            }
        }
        return out;
    }
}
