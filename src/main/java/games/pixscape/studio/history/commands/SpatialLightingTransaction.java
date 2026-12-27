package games.pixscape.studio.history.commands;

import com.artemis.World;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.IntSet;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.component.spatial.SpatialFootprintComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.hierarchy.GameObjectCompositionState;
import games.pixscape.runtime.hierarchy.GameObjectTransformMath;
import games.pixscape.runtime.service.IdentityRegistry;
import games.pixscape.runtime.spatial.ActorSpatialRectangles;
import games.pixscape.runtime.service.SpatialRepresentationAuthoring;
import games.pixscape.runtime.tiled.TiledEntityRole;
import games.pixscape.studio.document.EditorDocumentType;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.entitygraph.CurrentGameObjectRelations;
import games.pixscape.studio.service.spatial.SpatialActorAdmission;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** A single accepted structural edit. No entity or history ID is allocated during inspection. */
public final class SpatialLightingTransaction implements Command, OutcomeAwareCommand {
    private record Light(SurfaceLightingComponent.Surface mode, boolean receive, boolean cast,
                         float altitude, float threshold, float u, float v, float dx, float dy, String custom) {
        static Light read(SurfaceLightingComponent s) {
            return s == null ? null : new Light(s.surface, s.receiveLight, s.shadowCaster, s.altitude,
                    s.alphaThreshold, s.anchorU, s.anchorV, s.directionX, s.directionY,
                    s.description == null ? null : description(s.description));
        }

        private static String description(games.pixscape.runtime.render.lighting.LocalSurfaceDescription data) {
            return data.receiveLight + "/" + data.shadowCaster + "/" + data.twoSided
                    + java.util.Arrays.toString(data.xyz) + java.util.Arrays.toString(data.uv)
                    + java.util.Arrays.toString(data.normals) + java.util.Arrays.toString(data.triangles);
        }
    }

    private record Foot(float x, float y, float radius, float altitude) {
        static Foot read(SpatialFootprintComponent f) {
            if (f == null) {
                return null;
            }
            f.validate();
            return new Foot(f.localOffsetXPx, f.localOffsetYPx, f.radiusPx, f.altitude);
        }
    }

    private record Rectangle(float x, float y, float w, float h, float px, float py) {
        static Rectangle read(games.pixscape.runtime.spatial.ActorSpatialRectangleData r) {
            return new Rectangle(r.x, r.y, r.width, r.height, r.pivotX, r.pivotY);
        }
    }

    record Representation(boolean initialized, int referenceAsset, String referenceClip,
                          Map<String, Rectangle> rectangles) {
        long storageCost() {
            long cost = length(referenceClip);
            for (String key : rectangles.keySet()) {
                cost += 64L + key.length();
            }
            return cost;
        }

        static Representation read(SpatialRepresentationComponent value) {
            if (value == null) return null;
            return snapshot(value.rectangles);
        }

        static Representation snapshot(ActorSpatialRectangles data) {
            if (data == null) return new Representation(false, 0, null, Map.of());
            data.validate();
            Map<String, Rectangle> result = new HashMap<>();
            if (data.staticRectangle != null) result.put("", Rectangle.read(data.staticRectangle));
            for (var asset : data.clips) {
                for (var clip : asset.value) result.put(asset.key + "/" + clip.key, Rectangle.read(clip.value));
            }
            return new Representation(true, data.referenceAssetId, data.referenceClip, Map.copyOf(result));
        }
    }

    record Node(int parent, int layer, int z, ItemMovePreparation.Pose pose, Foot foot, Light light,
                boolean group, int asset, String clip, String animations, Representation represented) {
        long storageCost() {
            return length(clip) + length(animations) + (light == null ? 0 : length(light.custom))
                    + (represented == null ? 0 : represented.storageCost());
        }

        Node moved(ItemMovePreparation.State state) {
            return new Node(state.parentStableId(), state.storedLayer(), state.z(), state.pose(), foot, light,
                    state.composition(), asset, clip, animations, represented);
        }

        Node withSpatial(EditSpatialFootprintCommand.Snapshot local, boolean target, boolean convert,
                         Representation initialized) {
            var next = !target ? foot : local == null ? null
                    : new Foot(local.offsetX(), local.offsetY(), local.radius(), local.altitude());
            var surface = convert ? new Light(SurfaceLightingComponent.Surface.SPRITE, light.receive, light.cast,
                    light.altitude, light.threshold, light.u, light.v, light.dx, light.dy, light.custom) : light;
            return new Node(parent, layer, z, pose, next, surface, group, asset, clip, animations,
                    initialized == null ? represented : initialized);
        }
    }

    private static long length(String value) {
        return value == null ? 0 : value.length();
    }

    private final World world;
    private final HistoryManager history;
    private final IdentityRegistry ids;
    private final long revision;
    private final List<Integer> roots;
    private final int parent;
    private final boolean activating;
    private final Supplier<Command> factory;
    private final Map<Integer, Long> bindings = new HashMap<>();
    private final Map<Integer, String> conversions = new LinkedHashMap<>();
    private final Map<Integer, Representation> animatedCandidates = new HashMap<>();
    private final Map<Integer, Node> before;
    private Map<Integer, Node> after;
    private Command structure;

    public static SpatialLightingTransaction enable(World world, HistoryManager history, int entity,
                                                      SpatialFootprintComponent footprint, EditorDocumentType type) {
        var ids = IdentityRegistry.boundTo(world);
        int root = ids.getStableId(entity);
        TiledEntityRole.requireActorCapability(world, entity, "Footprint");
        if (world.getMapper(SpatialFootprintComponent.class).has(entity)) {
            throw new IllegalArgumentException("This object already owns a footprint.");
        }
        if (type != EditorDocumentType.GAME_OBJECT) {
            SpatialActorAdmission.requireLayer(world, CurrentGameObjectRelations.layerIndex(world, entity));
        }
        var initial = footprint.copy();
        initial.validate();
        return new SpatialLightingTransaction(world, history, List.of(root), 0, true,
                () -> new ToggleSpatialActorCommand(world, history.historyIds(), ids.findByStableId(root),
                        true, true, initial, type));
    }

    public static SpatialLightingTransaction move(ItemMovePreparation.Prepared move) {
        if (!move.isCurrentForDrop()) {
            throw new IllegalArgumentException("The move destination has changed.");
        }
        return new SpatialLightingTransaction(move.world, move.owner.context().historyManager(), move.sources,
                move.destination.parentStableId(), false, move::command);
    }

    public static SpatialLightingTransaction attach(World world, HistoryManager history, int child, int target,
                                                      int z, EditorDocumentType type) {
        var ids = IdentityRegistry.boundTo(world);
        if (world.getMapper(GameObjectMemberComponent.class).has(child)) {
            throw new IllegalArgumentException("Child is already a Game Object member.");
        }
        var children = CurrentGameObjectRelations.collectCurrentChildrenByParentStableId(world, ids);
        GameObjectHierarchyCommandSupport.requireReparentCandidate(world, ids, child, target, children, true);
        SpatialActorAdmission.requireMoveDestination(world, child, target,
                CurrentGameObjectRelations.layerIndex(world, target), children, type);
        if (z < games.pixscape.runtime.render.SortKey64.MIN_Z || z > games.pixscape.runtime.render.SortKey64.MAX_Z) {
            throw new IllegalArgumentException("Invalid child order.");
        }
        if (!world.getMapper(GameObjectComponent.class).has(target)) {
            GameObjectHierarchyCommandSupport.promotedParentLocal(world, ids, target);
        }
        GameObjectTransformMath.worldToLocal(GameObjectHierarchyCommandSupport.worldTransform(world, ids, target),
                GameObjectHierarchyCommandSupport.worldTransform(world, ids, child),
                world.getMapper(GameObjectComponent.class).has(child), new TransformComponent());
        int source = ids.getStableId(child);
        int parent = ids.getStableId(target);
        return new SpatialLightingTransaction(world, history, List.of(source), parent, false,
                () -> new AddEntityToGameObjectCommand(world, history.historyIds(), ids,
                        ids.findByStableId(source), ids.findByStableId(parent), z));
    }

    SpatialLightingTransaction(World world, HistoryManager history, List<Integer> roots,
                               int parent, boolean activating, Supplier<Command> factory) {
        this.world = world;
        this.history = history;
        this.ids = IdentityRegistry.boundTo(world);
        this.roots = List.copyOf(roots);
        this.parent = parent;
        this.activating = activating;
        this.factory = factory;
        revision = history.getMutationRevision();
        before = inspect(true);
    }

    public List<String> visuals() {
        return List.copyOf(conversions.values());
    }

    private int resolve(int stable) {
        int entity = ids.findByStableId(stable);
        if (stable <= 0 || entity < 0 || !world.getEntityManager().isActive(entity)
                || ids.getStableId(entity) != stable) {
            throw new IllegalArgumentException("The target object is no longer available.");
        }
        long bound = bindings.getOrDefault(stable, -1L);
        if (bound > 0 && history.historyIds().entityOfHistoryId(bound) != entity) {
            throw new IllegalArgumentException("The target history identity changed.");
        }
        return entity;
    }

    static Node read(World world, int entity) {
        var member = world.getMapper(GameObjectMemberComponent.class).getSafe(entity, null);
        var index = world.getMapper(EntityIndexComponent.class).get(entity);
        var anim = world.getMapper(AnimationComponent.class).getSafe(entity, null);
        var asset = world.getMapper(AssetRefComponent.class).getSafe(entity, null);
        var representation = world.getMapper(SpatialRepresentationComponent.class).getSafe(entity, null);
        if (index == null) throw new IllegalArgumentException("Object has no layer or order.");
        var surface = world.getMapper(SurfaceLightingComponent.class).getSafe(entity, null);
        if (surface != null && surface.description != null && world.getMapper(TextureRegionComponent.class).has(entity)) {
            surface.description.validate();
        }
        return new Node(member == null ? 0 : member.parentStableId, index.layerIndex, index.zIndex,
                ItemMovePreparation.Pose.read(world.getMapper(TransformComponent.class).get(entity)),
                Foot.read(world.getMapper(SpatialFootprintComponent.class).getSafe(entity, null)),
                Light.read(surface),
                world.getMapper(GameObjectComponent.class).has(entity), asset == null ? 0 : asset.assetId,
                anim == null ? null : anim.currentClip, anim == null ? null : anim.animationAssetIds.toString(),
                Representation.read(representation));
    }

    static boolean conversionRequired(World world, int entity, int current, int future) {
        var light = world.getMapper(SurfaceLightingComponent.class).getSafe(entity, null);
        if (light == null) {
            return false;
        }
        String error = light.incompatibility(current);
        if (error != null) {
            throw new IllegalArgumentException("Invalid lighting. " + error);
        }
        if (light.incompatibility(future) == null) {
            return false;
        }
        if (light.surface != SurfaceLightingComponent.Surface.GROUND
                || !EditLightingSurfaceCommand.supportsSelection(world, entity)) {
            throw new IllegalArgumentException("Cannot convert lighting on this visual.");
        }
        return true;
    }

    /** Source roots are normalized by Items. All roots share one final parent, outside their subtrees. */
    private Map<Integer, Node> inspect(boolean prepare) {
        Map<Integer, Node> nodes = new HashMap<>();
        var children = CurrentGameObjectRelations.collectCurrentChildrenByParentStableId(world, ids);
        IntSet seen = new IntSet();
        IntArray pending = new IntArray();
        int destination = parent == 0 ? -1 : SpatialActorAdmission.authoredOwner(world, resolve(parent));
        for (int root : roots) {
            int entity = resolve(root);
            int current = SpatialActorAdmission.authoredOwner(world, entity);
            pending.add(entity, current, destination);
        }
        while (!pending.isEmpty()) {
            int future = pending.pop();
            int current = pending.pop();
            int entity = pending.pop();
            if (!seen.add(entity)) {
                continue;
            }
            int stable = ids.getStableId(entity);
            Node node = read(world, entity);
            nodes.put(stable, node);
            current = GameObjectCompositionState.resolveSpatialOwner(entity, node.foot != null, current);
            future = GameObjectCompositionState.resolveSpatialOwner(entity, node.foot != null
                    || activating && stable == roots.getFirst(), future);
            if (conversionRequired(world, entity, current, prepare ? future : current)) {
                String name = world.getMapper(PixscapeIdentityComponent.class).get(entity).name;
                conversions.put(stable, (name == null || name.isBlank() ? "Visual" : name) + " (#" + stable + ")");
            }
            if (prepare && future >= 0 && (!activating || future == ids.findByStableId(roots.getFirst()))) {
                var candidate = SpatialRepresentationAuthoring.prepare(world, entity);
                if (node.animations != null) animatedCandidates.put(stable, Representation.snapshot(candidate));
            }
            var descendants = children.get(stable);
            if (descendants != null) {
                for (int i = 0; i < descendants.size; i++) {
                    pending.add(descendants.get(i), current, future);
                }
            }
        }
        // Include both dependency chains, including unpublished parent links.
        for (int root : roots) {
            includeParents(nodes, nodes.get(root).parent);
            if (!prepare) includeParents(nodes, before.get(root).parent);
        }
        includeParents(nodes, parent);
        if (prepare) {
            for (int key : nodes.keySet()) {
                bindings.put(key, history.historyIds().historyIdOfEntity(resolve(key)));
            }
        }
        return nodes;
    }

    private void includeParents(Map<Integer, Node> nodes, int id) {
        while (id > 0 && !nodes.containsKey(id)) {
            Node node = read(world, resolve(id));
            nodes.put(id, node);
            id = node.parent;
        }
    }

    @Override
    public String label() {
        return structure == null ? "Spatial lighting" : structure.label();
    }

    @Override
    public CommandOutcome executeOutcome() {
        return revision == history.getMutationRevision() ? apply(false) : CommandOutcome.REJECTED;
    }

    @Override
    public CommandOutcome redoOutcome() {
        return structure == null ? executeOutcome() : apply(false);
    }

    @Override
    public CommandOutcome undoOutcome() {
        return after == null ? CommandOutcome.REJECTED : apply(true);
    }

    private CommandOutcome apply(boolean undo) {
        if (IdentityRegistry.boundTo(world) != ids) {
            return CommandOutcome.REJECTED;
        }
        List<Integer> entities = new ArrayList<>(conversions.size());
        try {
            if (!(undo ? after : before).equals(inspect(false))) {
                return CommandOutcome.REJECTED;
            }
            if (!undo) {
                for (var entry : animatedCandidates.entrySet()) {
                    var value = SpatialRepresentationAuthoring.prepare(world, resolve(entry.getKey()));
                    if (!entry.getValue().equals(Representation.snapshot(value))) return CommandOutcome.REJECTED;
                }
            }
            for (int key : conversions.keySet()) {
                int entity = resolve(key);
                if (!EditLightingSurfaceCommand.supportsSelection(world, entity)) {
                    return CommandOutcome.REJECTED;
                }
                entities.add(entity);
            }
        } catch (IllegalArgumentException | IllegalStateException stale) {
            return CommandOutcome.REJECTED;
        }
        if (structure == null) {
            for (int key : before.keySet()) {
                bindings.put(key, history.historyIds().ensureForEntity(resolve(key)));
            }
        }
        return EventFlow.i().publishApplied(() -> mutate(undo, entities), CommandOutcome.APPLIED);
    }

    private CommandOutcome mutate(boolean undo, List<Integer> entities) {
        var surfaces = world.getMapper(SurfaceLightingComponent.class);
        boolean committed = false;
        boolean applied = false;
        try {
            if (!undo) {
                for (int entity : entities) {
                    surfaces.get(entity).surface = SurfaceLightingComponent.Surface.SPRITE;
                }
            }
            boolean first = structure == null;
            if (first) {
                structure = factory.get();
            }
            CommandOutcome outcome = CommandOutcomeExecution.apply(structure, undo, first);
            if (outcome != CommandOutcome.APPLIED) {
                return outcome;
            }
            applied = true;
            if (undo) {
                for (int entity : entities) {
                    surfaces.get(entity).surface = SurfaceLightingComponent.Surface.GROUND;
                }
                if (!before.equals(inspect(false))) {
                    throw new IllegalStateException("Could not restore the original object hierarchy.");
                }
            } else {
                var result = inspect(false);
                if (after != null && !after.equals(result)) {
                    throw new IllegalStateException("The approved Spatial result has changed.");
                }
                after = result;
            }
            for (int entity : entities) {
                EditLightingCommand.changed(world, entity, EventFlow.tag(this));
            }
            committed = true;
            return CommandOutcome.APPLIED;
        } finally {
            if (!committed) {
                if (undo) {
                    for (int entity : entities) {
                        surfaces.get(entity).surface = SurfaceLightingComponent.Surface.SPRITE;
                    }
                }
                try {
                    if (applied && CommandOutcomeExecution.apply(structure, !undo, false) != CommandOutcome.APPLIED) {
                        throw new IllegalStateException("Could not restore the structural edit.");
                    }
                } finally {
                    if (!undo) {
                        for (int entity : entities) {
                            surfaces.get(entity).surface = SurfaceLightingComponent.Surface.GROUND;
                        }
                    }
                }
            }
        }
    }

    @Override
    public void redo() {
        if (redoOutcome() != CommandOutcome.APPLIED) {
            throw new IllegalStateException("Spatial edit is no longer valid.");
        }
    }

    @Override
    public void undo() {
        if (undoOutcome() != CommandOutcome.APPLIED) {
            throw new IllegalStateException("Spatial undo is no longer valid.");
        }
    }
}
