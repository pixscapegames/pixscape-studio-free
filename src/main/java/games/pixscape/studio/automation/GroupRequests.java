package games.pixscape.studio.automation;

import games.pixscape.studio.history.commands.GroupCreation;

import java.util.*;
import java.util.function.IntFunction;

/** Strict request and response values for scene-local composition creation. */
final class GroupRequests {
    private static final Set<String> EMPTY = Set.of("sceneRef", "expectedRevision", "action", "name",
            "layerRef", "parentRef", "x", "y", "previewOnly", "previewRef");

    private static final Set<String> GROUP = Set.of("sceneRef", "expectedRevision", "action", "name",
            "entityRefs", "previewOnly", "previewRef");

    record Gesture(String scene, long revision, String action, String name, String layer, String parent,
                   Number x, Number y, List<String> sources) {}

    record Request(Gesture gesture, String confirmation) {}

    private GroupRequests() {}

    static Request parse(Map<String, Object> args) {
        boolean group = "group".equals(args.get("action"));
        if (!(group ? GROUP : EMPTY).containsAll(args.keySet()) || !group && !"create_empty".equals(args.get("action"))
                || !(args.getOrDefault("previewOnly", true) instanceof Boolean preview)
                || preview == args.containsKey("previewRef")) {
            throw new IllegalArgumentException();
        }
        String name = null;
        if (args.containsKey("name")) {
            if (!(args.get("name") instanceof String text) || text.isBlank()) {
                throw new IllegalArgumentException();
            }
            name = text;
        }
        if (group) {
            if (!(args.get("entityRefs") instanceof List<?> list) || list.isEmpty() || list.size() > 100) {
                throw new IllegalArgumentException();
            }
            var sources = list.stream().map(ItemMoves::reference).toList();
            if (Set.copyOf(sources).size() != sources.size()) {
                throw new IllegalArgumentException();
            }
            return new Request(new Gesture(ItemMoves.reference(args.get("sceneRef")), ItemMoves.revision(args),
                    "group", name, null, null, 0, 0, sources),
                    preview ? null : ItemMoves.reference(args.get("previewRef")));
        }
        boolean child = args.containsKey("parentRef");
        if (child == args.containsKey("layerRef") || child == args.containsKey("x") || child == args.containsKey("y")) {
            throw new IllegalArgumentException();
        }
        return new Request(new Gesture(ItemMoves.reference(args.get("sceneRef")), ItemMoves.revision(args),
                "create_empty", name, child ? null : ItemMoves.reference(args.get("layerRef")),
                child ? ItemMoves.reference(args.get("parentRef")) : null,
                child ? 0 : coordinate(args.get("x")), child ? 0 : coordinate(args.get("y")), List.of()),
                preview ? null : ItemMoves.reference(args.get("previewRef")));
    }

    private static Number coordinate(Object value) {
        if (value instanceof Number n && Float.isFinite(n.floatValue())) {
            return new java.math.BigDecimal(n.toString());
        }
        throw new IllegalArgumentException();
    }

    static Map<String, Object> impact(GroupCreation.Projection plan, IntFunction<String> ref, String layer) {
        var group = new LinkedHashMap<String, Object>();
        group.put("name", plan.name());
        group.put("layerRef", layer);
        if (plan.parent() != 0) {
            group.put("parentRef", ref.apply(plan.parent()));
        }
        group.put("rank", plan.rank());
        group.put("z", plan.z());
        group.put("localPose", ItemMoves.pose(plan.local()));
        group.put("worldPose", ItemMoves.pose(plan.resolved()));
        group.put("promoteParent", plan.promoted());
        var renumbered = new ArrayList<Map<String, Object>>();
        for (int key : plan.siblings()) {
            var update = plan.updates().get(key);
            if (update != null && !update.member()) {
                renumbered.add(Map.of("entityRef", ref.apply(key), "beforeZ", plan.guards().get(key).z(),
                        "afterZ", update.z()));
            }
        }
        var result = new LinkedHashMap<String, Object>();
        result.put("group", group);
        result.put("renumbered", renumbered);
        var dependencies = new TreeSet<>(plan.guards().keySet());
        dependencies.addAll(plan.joints().keySet());
        result.put("dependencies", dependencies.stream().map(ref::apply).toList());
        result.put("modified", plan.updates().keySet().stream().sorted().map(ref::apply).toList());
        if (!plan.members().isEmpty()) {
            var members = new ArrayList<Map<String, Object>>();
            for (int key : plan.members()) {
                var old = plan.guards().get(key);
                var update = plan.updates().get(key);
                members.add(Map.of("entityRef", ref.apply(key), "beforeZ", old.z(), "afterZ", update.z(),
                        "worldPose", ItemMoves.pose(old.worldPose()), "localPose", ItemMoves.pose(update.pose())));
            }
            var pose = plan.resolved();
            result.put("worldPivot", Map.of("x", pose.x() + pose.originX(), "y", pose.y() + pose.originY()));
            result.put("members", members);
            result.put("covered", plan.covered().stream().map(ref::apply).toList());
            result.put("descendants", plan.bounds().keySet().stream().sorted().filter(key -> !plan.members().contains(key))
                    .map(ref::apply).toList());
            result.put("joints", plan.joints().keySet().stream().sorted().map(ref::apply).toList());
        }
        return result;
    }

    static long cost(Gesture gesture, GroupCreation.Projection plan, Map<String, Object> impact) {
        // Count values including the retained proof, both states and repeated opaque handles.
        return ItemMoves.units(impact) + plan.storageCost() + gesture.scene.length() * 2L
                + gesture.action.length() * 2L + Objects.toString(gesture.name, "").length()
                + Objects.toString(gesture.layer, "").length() + Objects.toString(gesture.parent, "").length()
                + ItemMoves.units(gesture.sources()) + ItemMoves.units(plan.bounds()) + 8L * plan.joints().size()
                + 64L * 4 + 32 + 28L * plan.guards().size() + 14L * plan.updates().size();
    }
}
