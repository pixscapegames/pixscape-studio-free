package games.pixscape.studio.service.property;

import com.artemis.World;
import com.badlogic.gdx.utils.Array;
import games.pixscape.runtime.property.PropertySet;
import games.pixscape.studio.history.initializer.GenericEntityInitializer;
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
        var animation = world.getMapper(AnimationComponent.class).getSafe(id, null);
        if ((meta.kind == EntityKind.ANIMATION) != (animation != null)
                || animation != null && animation.animationAssetIds.size == 0
                || world.getMapper(ParticleEmitterComponent.class).has(id)
                || world.getMapper(TiledAnimationComponent.class).has(id)
                || world.getMapper(PolygonComponent.class).has(id) || world.getMapper(PolylineComponent.class).has(id)) {
            throw new SceneBatch.Invalid(index, "UNSUPPORTED_TARGET");
        }
        var budget = new Budget();
        budget.charge(index, 256);
        if (animation != null) {
            budget.charge(index, 4 * animation.animationAssetIds.size);
            if (animation.currentClip != null) {
                budget.charge(index, animation.currentClip.length());
            }
        }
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
                        // OBJECT values are resolved against the complete projected selection.
                    }
                    default -> throw new SceneBatch.Invalid(index, "UNSUPPORTED_PROPERTY_DATA");
                }
            }
        }
        try {
            // No member or simulated Body is admitted. Capture authored values once, retaining
            // stable OBJECT keys until every selected incarnation has a graph slot.
            var init = new GenericEntityInitializer(world);
            init.syncFrom(id);
            var entry = new EntityGraphEntry(id, -1, false, init, custom == null ? null : custom.properties);
            validateAssets.accept(new EntityGraph(List.of(entry)));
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

    EntityGraphEntry project(World world, int key, Projection value, PropertySet properties) {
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
        return new EntityGraphEntry(key, -1, false, init, properties);
    }
}
