package games.pixscape.studio.service.asset;

import com.artemis.World;
import com.artemis.WorldConfiguration;
import com.artemis.managers.WorldSerializationManager;
import com.badlogic.gdx.files.FileHandle;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.spatial.SpatialRepresentationComponent;
import games.pixscape.runtime.spatial.ActorSpatialRectangleData;
import games.pixscape.runtime.spatial.ActorSpatialRectangles;
import games.pixscape.studio.history.HistoryIdRegistry;
import games.pixscape.studio.history.commands.EditActorSpatialRectangleCommand;
import games.pixscape.studio.history.commands.EditAnimationCommand;
import games.pixscape.studio.history.initializer.GenericEntityInitializer;
import games.pixscape.runtime.component.AssetRefComponent;
import games.pixscape.runtime.component.PixscapeIdentityComponent;
import games.pixscape.runtime.loading.SceneLoader;
import games.pixscape.runtime.loading.SceneMetaRuntime;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AnimationClipMeta;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.service.SceneService;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class AnimationAssetEntityReconcilerTest {
    @Rule
    public final TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void renamedClipPreservesSupportPlaybackAndSpatialVariant() {
        World world = new World(new WorldConfiguration());
        try {
            AnimationAssetMeta meta = animationMeta(17, "idle", "idle", "attack");
            meta.renamedClips.put("run", "attack");
            AnimationComponent animation = entity(world, 17, 17, "run");
            animation.reference = new games.pixscape.runtime.animation.AnimationReference(128, 170, 64, 12);
            animation.frame = 2;
            var spatial = world.getMapper(games.pixscape.runtime.component.spatial.SpatialRepresentationComponent.class)
                    .create(0);
            spatial.rectangles = new games.pixscape.runtime.spatial.ActorSpatialRectangles();
            var rectangle = new games.pixscape.runtime.spatial.ActorSpatialRectangleData();
            rectangle.pivotY = 37;
            spatial.rectangles.put(17, "run", rectangle);
            spatial.rectangles.bindInitial(17, "run");
            assertEquals(1, AnimationAssetEntityReconciler.reconcile(world, 17, meta, null, null));
            assertEquals("attack", animation.currentClip);
            assertEquals(12, animation.reference.y, 0);
            assertEquals(2, animation.frame);
            assertEquals(37, spatial.rectangles.get(17, "attack").pivotY, 0);
            assertEquals("attack", spatial.rectangles.referenceClip);
            assertNull(spatial.rectangles.get(17, "idle"));
            assertEquals(37, spatial.rectangles.resolve(17, "idle").pivotY, 0);
            AnimationAssetEntityReconciler.reconcile(world, 17, animationMeta(17, "idle", "idle"), null, null);
            assertEquals(-1, spatial.rectangles.referenceAssetId);
            assertNull(spatial.rectangles.resolve(17, "idle"));
        } finally {
            world.dispose();
        }
    }

    @Test
    public void inheritedAttackSurvivesHistoryClipboardSaveAndRuntimeExport() throws Exception {
        World world = new World(new WorldConfiguration().setSystem(new WorldSerializationManager()));
        World loaded = new World(new WorldConfiguration().setSystem(new WorldSerializationManager()));
        try {
            var catalog = new games.pixscape.studio.asset.AssetMetaDatabase();
            var hero = (AnimationAssetMeta) catalog.registerIfAbsent(games.pixscape.studio.asset.AssetType.ANIMATION,
                    "hero", "orig/animations/hero", AssetMeta.AssetScope.USER);
            hero.currentClip = "rest";
            hero.frameCount = 2;
            hero.fps = 12f;
            hero.clips.put("rest", new AnimationClipMeta(0, 0));
            hero.clips.put("attack", new AnimationClipMeta(1, 1));
            int heroId = hero.id();
            int id = world.create();
            world.getMapper(PixscapeIdentityComponent.class).create(id).stableId = 1;
            var asset = world.getMapper(AssetRefComponent.class).create(id);
            asset.assetId = heroId;
            asset.atlasTag = "scene1";
            var animation = world.getMapper(AnimationComponent.class).create(id);
            animation.animationAssetIds.add(heroId);
            animation.currentClip = "rest";
            var spatial = world.getMapper(SpatialRepresentationComponent.class).create(id);
            spatial.rectangles = new ActorSpatialRectangles();
            var rest = new ActorSpatialRectangleData();
            rest.width = .625f;
            rest.pivotY = -19;
            spatial.rectangles.put(heroId, "rest", rest);
            spatial.rectangles.bindInitial(heroId, "rest");
            world.process();
            var ids = new HistoryIdRegistry();
            var before = EditAnimationCommand.Snapshot.capture(animation, asset);
            var after = before.copy();
            after.currentClip = "attack";
            var select = new EditAnimationCommand(world, ids, id, before, after, null, null);
            select.redo();
            assertNull(spatial.rectangles.get(heroId, "attack"));
            var variant = spatial.rectangles.resolve(heroId, "attack").copy();
            assertTrue(new EditActorSpatialRectangleCommand(world, ids, id, heroId, "attack", variant, null).isNoop());
            variant.pivotY = 33;
            var edit = new EditActorSpatialRectangleCommand(world, ids, id, heroId, "attack", variant, null);
            edit.redo();
            assertEquals(.625f, spatial.rectangles.get(heroId, "attack").width, 0);
            assertEquals(-19, spatial.rectangles.get(heroId, "rest").pivotY, 0);
            edit.undo();
            assertNull(spatial.rectangles.get(heroId, "attack"));
            edit.redo();
            assertEquals(33, spatial.rectangles.resolve(heroId, "attack").pivotY, 0);
            edit.undo();
            var clipboard = new GenericEntityInitializer(world);
            clipboard.syncFrom(id);
            var duplicate = new GenericEntityInitializer(world).applySnapshotData(clipboard.toSnapshotData(id))
                    .toSnapshotData(2).actorSpatialRectangles;
            assertNull(duplicate.get(heroId, "attack"));
            duplicate.resolve(heroId, "attack").pivotY = 100;
            assertEquals(-19, spatial.rectangles.resolve(heroId, "attack").pivotY, 0);

            var project = new FileHandle(temporaryFolder.newFolder("studio"));
            var output = new FileHandle(temporaryFolder.newFolder("runtime"));
            project.child("scenes").mkdirs();
            SceneService.saveScene(world, project.child("scenes/scene1.json"), false);
            var config = new games.pixscape.studio.configuration.ProjectConfig();
            config.projectFileName = "actor";
            config.projectTitle = "Actor";
            config.exportRootPathDir = output.path();
            config.createSceneMeta("Main");
            config.getCurrentSceneMeta().nextEntityStableId = 2;
            catalog.save(project.child(games.pixscape.studio.io.StudioFs.FILE_ASSETS_JSON));
            games.pixscape.studio.configuration.RuntimeExport.exportRuntime(config, project, output);
            var meta = new SceneMetaRuntime();
            meta.nextEntityStableId = 2;
            var saved = SceneLoader.loadScene(loaded, output.child("pixscape-project/scenes/scene1.json"), false, meta);
            int restored = saved.entities.get(0);
            var values = loaded.getMapper(SpatialRepresentationComponent.class).get(restored).rectangles;
            assertEquals("attack", loaded.getMapper(AnimationComponent.class).get(restored).currentClip);
            assertNull(values.get(heroId, "attack"));
            assertEquals(-19, values.resolve(heroId, "attack").pivotY, 0);
            select.undo();
            assertEquals("rest", animation.currentClip);
            assertEquals(-19, spatial.rectangles.resolve(heroId, "rest").pivotY, 0);
        } finally {
            loaded.dispose();
            world.dispose();
        }
    }

    @Test
    public void changingAssetDefaultLeavesExistingPlaybackUntouched() {
        World world = new World(new WorldConfiguration());
        AnimationAssetMeta meta = animationMeta(17, "idle", "idle", "run");
        AnimationComponent animation = entity(world, 17, 17, "run");
        animation.fps = 7f;
        animation.stateTime = 3f;
        animation.frame = 4;
        animation.playing = false;
        animation.loop = false;
        AtomicInteger previews = new AtomicInteger();

        int changed = AnimationAssetEntityReconciler.reconcile(
                world, 17, meta, ignored -> previews.incrementAndGet(), null);

        assertEquals(0, changed);
        assertEquals("run", animation.currentClip);
        assertEquals(7f, animation.fps, 0f);
        assertEquals(3f, animation.stateTime, 0f);
        assertEquals(4, animation.frame);
        assertFalse(animation.playing);
        assertFalse(animation.loop);
        assertEquals(0, previews.get());
    }

    @Test
    public void removedClipUsesAuthoredCurrentClipAndRefreshesImmediately() {
        World world = new World(new WorldConfiguration());
        AnimationAssetMeta meta = animationMeta(17, "run", "idle", "run");
        AnimationComponent animation = entity(world, 17, 17, "removed");
        animation.fps = 9f;
        animation.stateTime = 8f;
        animation.frame = 5;
        animation.playing = false;
        AtomicInteger previews = new AtomicInteger();
        AtomicInteger events = new AtomicInteger();

        int changed = AnimationAssetEntityReconciler.reconcile(
                world,
                17,
                meta,
                ignored -> previews.incrementAndGet(),
                ignored -> events.incrementAndGet());

        assertEquals(1, changed);
        assertEquals("run", animation.currentClip);
        assertEquals(0f, animation.stateTime, 0f);
        assertEquals(-1, animation.frame);
        assertEquals(9f, animation.fps, 0f);
        assertFalse(animation.playing);
        assertEquals(1, previews.get());
        assertEquals(1, events.get());
    }

    @Test
    public void invalidConfiguredCurrentClipUsesDeterministicFirstAuthoredClip() {
        World world = new World(new WorldConfiguration());
        AnimationAssetMeta meta = animationMeta(17, "missing", "zeta", "alpha");
        AnimationComponent animation = entity(world, 17, 17, "removed");

        AnimationAssetEntityReconciler.reconcile(world, 17, meta, null, null);

        assertEquals("alpha", animation.currentClip);
    }

    @Test
    public void nonActiveAttachedAssetIsNotReconciled() {
        World world = new World(new WorldConfiguration());
        AnimationAssetMeta meta = animationMeta(17, "run", "run");
        AnimationComponent animation = entity(world, 31, 17, "other-active-clip");
        animation.stateTime = 2f;
        animation.frame = 3;
        AtomicInteger previews = new AtomicInteger();

        int changed = AnimationAssetEntityReconciler.reconcile(
                world, 17, meta, ignored -> previews.incrementAndGet(), null);

        assertEquals(0, changed);
        assertEquals("other-active-clip", animation.currentClip);
        assertEquals(2f, animation.stateTime, 0f);
        assertEquals(3, animation.frame);
        assertEquals(0, previews.get());
    }

    @Test
    public void reconcileAllRepairsInvalidClipWithoutChangingLoadedFps() {
        World world = new World(new WorldConfiguration());
        AnimationAssetMeta meta = animationMeta(17, "idle", "idle", "run");
        AnimationComponent animation = entity(world, 17, 17, "removed");
        animation.fps = 5f;
        animation.stateTime = 2f;
        animation.frame = 3;

        int changed = AnimationAssetEntityReconciler.reconcileAll(
                world, assetId -> assetId == 17 ? meta : null, null, null);

        assertEquals(1, changed);
        assertEquals("idle", animation.currentClip);
        assertEquals(5f, animation.fps, 0f);
        assertEquals(0f, animation.stateTime, 0f);
        assertEquals(-1, animation.frame);
    }

    @Test
    public void sharedAssetRetainsDistinctEntitySpeedsAcrossSceneReload() throws Exception {
        World source = new World(new WorldConfiguration().setSystem(new WorldSerializationManager()));
        World loaded = new World(new WorldConfiguration().setSystem(new WorldSerializationManager()));
        try {
            AnimationAssetMeta meta = animationMeta(17, "idle", "idle");
            float[] speeds = {7.5f, 19f};
            for (int i = 0; i < speeds.length; i++) {
                int id = source.create();
                source.getMapper(PixscapeIdentityComponent.class).create(id).stableId = i + 1;
                source.getMapper(AssetRefComponent.class).create(id).assetId = meta.id();
                AnimationComponent animation = source.getMapper(AnimationComponent.class).create(id);
                animation.animationAssetIds.add(meta.id());
                animation.currentClip = "idle";
                animation.fps = speeds[i];
            }
            source.process();
            FileHandle file = new FileHandle(temporaryFolder.newFile("scene.json"));
            SceneService.saveScene(source, file, false);

            meta.fps = 24f;
            SceneMetaRuntime scene = new SceneMetaRuntime();
            scene.nextEntityStableId = 3;
            var restored = SceneLoader.loadScene(loaded, file, false, scene);
            loaded.process();
            assertEquals(0, AnimationAssetEntityReconciler.reconcileAll(
                    loaded, id -> id == meta.id() ? meta : null, null, null));
            assertEquals(2, restored.entities.size());
            for (int i = 0; i < restored.entities.size(); i++) {
                int id = restored.entities.get(i);
                long stableId = loaded.getMapper(PixscapeIdentityComponent.class).get(id).stableId;
                assertEquals(meta.id(), loaded.getMapper(AssetRefComponent.class).get(id).assetId);
                assertEquals(speeds[(int) stableId - 1], loaded.getMapper(AnimationComponent.class).get(id).fps, 0f);
            }
        } finally {
            source.dispose();
            loaded.dispose();
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void invalidEditedMetadataFailsWithoutFabricatingDefaultClip() {
        World world = new World(new WorldConfiguration());
        AnimationAssetMeta meta = new AnimationAssetMeta(
                17, "animations/hero", "orig/animations/hero", AssetMeta.AssetScope.USER);
        meta.frameCount = 4;
        meta.fps = 12f;
        meta.currentClip = "default";
        entity(world, 17, 17, "removed");

        AnimationAssetEntityReconciler.reconcile(world, 17, meta, null, null);
    }

    private static AnimationComponent entity(World world,
                                             int activeAssetId,
                                             int attachedAssetId,
                                             String clip) {
        int entityId = world.create();
        AssetRefComponent assetRef = world.getMapper(AssetRefComponent.class).create(entityId);
        assetRef.assetId = activeAssetId;
        AnimationComponent animation = world.getMapper(AnimationComponent.class).create(entityId);
        animation.animationAssetIds.add(activeAssetId);
        if (attachedAssetId != activeAssetId) animation.animationAssetIds.add(attachedAssetId);
        animation.currentClip = clip;
        animation.fps = 12f;
        animation.playing = true;
        animation.loop = true;
        return animation;
    }

    private static AnimationAssetMeta animationMeta(int id,
                                                    String currentClip,
                                                    String... clipNames) {
        AnimationAssetMeta meta = new AnimationAssetMeta(
                id, "animations/hero", "orig/animations/hero", AssetMeta.AssetScope.USER);
        meta.frameCount = 8;
        meta.fps = 12f;
        meta.currentClip = currentClip;
        for (int i = 0; i < clipNames.length; i++) {
            meta.clips.put(clipNames[i], new AnimationClipMeta(i, i));
        }
        return meta;
    }
}
