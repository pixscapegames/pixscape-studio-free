package games.pixscape.studio.automation;

import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.spatial.SpatialBlockData;
import games.pixscape.studio.history.commands.AddSpatialBlockCommand;
import games.pixscape.studio.history.commands.Command;
import games.pixscape.studio.history.commands.DeleteSpatialBlockCommand;
import games.pixscape.studio.history.commands.EditSpatialBlockCommand;
import games.pixscape.studio.history.commands.SpatialVolumeChange;
import games.pixscape.studio.history.commands.SpatialVolumeService;
import games.pixscape.studio.scene.SceneEditorContext;
import games.pixscape.studio.service.spatial.SpatialTileSelectionService;
import games.pixscape.studio.service.spatial.SpatialWallAttachments;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Session-scoped approval of a detached topology result, never of a live array position. */
record VolumeProposal(String entity, String volume, Map<String, ?> request, TiledDepthPlan.State state,
                      SpatialVolumeChange change, List<String> affected, List<String> dependencies,
                      List<Map<String, Object>> effects, Creation creation, Deletion deletion) {
    private record Deletion(List<Map<String, Object>> removedLinks, List<List<String>> components) {}
    private record Creation(Map<String, Integer> rect, String axis, List<Integer> tiles,
                            Map<String, Integer> occupied, float thickness, float alignment) {}
    record Proof(SpatialVolumeChange change, TiledDepthPlan.State applied) {}

    static VolumeProposal prepare(SceneEditorContext context, TiledTarget target, TiledVolumes index,
                                  String ref, String volume, Map<String, ?> patch,
                                  Map<String, Integer> rect, String axis, TiledDepthPlan.State state,
                                  TiledDepthPlan.Budget budget) {
        var blocks = target.blocks();
        SpatialVolumeChange change;
        Creation creation = null;
        float scale = context.sceneMeta().pixelsPerMeter;
        if (rect == null) {
            int id = index.resolve(blocks, volume);
            change = patch == null ? SpatialVolumeService.prepareDelete(context.world(), target.entity(), id, scale)
                    : SpatialVolumeService.prepareUpdate(context.world(), target.entity(), id, parse(patch), scale);
        } else {
            var intent = axis == null ? null : switch (axis) {
                case "horizontal" -> SpatialWallAttachments.Axis.HORIZONTAL;
                case "vertical" -> SpatialWallAttachments.Axis.VERTICAL;
                default -> throw new IllegalArgumentException("Invalid placement axis.");
            };
            var grid = target.tiles().data;
            int left = rect.get("x");
            int bottom = rect.get("y");
            int right = left + rect.get("width");
            int top = bottom + rect.get("height");
            var range = SpatialTileSelectionService.normalize(grid, left, bottom, right - 1, top - 1);
            change = SpatialVolumeService.prepareCreate(context.world(), target.entity(), range, intent, scale);
            var cells = new ArrayList<Integer>();
            for (int y = bottom; y < top; y++) {
                for (int x = left; x < right; x++) {
                    cells.add(grid.getTile(x, y));
                    cells.add((int) grid.getTileTransformFlags(x, y));
                }
            }
            var wall = change.snapshot(true).blocks.peek();
            var occupied = Map.of("x", range.minGx, "y", range.minGy, "width", range.maxGxExclusive - range.minGx,
                    "height", range.maxGyExclusive - range.minGy);
            boolean horizontal = (intent == null ? SpatialWallAttachments.determineAxis(wall) : intent)
                    == SpatialWallAttachments.Axis.HORIZONTAL;
            creation = new Creation(rect, axis, List.copyOf(cells), occupied, horizontal ? wall.depth : wall.width,
                    horizontal ? wall.y : wall.x);
        }
        var before = change.snapshot(false);
        var after = change.snapshot(true);
        var refs = new HashMap<Integer, String>();
        for (var wall : before.blocks) {
            refs.put(wall.id, index.reference(blocks, wall.id));
        }
        var affected = new ArrayList<String>();
        var dependencies = new ArrayList<String>();
        var effects = new ArrayList<Map<String, Object>>();
        var oldGroups = groups(before, refs);
        var newGroups = groups(after, refs);
        Deletion deletion = null;
        var survivors = new HashMap<Integer, SpatialBlockData>();
        for (var wall : after.blocks) {
            survivors.put(wall.id, wall);
        }
        if (rect == null && patch == null) {
            var removed = new ArrayList<Map<String, Object>>();
            for (var edge : before.links) {
                if (edge.firstBlockId == change.target() || edge.secondBlockId == change.target()) {
                    removed.add(Map.of("first", refs.get(edge.firstBlockId), "firstFace", edge.firstFace,
                            "second", refs.get(edge.secondBlockId), "secondFace", edge.secondFace));
                }
            }
            var original = oldGroups.values().stream().filter(group -> group.contains(volume)).findFirst().orElseThrow();
            var parts = newGroups.values().stream().filter(group -> group.stream().anyMatch(original::contains)).toList();
            deletion = new Deletion(List.copyOf(removed), parts);
        }
        var joins = creation == null ? List.<String>of() : newGroups.get(after.blocks.peek().structureId);
        for (int i = 0; i < before.blocks.size; i++) {
            var a = before.blocks.get(i);
            var b = survivors.get(a.id);
            var key = refs.get(a.id);
            var oldGroup = oldGroups.get(a.structureId);
            if (b == null) {
                affected.add(key);
                effects.add(Map.of("volumeRef", key, "before", values(a), "removed", true,
                        "membersBefore", oldGroup, "membersAfter", List.of(), "structureChanged", true));
                continue;
            }
            // The post-publication proof for Undo must fit the same limit as the preview.
            if (b.name != null && !Objects.equals(a.name, b.name)) {
                budget.charge(Math.max(0, b.name.length() - (a.name == null ? 0 : a.name.length())));
            }
            var newGroup = newGroups.get(b.structureId);
            if (!joins.contains(key) && SpatialBlockData.sameGeometry(a, b) && Objects.equals(a.name, b.name) && oldGroup.equals(newGroup)) {
                dependencies.add(key);
            } else {
                affected.add(key);
                effects.add(Map.of("volumeRef", key, "before", values(a), "after", values(b),
                        "membersBefore", oldGroup, "membersAfter", newGroup,
                        "structureChanged", joins.contains(key) || a.structureId != b.structureId || !oldGroup.equals(newGroup)));
            }
        }
        return new VolumeProposal(ref, volume, patch == null ? Map.of() : Map.copyOf(patch), state, change,
                List.copyOf(affected), List.copyOf(dependencies), List.copyOf(effects), creation, deletion);
    }

    private static Map<Integer, List<String>> groups(SpatialBlocksComponent walls, Map<Integer, String> refs) {
        var groups = new HashMap<Integer, List<String>>();
        for (var wall : walls.blocks) {
            var group = groups.computeIfAbsent(wall.structureId, ignored -> new ArrayList<>());
            if (refs.containsKey(wall.id)) {
                group.add(refs.get(wall.id));
            }
        }
        groups.replaceAll((key, group) -> List.copyOf(group));
        return groups;
    }

    private static Map<String, Object> values(SpatialBlockData wall) {
        var values = new HashMap<String, Object>();
        if (wall.name != null) {
            values.put("name", wall.name);
        }
        values.put("x", wall.x);
        values.put("y", wall.y);
        values.put("width", wall.width);
        values.put("depth", wall.depth);
        values.put("height", wall.height);
        values.put("altitude", wall.altitude);
        values.put("actorOccluder", wall.actorOccluder);
        values.put("lightOccluder", wall.lightOccluder);
        values.put("shadowCaster", wall.shadowCaster);
        values.put("shadeUnlitFaces", wall.shadeUnlitFaces);
        values.put("particleOccluder", wall.particleOccluder);
        return Map.copyOf(values);
    }

    private static SpatialVolumeService.Patch parse(Map<String, ?> values) {
        var result = new SpatialVolumeService.Patch();
        values.forEach((key, value) -> {
            if (value == null || key == null) {
                throw new IllegalArgumentException("Missing volume property.");
            }
            switch (key) {
                case "name" -> {
                    if (!(value instanceof String text) || text.length() > 256) {
                        throw new IllegalArgumentException("Invalid volume name.");
                    }
                    result.name = text;
                }
                case "x" -> result.x = number(value);
                case "y" -> result.y = number(value);
                case "width" -> result.width = number(value);
                case "depth" -> result.depth = number(value);
                case "altitude" -> result.altitude = number(value);
                case "height" -> result.height = number(value);
                case "actorOccluder" -> result.actorOccluder = (Boolean) value;
                case "lightOccluder" -> result.lightOccluder = (Boolean) value;
                case "shadowCaster" -> result.shadowCaster = (Boolean) value;
                case "shadeUnlitFaces" -> result.shadeUnlitFaces = (Boolean) value;
                case "particleOccluder" -> result.particleOccluder = (Boolean) value;
                default -> throw new IllegalArgumentException("Unknown volume property.");
            }
        });
        if (result.height != null && result.height < 0 || result.width != null && result.width <= 0
                || result.depth != null && result.depth <= 0) {
            throw new IllegalArgumentException("Invalid volume dimensions.");
        }
        return result;
    }

    private static float number(Object value) {
        if (!(value instanceof Number n) || !Float.isFinite(n.floatValue())
                || n.floatValue() == 0f && n.doubleValue() != 0d) {
            throw new IllegalArgumentException("Expected a finite float.");
        }
        return n.floatValue();
    }

    boolean matches(VolumeProposal other) {
        return other != null && entity.equals(other.entity) && Objects.equals(volume, other.volume)
                && Objects.equals(creation, other.creation) && Objects.equals(deletion, other.deletion)
                && request.equals(other.request) && state.equals(other.state) && change.equivalent(other.change)
                && affected.equals(other.affected) && dependencies.equals(other.dependencies) && effects.equals(other.effects);
    }

    Command command(SceneEditorContext context) {
        if (deletion != null) {
            return new DeleteSpatialBlockCommand(context.world(), context.historyManager().historyIds(),
                    state.dependencies().id(), change, context.sceneMeta().pixelsPerMeter);
        }
        if (creation != null) {
            return new AddSpatialBlockCommand(context.world(), context.historyManager().historyIds(), null,
                    state.dependencies().id(), change, context.sceneMeta().pixelsPerMeter);
        }
        return new EditSpatialBlockCommand(context.world(), context.historyManager().historyIds(), null,
                state.dependencies().id(), change, context.sceneMeta().pixelsPerMeter);
    }

    Map<String, Object> response(String scene, long revision, boolean preview) {
        var result = new HashMap<String, Object>();
        var deps = state.dependencies();
        result.put("action", deletion != null ? "delete" : creation == null ? "update" : "create");
        result.put("sceneRef", scene);
        result.put("revision", revision);
        result.put("entityRef", entity);
        result.put("mapRef", deps.mapRef());
        result.put("layerRef", deps.layerRef());
        if (creation == null) {
            result.put("volumeRef", volume);
            if (deletion == null) {
                result.put("patch", request);
            } else {
                result.put("removedLinks", deletion.removedLinks);
                result.put("components", deletion.components);
            }
        } else {
            result.put("rect", creation.rect);
            if (creation.axis != null) {
                result.put("axis", creation.axis);
            }
            result.put("occupiedRect", creation.occupied);
            result.put("candidate", values(change.snapshot(true).blocks.peek()));
            result.put("thickness", creation.thickness);
            result.put("alignment", creation.alignment);
            result.put("joinsVolumeRefs", effects.stream().filter(e -> Boolean.TRUE.equals(e.get("structureChanged")))
                    .map(e -> e.get("volumeRef")).toList());
        }
        result.put("changed", !preview && change.changed());
        result.put("wouldChange", change.changed());
        result.put("previewOnly", preview);
        result.put("affectedRefs", change.changed() ? List.of(entity) : List.of());
        result.put("affectedVolumeRefs", affected);
        result.put("dependencyRefs", deps.refs());
        result.put("dependencyVolumeRefs", dependencies);
        result.put("effects", effects);
        result.put("defaultHeightBefore", change.height(false));
        result.put("defaultHeightAfter", change.height(true));
        result.put("linksChanged", deletion != null && !deletion.removedLinks.isEmpty());
        result.put("lightingGeometryChanged", creation != null || deletion != null || effects.stream().anyMatch(effect -> {
            var a = (Map<?, ?>) effect.get("before");
            var b = (Map<?, ?>) effect.get("after");
            return a.keySet().stream().anyMatch(key -> !"name".equals(key) && !"actorOccluder".equals(key)
                    && !"particleOccluder".equals(key) && !Objects.equals(a.get(key), b.get(key)));
        }));
        result.put("linkedPhysicsRecompiled", change.changed() && deps.linked());
        result.put("publicationPending", preview && change.changed());
        return result;
    }
}
