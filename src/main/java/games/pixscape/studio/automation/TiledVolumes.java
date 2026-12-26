package games.pixscape.studio.automation;

import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.spatial.SpatialBlockData;
import games.pixscape.runtime.spatial.SpatialBlockLink;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** One session's index of a published collection. Build once per replacement, resolve hits and misses in O(1). */
final class TiledVolumes {
    private record Entry(String ref, WeakReference<SpatialBlockData> identity, int slot) {}
    private record Link(String other, int face, int otherFace) {}

    private final Map<Integer, Entry> byId = new HashMap<>();
    private final Map<String, Integer> byRef = new HashMap<>();
    private final Map<Integer, String> structures = new HashMap<>();
    private final Map<Integer, List<String>> members = new HashMap<>();
    private final Map<Integer, List<Link>> links = new HashMap<>();
    private final WeakReference<SpatialBlocksComponent> source;
    private final int revision;
    private final int linkCount;

    TiledVolumes(SpatialBlocksComponent blocks, Supplier<String> issue) {
        source = new WeakReference<>(blocks);
        revision = blocks.revision;
        linkCount = blocks.links.size;
        for (int i = 0; i < blocks.blocks.size; i++) {
            var wall = blocks.blocks.get(i);
            String ref = issue.get();
            if (wall.id <= 0 || byId.putIfAbsent(wall.id, new Entry(ref, new WeakReference<>(wall), i)) != null) {
                throw new IllegalStateException("Ambiguous spatial volume.");
            }
            byRef.put(ref, wall.id);
            structures.computeIfAbsent(wall.structureId, ignored -> issue.get());
            members.computeIfAbsent(wall.structureId, ignored -> new ArrayList<>()).add(ref);
        }
        for (int i = 0; i < linkCount; i++) {
            SpatialBlockLink edge = blocks.links.get(i);
            connect(edge.firstBlockId, edge.secondBlockId, edge.firstFace, edge.secondFace);
            connect(edge.secondBlockId, edge.firstBlockId, edge.secondFace, edge.firstFace);
        }
    }

    private void connect(int id, int other, int face, int otherFace) {
        if (!byId.containsKey(other)) {
            throw new IllegalStateException("Unpublished volume link.");
        }
        links.computeIfAbsent(id, ignored -> new ArrayList<>()).add(new Link(byId.get(other).ref, face, otherFace));
    }

    boolean matches(SpatialBlocksComponent blocks) {
        return source.get() == blocks && blocks.revision == revision && blocks.blocks.size == byId.size()
                && blocks.links.size == linkCount;
    }

    private Entry checked(SpatialBlocksComponent blocks, SpatialBlockData wall) {
        var entry = byId.get(wall.id);
        // The slot only detects out-of-band replacement. It never identifies a volume.
        if (entry == null || entry.identity.get() != wall || blocks.blocks.get(entry.slot) != wall) {
            throw new IllegalStateException("Volume replaced.");
        }
        return entry;
    }

    int resolve(SpatialBlocksComponent blocks, String ref) {
        Integer id = byRef.get(ref);
        var wall = id == null ? null : byId.get(id).identity.get();
        if (wall == null || !matches(blocks)) {
            throw new IllegalArgumentException("Invalid volume reference.");
        }
        checked(blocks, wall);
        return id;
    }

    String reference(SpatialBlocksComponent blocks, int id) {
        var entry = byId.get(id);
        var wall = entry == null ? null : entry.identity.get();
        if (wall == null || !matches(blocks)) {
            throw new IllegalArgumentException("Invalid volume reference.");
        }
        return checked(blocks, wall).ref;
    }

    int page(Map<String, Object> output, SpatialBlocksComponent blocks, PhysicsShapesComponent shapes,
             String ref, int offset, int limit) {
        var collisions = new HashSet<Integer>();
        if (shapes != null) {
            for (int i = 0; i < shapes.shapes.size; i++) {
                collisions.add(shapes.shapes.get(i).spatialBlockId);
            }
        }
        var rows = new ArrayList<Map<String, Object>>();
        output.put("volumes", rows);
        if (ref == null) {
            for (int i = offset; i < blocks.blocks.size && i - offset < limit; i++) {
                var wall = blocks.blocks.get(i);
                rows.add(row(checked(blocks, wall).ref, wall, collisions.contains(wall.id)));
            }
            return blocks.blocks.size;
        }
        Integer id = byRef.get(ref);
        var wall = id == null ? null : byId.get(id).identity.get();
        if (wall == null) {
            throw new IllegalArgumentException("Invalid volume reference.");
        }
        rows.add(row(checked(blocks, wall).ref, wall, collisions.contains(id)));
        var details = new ArrayList<Map<String, Object>>();
        output.put("details", details);
        var edges = links.getOrDefault(id, List.of());
        var group = members.get(wall.structureId);
        int anchors = anchors(wall);
        int total = Math.addExact(anchors, Math.addExact(edges.size(), group.size()));
        for (int i = offset; i < total && i - offset < limit; i++) {
            if (i < anchors) {
                var anchor = wall.linkedTileRefs.get(i);
                details.add(Map.of("kind", "anchor", "x", anchor.gx, "y", anchor.gy));
            } else if (i - anchors < edges.size()) {
                var edge = edges.get(i - anchors);
                details.add(Map.of("kind", "link", "volumeRef", edge.other, "face", edge.face, "otherFace", edge.otherFace));
            } else {
                details.add(Map.of("kind", "member", "volumeRef", group.get(i - anchors - edges.size())));
            }
        }
        return total;
    }

    private static int anchors(SpatialBlockData wall) {
        return wall.linkedTileRefs == null ? 0 : wall.linkedTileRefs.size;
    }

    private Map<String, Object> row(String ref, SpatialBlockData wall, boolean collision) {
        var row = new HashMap<String, Object>();
        row.put("volumeRef", ref);
        row.put("structureRef", structures.get(wall.structureId));
        row.put("memberCount", members.get(wall.structureId).size());
        row.put("linkCount", links.getOrDefault(wall.id, List.of()).size());
        row.put("anchorCount", anchors(wall));
        row.put("anchorsAuthored", wall.hasAuthoredLinkedTileRefs());
        if (wall.name != null) {
            row.put("name", wall.name);
        }
        row.put("x", wall.x);
        row.put("y", wall.y);
        row.put("width", wall.width);
        row.put("depth", wall.depth);
        row.put("altitude", wall.altitude);
        row.put("height", wall.height);
        row.put("actorOccluder", wall.actorOccluder);
        row.put("lightOccluder", wall.lightOccluder);
        row.put("shadowCaster", wall.shadowCaster);
        row.put("shadeUnlitFaces", wall.shadeUnlitFaces);
        row.put("silhouetteShadowCaster", wall.silhouetteShadowCaster);
        row.put("particleOccluder", wall.particleOccluder);
        row.put("collisionLinked", collision);
        return row;
    }
}
