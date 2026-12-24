package games.pixscape.studio.service.property;

import com.artemis.World;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.CustomPropertiesComponent;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.PixscapeTagComponent;
import games.pixscape.runtime.component.PolygonComponent;
import games.pixscape.runtime.component.PolylineComponent;
import games.pixscape.runtime.component.ShaderParamsComponent;
import games.pixscape.runtime.component.TiledAnimationComponent;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.service.entitygraph.EntityGraph;
import games.pixscape.studio.service.entitygraph.EntityGraphCaptureService;
import games.pixscape.studio.service.entitygraph.EntityGraphEntry;
import games.pixscape.studio.service.property.EntityPropertyService.Projection;

import java.util.List;
import java.util.function.Consumer;

/** Captured once per original. All variable-length authored data is bounded before expansion. */
record SpriteTemplate(EntityGraphEntry entry, int units) {
    static final class Budget {
        int used;

        void charge(int index, int amount) {
            if (amount < 0 || amount > 65536 - used) {
                throw new SceneBatch.Invalid(index, "DATA_LIMIT");
            }
            used += amount;
        }
    }

    static SpriteTemplate capture(World world, int id, int index, Consumer<EntityGraph> validateAssets) {
        var meta = world.getMapper(EntityMetaComponent.class).get(id);
        if (meta.kind != EntityKind.SPRITE || world.getMapper(AnimationComponent.class).has(id)
                || world.getMapper(ParticleEmitterComponent.class).has(id)
                || world.getMapper(TiledAnimationComponent.class).has(id)
                || world.getMapper(PolygonComponent.class).has(id) || world.getMapper(PolylineComponent.class).has(id)) {
            throw new SceneBatch.Invalid(index, "UNSUPPORTED_TARGET");
        }
        var budget = new Budget();
        budget.charge(index, 256);
        if (meta.note != null) {
            budget.charge(index, meta.note.length());
        }
        var tags = world.getMapper(PixscapeTagComponent.class).getSafe(id, null);
        if (tags != null && tags.tags != null) {
            for (var tag : tags.tags) {
                budget.charge(index, 8 + tag.length());
            }
        }
        var shader = world.getMapper(ShaderParamsComponent.class).getSafe(id, null);
        if (shader != null && shader.floats != null) {
            for (var param : shader.floats) {
                budget.charge(index, 16 + param.name.length());
            }
        }
        var custom = world.getMapper(CustomPropertiesComponent.class).getSafe(id, null);
        if (custom != null) {
            var set = custom.properties;
            if (set == null || set.size() > 64) {
                throw new SceneBatch.Invalid(index, "DATA_LIMIT");
            }
            var names = new Array<String>();
            set.copyNamesTo(names);
            for (String name : names) {
                budget.charge(index, 16 + name.length());
                switch (set.typeOf(name)) {
                    case STRING -> budget.charge(index, set.getString(name, "").length());
                    case BOOLEAN, INTEGER, FLOAT, COLOR, OBJECT -> {
                        // Fixed size. The graph normalizer rejects external object references.
                    }
                    default -> throw new SceneBatch.Invalid(index, "UNSUPPORTED_PROPERTY_DATA");
                }
            }
        }
        try {
            // A single, active non-member root is already normalized. Avoid scanning all scene identities.
            var graph = new EntityGraphCaptureService(world).captureNormalizedClipboard(IntArray.with(id));
            if (graph.size() != 1 || graph.activeLightCount() != 0) {
                throw new IllegalArgumentException("Expected a single sprite");
            }
            validateAssets.accept(graph);
            var entry = graph.entries().getFirst();
            var data = entry.initializer().toSnapshotData(entry.sourceEntityId());
            if (data.assetRefAtlasTag != null) {
                budget.charge(index, data.assetRefAtlasTag.length());
            }
            if (data.materialDebugAtlasTag != null) {
                budget.charge(index, data.materialDebugAtlasTag.length());
            }
            return new SpriteTemplate(entry, budget.used);
        } catch (SceneBatch.Invalid limit) {
            throw limit;
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            throw new SceneBatch.Invalid(index, "DUPLICATE_REJECTED");
        }
    }

    EntityGraph project(World world, Projection value) {
        var init = entry.initializerFor(world);
        var data = init.toSnapshotData(entry.sourceEntityId());
        var pose = value.pose();
        data.x = pose.x();
        data.y = pose.y();
        data.scaleX = pose.scaleX();
        data.scaleY = pose.scaleY();
        data.rotationRad = pose.rotationRad();
        data.originX = pose.originX();
        data.originY = pose.originY();
        data.identityName = value.name();
        data.visible = Boolean.TRUE.equals(value.visible());
        init.applySnapshotData(data);
        return new EntityGraph(List.of(new EntityGraphEntry(entry.sourceEntityId(), -1, false,
                init, entry.customProperties())));
    }
}
