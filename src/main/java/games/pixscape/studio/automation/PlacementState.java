package games.pixscape.studio.automation;

import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.EntityIndexComponent;
import games.pixscape.runtime.component.ParticleEmitterComponent;
import games.pixscape.runtime.component.PixscapeIdentityComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.component.VisibilityComponent;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.component.EntityMetaComponent;
import games.pixscape.studio.model.EntityKind;
import games.pixscape.studio.scene.SceneEditorContext;

/** Authored drop state only. Playback clocks, frame visuals and atlas handles can change independently. */
record PlacementState(String name, boolean visible, int z, float x, float y, float originX, float originY,
                      float scaleX, float scaleY, float rotation, Object settings) {
    private record Animation(String clip, float fps, boolean loop, boolean playing, int width, int height,
                             float anchorX, float anchorY) {}

    private record Particle(boolean autoStart, boolean loop, boolean ignoreAmbient) {}

    static PlacementState read(SceneEditorContext context, int id, AssetType type, int assetId, String relative) {
        var world = context.world();
        var kind = world.getMapper(EntityMetaComponent.class).get(id).kind;
        var asset = world.getMapper(AssetRefComponent.class).getSafe(id, null);
        var animation = world.getMapper(AnimationComponent.class).getSafe(id, null);
        var particle = world.getMapper(ParticleEmitterComponent.class).getSafe(id, null);
        var visibility = world.getMapper(VisibilityComponent.class).getSafe(id, null);
        var index = world.getMapper(EntityIndexComponent.class).getSafe(id, null);
        if (visibility == null || index == null) {
            return null;
        }
        Object settings = switch (type) {
            case IMAGE -> kind == EntityKind.SPRITE && asset != null && asset.assetId == assetId
                    && animation == null && particle == null ? kind : null;
            case ANIMATION -> {
                if (kind != EntityKind.ANIMATION || asset == null || asset.assetId != assetId
                        || particle != null || animation == null || animation.animationAssetIds.size != 1
                        || animation.animationAssetIds.first() != assetId || animation.reference == null) {
                    yield null;
                }
                var ref = animation.reference;
                yield new Animation(animation.currentClip, animation.fps, animation.loop, animation.playing,
                        ref.width, ref.height, ref.x, ref.y);
            }
            case PARTICLE -> kind == EntityKind.PARTICLE && asset == null && animation == null
                    && particle != null && relative.equals(particle.effectPath)
                    ? new Particle(particle.autoStart, particle.looping, particle.ignoreAmbientLighting) : null;
            default -> null;
        };
        var pose = world.getMapper(TransformComponent.class).get(id);
        var identity = world.getMapper(PixscapeIdentityComponent.class).get(id);
        return settings == null ? null : new PlacementState(identity.name, visibility.visible, index.zIndex,
                pose.x, pose.y, pose.originX, pose.originY, pose.scaleX, pose.scaleY, pose.rotationRad, settings);
    }
}
