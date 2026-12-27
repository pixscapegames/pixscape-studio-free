package games.pixscape.studio.service.gameobject;

import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.gameobject.GameObjectAsset.GameObjectEntityData;
import games.pixscape.runtime.gameobject.GameObjectAssetLoader;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.model.EntityKind;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static games.pixscape.runtime.component.physics.PhysicsJointComponent.*;
import static games.pixscape.studio.service.gameobject.GameObjectInspection.limit;

/** Detached asset-local keys only. Never materializes a scene, command, thumbnail or atlas input. */
public record GameObjectModel(List<Item> items, List<Joint> joints) {
    public record Item(int key, int parent, int rank, int depth, int childCount, int z, String name,
                       GameObjectRole role, boolean visible, GameObjectInspection.Pose local,
                       boolean footprint, boolean representation, String body, List<String> shapes,
                       List<Integer> objects, List<Integer> resources) {}

    public record Joint(int key, String type, int a, int b, List<Integer> sources) {}

    public record Resource(String type, String location) {}

    /** Resolve only the declared dependencies against the current Studio resource index. */
    public Map<Integer, Resource> resources(AssetMetaDatabase database) {
        var index = new HashMap<Integer, Resource>();
        for (var item : items) {
            for (int id : item.resources) {
                index.computeIfAbsent(id, key -> {
                    var meta = database == null ? null : database.findById(key);
                    return meta == null ? new Resource("UNKNOWN", null)
                            : new Resource(meta.type().name(), meta.sourceRelPath());
                });
            }
        }
        return Map.copyOf(index);
    }

    static GameObjectModel decode(byte[] bytes) {
        try {
            String text = new String(bytes, StandardCharsets.UTF_8);
            var json = new JsonReader().parse(text);
            check(json, 0);
            limit(json.get("entities").size <= 4096 && (json.get("joints") == null || json.get("joints").size <= 4096));
            return summarize(new GameObjectAssetLoader().fromJson(text));
        } catch (GameObjectInspection.Limit exceeded) {
            throw exceeded;
        } catch (RuntimeException | StackOverflowError malformed) {
            throw new IllegalArgumentException("Invalid Game Object model.");
        }
    }

    // Reject polymorphic type tags before passing the document to the reflective format reader.
    private static void check(JsonValue value, int depth) {
        limit(depth <= 96);
        for (var child = value.child; child != null; child = child.next) {
            if ("class".equals(child.name)) {
                throw new IllegalArgumentException("Unexpected type tag.");
            }
            check(child, depth + 1);
        }
    }

    private static int localZ(GameObjectEntityData node) {
        return node.entityIndex == null ? 0 : node.entityIndex.zIndex;
    }

    private record Visit(GameObjectEntityData data, int depth, int rank) {}

    private static GameObjectModel summarize(GameObjectAsset asset) {
        Map<Integer, List<GameObjectEntityData>> children = new HashMap<>();
        var pending = new ArrayDeque<Visit>();
        for (var node : asset.entities) {
            if (node.sourceEntityId == asset.rootSourceEntityId) {
                pending.push(new Visit(node, 0, 0));
            } else {
                children.computeIfAbsent(node.parentSourceEntityId, ignored -> new ArrayList<>()).add(node);
            }
        }
        var order = Comparator.comparingInt(GameObjectModel::localZ)
                .thenComparingInt(e -> e.sourceEntityId).reversed();
        children.values().forEach(list -> list.sort(order));
        var items = new ArrayList<Item>();
        while (!pending.isEmpty()) {
            var visit = pending.pop();
            limit(visit.depth < 1024);
            var node = visit.data;
            var nested = children.getOrDefault(node.sourceEntityId, List.of());
            for (int i = nested.size() - 1; i >= 0; i--) {
                pending.push(new Visit(nested.get(i), visit.depth + 1, i));
            }
            var objects = new ArrayList<Integer>();
            if (node.customProperties != null) {
                node.customProperties.visitObjectReferences(id -> {
                    if (id >= 0) {
                        objects.add(id);
                    }
                });
            }
            var resources = new java.util.LinkedHashSet<Integer>();
            if (node.assetRef != null) {
                resources.add(node.assetRef.assetId);
            }
            if (node.animation != null && node.animation.animationAssetIds != null) {
                var animations = node.animation.animationAssetIds;
                for (int i = 0; i < animations.size; i++) {
                    resources.add(animations.get(i));
                }
            }
            var shapes = new ArrayList<String>();
            for (int i = 0; node.physicsShapes != null && i < node.physicsShapes.size; i++) {
                var shape = node.physicsShapes.get(i);
                shapes.add(switch (shape.geometry.shapeType) {
                    case 0 -> "BOX";
                    case 1 -> "CIRCLE";
                    case 2 -> "POLYGON";
                    default -> throw new IllegalArgumentException("Unknown shape.");
                });
            }
            limit(objects.size() + resources.size() + shapes.size() <= 100);
            var t = node.transform;
            var pose = new GameObjectInspection.Pose(t.x, t.y, t.originX, t.originY, t.scaleX, t.scaleY, t.rotationRad);
            String kind = node.meta == null || node.meta.kind == null ? "UNKNOWN" : EntityKind.valueOf(node.meta.kind).name();
            var role = new GameObjectRole(kind, GameObjectRole.visual(node.animation != null, node.pointLight != null,
                    node.coneLight != null, node.assetRef != null), node.gameObject != null, visit.depth > 0, null);
            String body = node.physicsBody == null ? "NONE" : switch (node.physicsBody.type) {
                case 0 -> "STATIC";
                case 1 -> "KINEMATIC";
                case 2 -> "DYNAMIC";
                default -> throw new IllegalArgumentException("Unknown body.");
            };
            items.add(new Item(node.sourceEntityId, node.parentSourceEntityId, visit.rank, visit.depth, nested.size(),
                    localZ(node), node.identity == null ? "" : node.identity.name, role,
                    node.visibility == null || node.visibility.visible, pose, node.spatialFootprint != null,
                    node.spatialRepresentation != null, body, List.copyOf(shapes), List.copyOf(objects), List.copyOf(resources)));
        }
        var joints = new ArrayList<Joint>();
        for (var joint : asset.joints) {
            String type = switch (joint.type) {
                case TYPE_DISTANCE -> "DISTANCE";
                case TYPE_REVOLUTE -> "REVOLUTE";
                case TYPE_PRISMATIC -> "PRISMATIC";
                case TYPE_PULLEY -> "PULLEY";
                case TYPE_GEAR -> "GEAR";
                case TYPE_WHEEL -> "WHEEL";
                case TYPE_WELD -> "WELD";
                case TYPE_FRICTION -> "FRICTION";
                case TYPE_MOTOR -> "MOTOR";
                default -> throw new IllegalArgumentException("Unknown joint.");
            };
            joints.add(new Joint(joint.jointLocalId, type, joint.bodyALocalEntityId, joint.bodyBLocalEntityId,
                    joint.gear == null ? List.of() : List.of(joint.gear.jointALocalId, joint.gear.jointBLocalId)));
        }
        return new GameObjectModel(List.copyOf(items), List.copyOf(joints));
    }
}
