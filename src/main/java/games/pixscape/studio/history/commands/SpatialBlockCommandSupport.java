package games.pixscape.studio.history.commands;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsCompiledFixturesComponent;
import games.pixscape.runtime.component.physics.PhysicsRuntimeBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.runtime.physics.PreparedPhysicsBodyCandidate;
import games.pixscape.runtime.render.PhysicsDirtyBits;
import games.pixscape.runtime.service.PhysicsService;
import games.pixscape.runtime.spatial.SpatialBlockData;
import games.pixscape.runtime.spatial.SpatialBlockLink;
import games.pixscape.runtime.spatial.SpatialBlockLinks;
import games.pixscape.runtime.system.DirtyTrackerSystem;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.service.spatial.SpatialStructureCompilation;
import games.pixscape.studio.service.spatial.SpatialStructureTopology;

public final class SpatialBlockCommandSupport {
    private SpatialBlockCommandSupport() {
    }

    static SpatialBlocksComponent getOrCreate(World world, int layerEntityId) {
        ComponentMapper<SpatialBlocksComponent> mapper = world.getMapper(SpatialBlocksComponent.class);
        return mapper.has(layerEntityId) ? mapper.get(layerEntityId) : mapper.create(layerEntityId);
    }

    static SpatialBlocksComponent get(World world, int layerEntityId) {
        return world.getMapper(SpatialBlocksComponent.class).getSafe(layerEntityId, null);
    }

    static int indexOf(SpatialBlocksComponent component, int blockId) {
        if (component == null || component.blocks == null || blockId <= 0) return -1;
        for (int i = 0; i < component.blocks.size; i++) {
            SpatialBlockData block = component.blocks.get(i);
            if (block != null && block.id == blockId) return i;
        }
        return -1;
    }

    static SpatialBlockData find(SpatialBlocksComponent component, int blockId) {
        int index = indexOf(component, blockId);
        return index >= 0 ? component.blocks.get(index) : null;
    }

    static void apply(SpatialBlockData target, SpatialBlockData source) {
        if (target == null || source == null) return;
        target.id = source.id;
        target.structureId = source.structureId;
        target.name = source.name;
        target.x = source.x;
        target.y = source.y;
        target.width = source.width;
        target.depth = source.depth;
        target.altitude = source.altitude;
        target.height = source.height;
        target.actorOccluder = source.actorOccluder;
        target.lightOccluder = source.lightOccluder;
        target.shadowCaster = source.shadowCaster;
        target.shadeUnlitFaces = source.shadeUnlitFaces;
        target.silhouetteShadowCaster = source.silhouetteShadowCaster;
        target.particleOccluder = source.particleOccluder;
        target.linkedTileRefsAuthored = source.linkedTileRefsAuthored;
        target.copyLinkedTileRefsFrom(source);
    }

    static boolean same(SpatialBlockData a, SpatialBlockData b) {
        return SpatialBlockData.sameGeometry(a, b) && (a == b || java.util.Objects.equals(a.name, b.name));
    }

    static void markChanged(World world, int layerEntityId, Object source) {
        DirtyTrackerSystem dirty = world.getSystem(DirtyTrackerSystem.class);
        if (dirty != null) {
            dirty.layer(layerEntityId);
            dirty.order(layerEntityId);
        }
        EventFlow.i().publish(new EventFlow.SpatialBlocksChanged(layerEntityId, EventFlow.tag(source)));
    }

    static com.badlogic.gdx.utils.Array<SpatialBlockData> snapshot(SpatialBlocksComponent component) {
        return SpatialStructureTopology.copyWalls(component);
    }

    static int indexOfLinkedPhysicsShape(
            PhysicsShapesComponent shapes, int spatialBlockId) {
        if (shapes == null || shapes.shapes == null || spatialBlockId <= 0) return -1;
        for (int i = 0; i < shapes.shapes.size; i++) {
            PhysicsShapeData shape = shapes.shapes.get(i);
            if (shape != null && shape.spatialBlockId == spatialBlockId) return i;
        }
        return -1;
    }

    static int countLinkedPhysicsShapes(
            PhysicsShapesComponent shapes, int spatialBlockId) {
        if (shapes == null || shapes.shapes == null || spatialBlockId <= 0) return 0;
        int count = 0;
        for (int i = 0; i < shapes.shapes.size; i++) {
            PhysicsShapeData shape = shapes.shapes.get(i);
            if (shape != null && shape.spatialBlockId == spatialBlockId) count++;
        }
        return count;
    }

    static Array<PhysicsShapeData> copyPhysicsShapes(PhysicsShapesComponent shapes) {
        Array<PhysicsShapeData> copy = new Array<>(
                true,
                shapes != null && shapes.shapes != null ? shapes.shapes.size : 0,
                PhysicsShapeData.class);
        if (shapes != null && shapes.shapes != null) {
            for (int i = 0; i < shapes.shapes.size; i++) {
                PhysicsShapeData shape = shapes.shapes.get(i);
                copy.add(shape != null ? shape.copy() : null);
            }
        }
        return copy;
    }

    static CommandOutcome validateBlocks(
            World world, int layerEntityId, Array<SpatialBlockData> snapshot) {
        SpatialBlocksComponent current = get(world, layerEntityId);
        return validateBlocks(world, layerEntityId, snapshot,
                current != null ? current.links : new Array<>(SpatialBlockLink.class));
    }

    static CommandOutcome validateBlocks(World world, int layerEntityId, Array<SpatialBlockData> snapshot,
                                         Array<SpatialBlockLink> links) {
        return validateBlocks(world, layerEntityId, snapshot, links, null);
    }

    private static CommandOutcome validateBlocks(World world, int layerEntityId, Array<SpatialBlockData> snapshot,
                                                 Array<SpatialBlockLink> links, java.util.function.Consumer<String> refusal) {
        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class)
                .getSafe(layerEntityId, null);
        SpatialStructureCompilation.Result compilation = SpatialStructureCompilation.tryCompile(
                snapshot, links, tiled != null ? tiled.data : null);
        if (compilation.success()) {
            SpatialBlocksComponent candidate = new SpatialBlocksComponent();
            candidate.blocks = snapshot;
            candidate.links = links;
            if (tiled != null && (tiled.lightingDescriptions.size > 0
                    || games.pixscape.runtime.render.lighting.TiledLayerLightingGeometry.hasSilhouetteCasters(candidate))) {
                try {
                    EditTileLightingDescriptionsCommand.validate(world, tiled, candidate, tiled.lightingDescriptions);
                } catch (IllegalArgumentException invalid) {
                    if (refusal != null) refusal.accept(invalid.getMessage());
                    if (Gdx.app != null) Gdx.app.error("SpatialBlockCommand", invalid.getMessage());
                    return CommandOutcome.REJECTED;
                }
            }
            return CommandOutcome.APPLIED;
        }
        if (refusal != null) refusal.accept("Invalid wall geometry: " + compilation.diagnostic());
        if (Gdx.app != null) {
            Gdx.app.error("SpatialBlockCommand",
                    "Rejected atomic wall snapshot for layer " + layerEntityId + ": "
                            + compilation.diagnostic());
        }
        return CommandOutcome.REJECTED;
    }

    static PreparedPhysicsBodyCandidate preparePhysicsCandidateAgainstBlocks(
            World world,
            int layerEntityId,
            Array<SpatialBlockData> candidateBlocks,
            Array<PhysicsShapeData> candidateShapes) {
        if (candidateShapes == null || candidateShapes.size == 0) return null;
        if (!FixtureCommandSupport.containsLinkedShape(candidateShapes)) {
            return PhysicsService.prepareBodyCandidate(candidateShapes);
        }
        SpatialBlocksComponent component = get(world, layerEntityId);
        if (component == null) {
            throw new IllegalArgumentException(
                    "SpatialBlocksComponent is required for linked physics compilation.");
        }
        Array<SpatialBlockData> originalBlocks = component.blocks;
        component.blocks = candidateBlocks;
        try {
            return PhysicsService.prepareBodyCandidate(
                    world,
                    layerEntityId,
                    candidateShapes,
                    FixtureCommandSupport.requireCurrentPixelsPerMeter());
        } finally {
            component.blocks = originalBlocks;
        }
    }

    static DeleteEntitiesCommand captureJointsForBodyRemoval(
            World world, HistoryIdRegistry historyIds, int bodyEntityId) {
        IntArray targets = new IntArray(1);
        targets.add(bodyEntityId);
        return new DeleteEntitiesCommand(world, historyIds,
                PhysicsService.collectJointsAffectedByEntityRemoval(world, targets, new IntArray()));
    }

    static void publishStaticTiledPhysicsCandidate(
            World world,
            int layerEntityId,
            Array<PhysicsShapeData> candidateShapes,
            PreparedPhysicsBodyCandidate prepared) {
        DirtyTrackerSystem dirty = world.getSystem(DirtyTrackerSystem.class);
        if (candidateShapes == null || candidateShapes.size == 0) {
            world.getMapper(PhysicsRuntimeBodyComponent.class).remove(layerEntityId);
            world.getMapper(PhysicsCompiledFixturesComponent.class).remove(layerEntityId);
            world.getMapper(PhysicsShapesComponent.class).remove(layerEntityId);
            world.getMapper(PhysicsBodyComponent.class).remove(layerEntityId);
        } else {
            PhysicsBodyComponent body = world.getMapper(PhysicsBodyComponent.class)
                    .getSafe(layerEntityId, null);
            if (body == null) {
                body = world.getMapper(PhysicsBodyComponent.class).create(layerEntityId);
                PhysicsService.initDefaultBody(body);
            }
            body.type = PhysicsBodyComponent.STATIC;
            PhysicsShapesComponent shapes = world.getMapper(PhysicsShapesComponent.class)
                    .getSafe(layerEntityId, null);
            if (shapes == null) {
                shapes = world.getMapper(PhysicsShapesComponent.class).create(layerEntityId);
            }
            PhysicsCompiledFixturesComponent compiled =
                    world.getMapper(PhysicsCompiledFixturesComponent.class)
                            .getSafe(layerEntityId, null);
            if (compiled == null) {
                compiled = world.getMapper(PhysicsCompiledFixturesComponent.class)
                        .create(layerEntityId);
            }
            PhysicsService.publishPreparedCandidate(shapes, compiled, prepared);
        }
        if (dirty != null) dirty.physics(layerEntityId, PhysicsDirtyBits.ALL);
    }

    static CommandOutcome replaceAllValidated(World world,
                                              int layerEntityId,
                                              Array<SpatialBlockData> snapshot) {
        SpatialBlocksComponent current = get(world, layerEntityId);
        return replaceAllValidated(world, layerEntityId, snapshot,
                current != null ? current.links : new Array<>(SpatialBlockLink.class));
    }

    static CommandOutcome replaceAllValidated(World world, int layerEntityId,
                                              Array<SpatialBlockData> snapshot, Array<SpatialBlockLink> links) {
        return replaceAllValidated(world, layerEntityId, snapshot, links, null);
    }

    static CommandOutcome replaceAllValidated(World world, int layerEntityId,
                                              Array<SpatialBlockData> snapshot, Array<SpatialBlockLink> links,
                                              java.util.function.Consumer<String> refusal) {
        var prepared = prepareReplacement(world, layerEntityId, snapshot, links, null, refusal);
        if (prepared == null) {
            return CommandOutcome.REJECTED;
        }
        prepared.publish(world, layerEntityId, getOrCreate(world, layerEntityId));
        return CommandOutcome.APPLIED;
    }

    record Replacement(SpatialBlocksComponent candidate, PreparedPhysicsBodyCandidate physics) {
        void publish(World world, int layer, SpatialBlocksComponent component) {
            component.blocks = candidate.blocks;
            component.links = candidate.links;
            component.revision++;
            if (physics != null) {
                var shapes = world.getMapper(PhysicsShapesComponent.class).get(layer);
                publishStaticTiledPhysicsCandidate(world, layer, shapes.shapes, physics);
            }
        }
    }

    /** Validate detached geometry and the complete body without borrowing the live block arrays for writes. */
    static Replacement prepareReplacement(World world, int layerEntityId, Array<SpatialBlockData> snapshot,
                                           Array<SpatialBlockLink> links, Float scale,
                                           java.util.function.Consumer<String> refusal) {
        if (validateBlocks(world, layerEntityId, snapshot, links, refusal) != CommandOutcome.APPLIED) {
            return null;
        }
        var candidate = new SpatialBlocksComponent();
        if (snapshot != null) {
            for (int i = 0; i < snapshot.size; i++) {
                candidate.blocks.add(snapshot.get(i).copy());
            }
        }
        candidate.links = SpatialBlockLinks.copy(links);
        var shapes = world.getMapper(PhysicsShapesComponent.class).getSafe(layerEntityId, null);
        if (!hasLinkedShape(shapes)) {
            return new Replacement(candidate, null);
        }
        var compiled = world.getMapper(PhysicsCompiledFixturesComponent.class).getSafe(layerEntityId, null);
        if (compiled == null || !compiled.valid || !world.getMapper(PhysicsBodyComponent.class).has(layerEntityId)) {
            if (refusal != null) {
                refusal.accept("The linked physics body has no valid compiled fixtures. The wall edit was not applied.");
            }
            return null;
        }
        try {
            var prepared = PhysicsService.prepareBodyCandidate(world, layerEntityId, shapes.shapes,
                    scale == null ? FixtureCommandSupport.requireCurrentPixelsPerMeter() : scale, null, candidate);
            return new Replacement(candidate, prepared);
        } catch (RuntimeException failure) {
            logPhysicsRejection(layerEntityId, failure.getMessage());
            if (refusal != null) {
                refusal.accept("Physics validation rejected the wall edit: " + failure.getMessage());
            }
            return null;
        }
    }

    private static boolean hasLinkedShape(PhysicsShapesComponent shapes) {
        if (shapes == null || shapes.shapes == null) return false;
        for (int i = 0; i < shapes.shapes.size; i++) {
            PhysicsShapeData shape = shapes.shapes.get(i);
            if (shape != null && shape.spatialBlockId > 0) return true;
        }
        return false;
    }

    private static void logPhysicsRejection(int layerEntityId, String diagnostic) {
        if (Gdx.app != null) {
            Gdx.app.error(
                    "SpatialBlockCommand",
                    "Rejected linked physics compilation for layer "
                            + layerEntityId + ": " + diagnostic);
        }
    }
}
