package games.pixscape.studio.service.atlas;

import com.artemis.Aspect;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.graphics.OrthographicCamera;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.GL30;
import com.badlogic.gdx.math.Vector3;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.BufferUtils;
import com.badlogic.gdx.utils.IntArray;
import com.badlogic.gdx.utils.JsonReader;
import games.pixscape.runtime.component.SurfaceLightingComponent;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.runtime.configuration.AtlasFilter;
import games.pixscape.runtime.particle.ParticleEmitter;
import games.pixscape.runtime.render.FrameRenderQueue;
import games.pixscape.runtime.service.TextureRegistry;
import games.pixscape.runtime.tiled.TiledProjection;
import games.pixscape.studio.asset.*;
import games.pixscape.studio.batch.TextureArrayMeshBatchStudio;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.configuration.RuntimeExport;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.io.TileAnimationsIO;
import games.pixscape.studio.ui.asset.AssetNode;
import games.pixscape.studio.ui.asset.AssetsThumbsView;
import games.pixscape.studio.ui.asset.ImportDialog;
import games.pixscape.studio.ui.modal.StudioDialog;
import games.pixscape.studio.history.commands.EditLightingCommand;
import games.pixscape.studio.history.commands.TiledBrushCommand;
import games.pixscape.studio.service.asset.AssetUsageScanner;
import games.pixscape.studio.service.tiled.TiledBrushSession;
import games.pixscape.studio.service.tiled.TiledSpatialMutationPlanner;
import games.pixscape.studio.service.SceneService;
import games.pixscape.studio.service.StudioGlTestScope;
import games.pixscape.studio.system.StudioRenderSubmitSystem;
import games.pixscape.studio.ui.main.StudioApplicationAdapter;
import games.pixscape.studio.ui.main.WorldCanvas;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.List;
import java.util.Set;

import static games.pixscape.studio.service.AtlasFilterGlCheck.checkFilter;
import static org.junit.Assert.*;

/**
 * Real editor/canvas, real fallback producers and real pack/publication; only worker scheduling is controlled.
 */
public final class StudioForwardDropGlCheck implements AutoCloseable {
    private final String home = System.getProperty("user.home");
    private final ProjectConfig previous = ProjectConfig.getInstance();
    private final StudioGlTestScope globals = new StudioGlTestScope();
    private StudioApplicationAdapter app;
    private final java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();
    private games.pixscape.runtime.service.AtlasRuntimeService.TextureArrayBundle protectedBundle;
    private long protectedRebuildCount;
    private final String previousDiagnostics = System.getProperty(games.pixscape.studio.service.GpuSnapshotManager.PROPERTY_DIAGNOSTICS);

    public StudioForwardDropGlCheck() throws Exception {
        System.setProperty(games.pixscape.studio.service.GpuSnapshotManager.PROPERTY_DIAGNOSTICS, "true");
    }

    public void run() throws Exception {
        run(1);
    }

    public void run(int pages) throws Exception {
        var fixture = initialize(pages);
        var root = fixture.root();
        var cfg = ProjectConfig.getInstance();
        var meta = cfg.getCurrentSceneMeta();
        var db = fixture.db();
        var canvas = app.getCanvas();
        var tag = canvas.getAttachedSceneContext().sceneIdentity();
        var atlas = canvas.getAtlasService();
        var executor = fixture.executor();
        int layer = canvas.getLayerService().getLayerEntity(0);
        var ops = canvas.getEditorOps();
        // Establish an already published scene before adding anything under test.
        int background = ops.createStandaloneSprite(imageName(db, "background"), -80, 0);
        for (int page = 1; page < pages; page++) {
            assertTrue(ops.createStandaloneSprite(imageName(db, "page-" + page), -10000, -10000) >= 0);
        }
        frame(canvas);
        publish(executor, atlas);
        frame(canvas);
        assertPacked(canvas, background);
        if (pages == 1) {
            undoSavePreviewRedo(canvas, executor, root, db, tag);
        }
        var active = ((TextureArrayMeshBatchStudio) canvas.getMetricsBatch()).getBundle();
        assertEquals("Real multipage atlas", pages, atlas.getAtlas(tag).getTextures().size);
        benchmarkDrops(canvas, db, pages);
        protect(canvas);

        int image = ops.createStandaloneSprite(imageName(db, "image"), 0, 0);
        frame(canvas);
        assertPending(canvas, image);
        assertSame(active, bundle(canvas));
        assertTrue("The dropped image has red pixels on the canvas before packing", (pixel(canvas, image) >>> 24) > 100);
        assertTrue(atlas.hasAsyncPackQueuedOrRunningFor(tag));
        assertTrue("Pack requested during production debounce", atlas.isPackRequested());
        assertFalse(atlas.isPackInProgress());
        assertEquals("No worker before debounce expires", 0, executor.queued());
        clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS - 1);
        frame(canvas);
        assertTrue(atlas.isPackRequested());
        assertEquals(0, executor.queued());
        clock.incrementAndGet();
        frame(canvas);
        assertTrue("Worker is blocked", atlas.isPackInProgress());
        assertTrue(executor.queued() > 0);
        float x = canvas.getEcsWorld().getMapper(TransformComponent.class).get(image).x;
        ops.applyTransform(IntArray.with(image), null, null, 12f, 0f, null, null, null, null, null);
        frame(canvas);
        assertEquals(x + 12, canvas.getEcsWorld().getMapper(TransformComponent.class).get(image).x, .01f);

        int animation = ops.createAnimationSprite("walk", 65, 0);
        assertTrue(animation >= 0);
        frame(canvas);
        assertPending(canvas, animation);
        assertTrue("Animation restarts debounce", atlas.isPackRequested());
        assertFalse(atlas.isPackInProgress());
        clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
        frame(canvas);
        assertTrue(atlas.isPackInProgress());
        var handles = new java.util.HashSet<Integer>();
        var framePixels = new java.util.HashSet<Integer>();
        for (int i = 0; i < 12; i++) {
            frame(canvas);
            handles.add(texture(canvas, animation));
            framePixels.add(pixel(canvas, animation));
        }
        assertTrue("Animation advances while no worker can finish", handles.size() > 1);
        assertTrue("Animated pixels change before publication", framePixels.size() > 1);
        ops.applyTransform(IntArray.with(animation), null, null, 0f, 12f, null, null, null, null, null);
        frame(canvas);
        assertPending(canvas, animation);

        int map = ops.addTiledMap(layer, 2, 2, TiledProjection.ORTHO, 32, 32, 2);
        var component = canvas.getEcsWorld().getMapper(TiledLayerComponent.class).get(map);
        var brush = new games.pixscape.studio.service.tiled.TiledBrushSession(map);
        brush.apply(component, 0, 0, db.findByLogicalPath("tile").id());
        var history = canvas.getHistoryManager();
        history.execute(new games.pixscape.studio.history.commands.TiledBrushCommand(canvas.getEcsWorld(), app.getSceneService(),
                history.historyIds(), history.historyIds().ensureForEntity(map), brush.toPlan(), new games.pixscape.studio.service.tiled.TiledSpatialMutationPlanner()));
        frame(canvas);
        assertDomain(canvas, FrameRenderQueue.SOURCE_TILED, false);

        int animatedTileId = createTileAnimation(db);
        var animatedBrush = new games.pixscape.studio.service.tiled.TiledBrushSession(map);
        animatedBrush.apply(component, 1, 1, animatedTileId);
        history.execute(new games.pixscape.studio.history.commands.TiledBrushCommand(canvas.getEcsWorld(), app.getSceneService(),
                history.historyIds(), history.historyIds().ensureForEntity(map), animatedBrush.toPlan(), new games.pixscape.studio.service.tiled.TiledSpatialMutationPlanner()));
        assertTilePlayback(canvas, component, false);
        assertTrue(atlas.hasAsyncPackQueuedOrRunningFor(tag));
        assertTrue(executor.queued() > 0);
        assertSame(active, bundle(canvas));

        int particle = ops.createParticleEffect("spark.p", -25, 55);
        assertTrue(particle >= 0);
        for (int i = 0; i < 5; i++) frame(canvas);
        assertDomain(canvas, FrameRenderQueue.SOURCE_VFX, false);
        assertSame("No publication before releasing the worker", active, bundle(canvas));
        assertPacked(canvas, background);
        assertPending(canvas, image);
        assertPending(canvas, animation);
        clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
        frame(canvas);
        assertTrue(atlas.isPackInProgress());
        assertDomain(canvas, FrameRenderQueue.SOURCE_VFX, false);

        // A real composite and successive drops share the same old multipage bundle.
        int composite = ops.createGameObject(150, -90);
        frame(canvas);
        int nested = ops.createGameObjectInGameObject(composite);
        frame(canvas);
        IntArray loadEntities = new IntArray();
        for (int drop = 0; drop < 6; drop++) {
            int sprite = ops.createStandaloneSpriteInGameObject(nested, imageName(db, "image"), "sprite-" + drop);
            int clip = ops.createAnimationSpriteInGameObject(composite, "walk", "animation-" + drop);
            loadEntities.add(sprite);
            loadEntities.add(clip);
            frame(canvas);
            assertPending(canvas, sprite);
            assertPending(canvas, clip);
            clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
            frame(canvas);
            assertTrue(atlas.isPackInProgress());
        }
        // Exercise the real asset-library drop entry point, including non-active animation dependencies.
        FileHandle objectFile = root.child("gameobjects/drop.gameobject");
        var objectService = canvas.getGameObjectAssetService();
        objectService.saveGameObject(objectFile,
                new games.pixscape.studio.service.entitygraph.EntityGraphCaptureService(canvas.getEcsWorld())
                        .captureForGameObject(IntArray.with(composite)));
        var objectAsset = objectService.loadGameObjectAsset(objectFile);
        int objectAnimationId = db.findByLogicalPath("object-walk").id();
        for (var entry : objectAsset.entities) {
            if (entry.animation != null) {
                entry.assetRef.assetId = objectAnimationId;
                entry.animation.animationAssetIds.clear();
                entry.animation.animationAssetIds.add(objectAnimationId);
                entry.animation.animationAssetIds.add(db.findByLogicalPath("object-idle").id());
            }
        }
        new games.pixscape.runtime.gameobject.GameObjectAssetLoader().save(objectFile, objectAsset);
        var payload = new games.pixscape.studio.ui.asset.dnd.DragPayload();
        payload.type = "gameObject";
        payload.path = objectFile.path();
        IntArray objectVisuals = new IntArray();
        for (int drop = 0; drop < 2; drop++) {
            long beforeDrop = atlas.currentPackGeneration();
            canvas.handleGameObjectDrop(payload, 150 + drop * 60, 180);
            frame(canvas);
            assertTrue("Game Object animations request a pack", atlas.currentPackGeneration() > beforeDrop
                    || atlas.hasAsyncPackQueuedOrRunningFor(tag));
            assertEquals(6 * (drop + 1), entitiesForAsset(canvas, objectAnimationId).size);
        }
        objectVisuals.addAll(entitiesForAsset(canvas, objectAnimationId));
        for (int i = 0; i < objectVisuals.size; i++) {
            assertPending(canvas, objectVisuals.get(i));
        }
        assertFalse("Game Object drops must not copy animation inputs on the render thread",
                root.child("atlases/input/" + tag).child(root.child("orig/animations/object-walk").list("png")[0].name()).exists());
        history.undo();
        frame(canvas);
        assertEquals(6, entitiesForAsset(canvas, objectAnimationId).size);
        history.redo();
        frame(canvas);
        objectVisuals = entitiesForAsset(canvas, objectAnimationId);
        assertEquals(12, objectVisuals.size);
        for (int i = 0; i < objectVisuals.size; i++) {
            assertPending(canvas, objectVisuals.get(i));
            loadEntities.add(objectVisuals.get(i));
        }
        int texturesBefore = games.pixscape.studio.service.StandaloneTextureCache.all().size;
        int bulkAnimation;
        com.badlogic.gdx.Files originalFiles = Gdx.files;
        boolean[] duringDrop = {true};
        Gdx.files = (com.badlogic.gdx.Files) java.lang.reflect.Proxy.newProxyInstance(
                com.badlogic.gdx.Files.class.getClassLoader(), new Class<?>[]{com.badlogic.gdx.Files.class},
                (proxy, method, arguments) -> {
                    Object result = method.invoke(originalFiles, arguments);
                    return result instanceof FileHandle handle ? new ManifestOnlyFileHandle(handle, duringDrop) : result;
                });
        long bulkStart = System.nanoTime();
        try {
            bulkAnimation = ops.createAnimationSprite("bulk", -140, 90);
        } finally {
            duringDrop[0] = false;
            Gdx.files = originalFiles;
        }
        long bulkCreated = System.nanoTime();
        assertTrue(bulkAnimation >= 0);
        FileHandle bulkSource = root.child("orig/animations/bulk").list("png")[0];
        assertFalse("Animation frame copies must be deferred until the worker runs",
                root.child("atlases/input/" + tag).child(bulkSource.name()).exists());
        assertEquals("A 128-frame drop loads only its first texture", texturesBefore + 1,
                games.pixscape.studio.service.StandaloneTextureCache.all().size);
        var bulkTransform = canvas.getEcsWorld().getMapper(TransformComponent.class).get(bulkAnimation);
        assertEquals(-140, bulkTransform.x, .001f);
        assertEquals(90, bulkTransform.y, .001f);
        assertEquals(16, bulkTransform.originX, .001f);
        assertEquals(16, bulkTransform.originY, .001f);
        var bulkPlayback = canvas.getEcsWorld().getMapper(games.pixscape.runtime.component.AnimationComponent.class).get(bulkAnimation);
        assertEquals(8, bulkPlayback.fps, .001f);
        assertEquals("all", bulkPlayback.currentClip);
        assertTrue(bulkPlayback.playing);
        assertTrue(bulkPlayback.loop);
        frame(canvas);
        assertPending(canvas, bulkAnimation);
        System.out.printf(java.util.Locale.ROOT, "DND_BULK pages=%d frames=128 createMs=%.3f visibleMs=%.3f%n",
                pages, (bulkCreated - bulkStart) / 1e6, (System.nanoTime() - bulkStart) / 1e6);
        int light = ops.createPointLight(-25, 45);
        // New orthographic lights start with shadows off. Exercise the shared shadow pass explicitly.
        history.execute(new EditLightingCommand(canvas.getEcsWorld(), history.historyIds(), light,
                EditLightingCommand.Property.QUALITY, 1));
        canvas.getEcsWorld().getMapper(SurfaceLightingComponent.class).create(image).shadowCaster = true;
        canvas.getEcsWorld().getMapper(SurfaceLightingComponent.class).create(animation).shadowCaster = true;
        frame(canvas);
        assertTrue("Unpacked sprites are already published as casters", queue(canvas).lighting.casters.size >= 2);
        assertTrue("Their shared shadow pass runs before packing", canvas.getEcsWorld().getSystem(StudioRenderSubmitSystem.class).lightingRenderer().shadowDraws > 0);
        capture(root, "pending.png");
        // Cold renderer switching and both layouts must admit the already live previews.
        meta.useNormalMaps = false;
        frame(canvas);
        assertPending(canvas, image);
        meta.forwardLighting = false;
        frame(canvas);
        assertPending(canvas, image);
        assertDomain(canvas, FrameRenderQueue.SOURCE_TILED, false);
        assertDomain(canvas, FrameRenderQueue.SOURCE_VFX, false);
        meta.lightingEnabled = false;
        frame(canvas);
        assertPending(canvas, image);
        assertPending(canvas, animation);
        meta.lightingEnabled = true;
        meta.forwardLighting = true;
        meta.useNormalMaps = true;
        frame(canvas);

        int deleted = ops.createStandaloneSprite(imageName(db, "image"), -60, -50);
        frame(canvas);
        ops.deleteEntities(IntArray.with(deleted));
        frame(canvas);
        int undone = ops.createStandaloneSprite(imageName(db, "image"), 60, -50);
        frame(canvas);
        canvas.getHistoryManager().undo();
        frame(canvas);
        int undoneAnimation = ops.createAnimationSprite("walk", 100, -50);
        frame(canvas);
        history.undo();
        frame(canvas);
        int deletedParticle = ops.createParticleEffect("spark.p", -100, -50);
        frame(canvas);
        ops.deleteEntities(IntArray.with(deletedParticle));
        frame(canvas);
        var removedTile = new games.pixscape.studio.service.tiled.TiledBrushSession(map);
        removedTile.apply(component, 1, 0, db.findByLogicalPath("tile").id());
        history.execute(new games.pixscape.studio.history.commands.TiledBrushCommand(canvas.getEcsWorld(), app.getSceneService(),
                history.historyIds(), history.historyIds().ensureForEntity(map), removedTile.toPlan(), new games.pixscape.studio.service.tiled.TiledSpatialMutationPlanner()));
        frame(canvas);
        history.undo();
        frame(canvas);
        assertEquals(0, component.data.getTile(1, 0));
        assertFalse(canvas.getEcsWorld().getEntityManager().isActive(deleted));
        assertFalse(canvas.getEcsWorld().getEntityManager().isActive(undone));
        assertFalse(canvas.getEcsWorld().getEntityManager().isActive(undoneAnimation));
        assertFalse(canvas.getEcsWorld().getEntityManager().isActive(deletedParticle));
        var fallbackSystem = canvas.getEcsWorld().getSystem(games.pixscape.studio.system.StudioParticleFallbackSystem.class);
        var fallbackEffects = (com.badlogic.gdx.utils.IntMap<?>) field(fallbackSystem.getClass(), "effects").get(fallbackSystem);
        Object standaloneSimulation = fallbackEffects.get(particle);
        assertNotNull(standaloneSimulation);
        long packGeneration = atlas.currentPackGeneration();
        int fallbackHandle = texture(canvas, image);
        ProjectConfig.getInstance().sceneAtlasMagFilter = AtlasFilter.Nearest;
        canvas.applySceneFilter(ProjectConfig.getInstance().sceneFilters());
        assertEquals(packGeneration, atlas.currentPackGeneration());
        assertSame(active, bundle(canvas));
        checkFilter(active.textureArray, AtlasFilter.Linear, AtlasFilter.Nearest);
        assertEquals(fallbackHandle, texture(canvas, image));
        checkFilter(TextureRegistry.getByHandle(fallbackHandle), AtlasFilter.Linear, AtlasFilter.Nearest);
        publish(executor, atlas);
        checkFilter(bundle(canvas).textureArray, AtlasFilter.Linear, AtlasFilter.Nearest);
        assertSame("Standalone particle simulation transfers intact to the atlas",
                standaloneSimulation, canvas.getEcsWorld().getSystem(games.pixscape.runtime.system.RenderParticleSyncSystem.class).prepareEffect(particle));
        frame(canvas);
        assertSame("No queued refresh may restart the transferred simulation", standaloneSimulation,
                canvas.getEcsWorld().getSystem(games.pixscape.runtime.system.RenderParticleSyncSystem.class).prepareEffect(particle));
        var publishedParticleSystem = canvas.getEcsWorld().getSystem(games.pixscape.runtime.system.RenderParticleSyncSystem.class);
        var transferred = (com.badlogic.gdx.utils.IntMap<?>) field(publishedParticleSystem.getClass(), "effects")
                .get(publishedParticleSystem);
        assertNull("A deleted emitter must never transfer", transferred.get(deletedParticle));
        Object runningSimulation = publishedParticleSystem.prepareEffect(particle);
        long generationBeforeReuse = atlas.currentPackGeneration();
        int reusedParticle = ops.createParticleEffect("spark.p", -125, 55);
        frame(canvas);
        assertSame("Creating another emitter does not reset existing simulation", runningSimulation,
                publishedParticleSystem.prepareEffect(particle));
        var secondSimulation = publishedParticleSystem.prepareEffect(reusedParticle);
        assertNotNull("New emitter is prepared after aspect insertion", secondSimulation);
        assertNotSame("Emitters share a model, not their particles", runningSimulation, secondSimulation);
        assertEquals("Reusing published particle textures needs no pack", generationBeforeReuse, atlas.currentPackGeneration());
        ops.deleteEntities(IntArray.with(reusedParticle));
        frame(canvas);
        assertNotSame(active, bundle(canvas));
        assertPacked(canvas, image);
        assertPacked(canvas, animation);
        assertPacked(canvas, bulkAnimation);
        assertNotNull("Non-active Game Object animations must also be packed",
                atlas.resolveBinding(db.findByLogicalPath("object-idle").id(), tag));
        for (int i = 0; i < loadEntities.size; i++) {
            assertPacked(canvas, loadEntities.get(i));
        }
        protect(canvas);
        assertDomain(canvas, FrameRenderQueue.SOURCE_TILED, true);
        assertDomain(canvas, FrameRenderQueue.SOURCE_VFX, true);
        assertFalse(canvas.getEcsWorld().getEntityManager().isActive(deleted));
        assertFalse(canvas.getEcsWorld().getEntityManager().isActive(undone));
        assertFalse(canvas.getEcsWorld().getEntityManager().isActive(undoneAnimation));
        assertFalse(canvas.getEcsWorld().getEntityManager().isActive(deletedParticle));
        assertEquals("No tile resurrected by publication", 0, component.data.getTile(1, 0));
        assertTilePlayback(canvas, component, true);
        capture(root, "published.png");

        int retainedNormalGlHandle = 0;
        if (pages == 1) {
            var owner = canvas.getAttachedSceneContext();
            var sceneDocument = app.getEditorDocumentManager().activeDocument();
            var playback = owner.world().getMapper(games.pixscape.runtime.component.AnimationComponent.class).get(animation);
            playback.playing = false;
            frame(canvas);
            double stateTime = playback.stateTime;
            int animationPixel = pixel(canvas, animation);
            var particleSystem = owner.world().getSystem(games.pixscape.runtime.system.RenderParticleSyncSystem.class);
            var normalBefore = atlas.resolveNormal(db.findByLogicalPath("tile").id(), tag);
            assertNotNull("Normal pages are published with the color atlas", normalBefore);
            retainedNormalGlHandle = TextureRegistry.getByHandle(normalBefore.textureHandle).getTextureObjectHandle();
            var liveEffect = particleSystem.prepareEffect(particle);
            var liveEmitter = liveEffect.getEmitters().first();
            var particles = liveEmitter.getParticles();
            int[] life = new int[particles.length];
            for (int i = 0; i < particles.length; i++) {
                life[i] = particles[i] != null ? field(ParticleEmitter.Particle.class, "currentLife").getInt(particles[i]) : -1;
            }
            protectedBundle = null;
            openObject(root);
            atlas.requestAsyncPack(tag);
            publish(executor, atlas);
            protectedBundle = null;
            app.getEditorDocumentManager().activate(sceneDocument.key());
            assertSame("Atlas rebind preserves live particle simulation", liveEffect, particleSystem.prepareEffect(particle));
            assertEquals(stateTime, playback.stateTime, 0f);
            var normalAfter = atlas.resolveNormal(db.findByLogicalPath("tile").id(), tag);
            assertNotNull(normalAfter);
            assertNotSame(normalBefore, normalAfter);
            assertEquals("Unchanged embedded normals keep their page", retainedNormalGlHandle,
                    TextureRegistry.getByHandle(normalAfter.textureHandle).getTextureObjectHandle());
            assertTrue("Retained normal pages are live before first render",
                    Gdx.gl.glIsTexture(TextureRegistry.getByHandle(normalAfter.textureHandle).getTextureObjectHandle()));
            for (int i = 0; i < particles.length; i++) {
                assertEquals("Rebind does not advance/restart particle life", life[i], particles[i] != null ? field(ParticleEmitter.Particle.class, "currentLife").getInt(particles[i]) : -1);
            }
            frame(canvas);
            assertEquals("Paused animation keeps its exact frame pixels", animationPixel, pixel(canvas, animation));
            assertDomain(canvas, FrameRenderQueue.SOURCE_VFX, true);
            assertTilePlayback(canvas, component, true);
            playback.playing = true;
            protect(canvas);
        }

        // Real pack failure: corrupt an input after the previous valid publication.
        int failed = ops.createStandaloneSprite(imageName(db, "later"), -40, -40);
        frame(canvas);
        assertPending(canvas, failed);
        var coherentAtlas = atlas.getAtlas(tag);
        int coherentRevision = atlas.publicationRevision(tag);
        var coherentBundle = bundle(canvas);
        long coherentRebuildCount = rebuilds(canvas);
        int retryAnimationId = db.findByLogicalPath("retry").id();
        for (var entry : objectAsset.entities) {
            if (entry.animation != null) {
                entry.assetRef.assetId = retryAnimationId;
                entry.animation.animationAssetIds.clear();
                entry.animation.animationAssetIds.add(retryAnimationId);
            }
        }
        new games.pixscape.runtime.gameobject.GameObjectAssetLoader().save(objectFile, objectAsset);
        canvas.handleGameObjectDrop(payload, 210, 220);
        frame(canvas);
        var broken = root.child(db.findByLogicalPath("later").sourceRelPath());
        var validImage = broken.readBytes();
        broken.writeString("invalid image", false);
        publish(executor, atlas, false);
        frame(canvas);
        assertNotNull(atlas.lastPackCompletion().failure());
        assertSame(coherentAtlas, atlas.getAtlas(tag));
        assertEquals(coherentRevision, atlas.publicationRevision(tag));
        assertSame(coherentBundle, bundle(canvas));
        assertEquals(coherentRebuildCount, rebuilds(canvas));
        protect(canvas);
        for (int i = 0; i < 5; i++) {
            frame(canvas);
        }
        assertPending(canvas, failed);
        assertPacked(canvas, image);
        assertFalse(atlas.hasAsyncPackQueuedOrRunningFor(tag));
        capture(root, "failed-pack.png");
        broken.writeBytes(validImage, false);
        canvas.handleGameObjectDrop(payload, 250, 220);
        frame(canvas);
        assertTrue("A new Game Object drop retries an unpublished animation after pack failure",
                atlas.hasAsyncPackQueuedOrRunningFor(tag));
        long retryGeneration = atlas.currentPackGeneration();
        canvas.handleGameObjectDrop(payload, 290, 220);
        frame(canvas);
        assertEquals("An identical drop does not restart an already queued retry",
                retryGeneration, atlas.currentPackGeneration());
        publish(executor, atlas);
        if (pages == 1) {
            assertFalse("Replaced normal pages are freed", Gdx.gl.glIsTexture(retainedNormalGlHandle));
            var replacement = atlas.resolveNormal(db.findByLogicalPath("tile").id(), tag);
            assertTrue(Gdx.gl.glIsTexture(TextureRegistry.getByHandle(replacement.textureHandle).getTextureObjectHandle()));
        }
        frame(canvas);
        assertPacked(canvas, failed);
        assertNotNull(atlas.resolveBinding(retryAnimationId, tag));
        IntArray retriedVisuals = entitiesForAsset(canvas, retryAnimationId);
        assertEquals(18, retriedVisuals.size);
        for (int i = 0; i < retriedVisuals.size; i++) {
            assertPacked(canvas, retriedVisuals.get(i));
        }
        canvas.handleGameObjectDrop(payload, 330, 220);
        frame(canvas);
        assertEquals("An already published Game Object needs no new pack", retryGeneration, atlas.currentPackGeneration());
        assertFalse(atlas.hasAsyncPackQueuedOrRunningFor(tag));
        assertNotSame(coherentBundle, bundle(canvas));
        System.out.println("Studio Forward blocked-pack validation: image, animated frames, static and animated Tiled frames, additive particles, transform, deletion/undo, superseded requests, publication, failure, Legacy. Captures: " + root.path());
    }

    public StudioApplicationAdapter application() {
        return app;
    }

    /** Authors and saves a mixed scene before the measured asynchronous open. */
    void verifyColdEdits() throws Exception {
        var fixture = initialize(2);
        var root = fixture.root();
        var atlases = Files.createDirectories(root.file().toPath().resolve("atlases"));
        assertFalse(Files.exists(atlases.resolve("input")));
        try (var watcher = atlases.getFileSystem().newWatchService()) {
            atlases.register(watcher, java.nio.file.StandardWatchEventKinds.ENTRY_CREATE);
            verifyColdEdits(fixture, watcher);
        }
    }

    private void verifyColdEdits(Fixture fixture, java.nio.file.WatchService watcher) throws Exception {
        var root = fixture.root();
        var db = fixture.db();
        var canvas = app.getCanvas();
        var service = canvas.getAtlasService();
        var scene = app.getSceneService();
        var inputs = service.inputService();
        String tag = "scene1";
        for (String logical : new String[]{"image", "benchmark", "background", "spark", "page-1"}) {
            canvas.getEditorOps().createStandaloneSprite(imageName(db, logical), -10000, -10000);
        }
        frame(canvas);
        publish(fixture.executor(), service);
        protectedBundle = null;
        SceneService.saveScene(canvas.getEcsWorld(), root.child("scenes/scene1.json"), false);
        var file = root.child("project.json");
        root.child("export").mkdirs();
        ProjectConfig.ProjectIO.saveProject(ProjectConfig.getInstance(), file);
        scene.unloadProjectToEmptyEditor();
        assertNull(inputs.capture(root, tag).accepted());
        app.getBottomBar().act(0);
        assertFalse(app.getBottomBar().findActor("worldAtlasStatus").isVisible());
        scene.tryOpenProject(file, "classic").ifPresent(error -> { throw new AssertionError(error.cause()); });
        var cfg = ProjectConfig.getInstance();
        var cold = inputs.capture(root, tag).accepted();
        assertNotNull(cold);
        assertEquals(2, cold.plan().pages().size());
        checkAtlasStatus(cold.plan());
        assertNull(inputs.capture(root, "scene2").accepted());
        scene.saveProjectAndCurrentScene();
        assertSame("Unchanged Save skips WORLD", cold, inputs.capture(root, tag).accepted());
        int entity = entitiesForAsset(canvas, db.findByLogicalPath("image").id()).first();
        canvas.getEditorOps().applyTransform(IntArray.with(entity), null, null, 12f, 0f, null, null, null, null, null);
        frame(canvas);
        scene.saveProjectAndCurrentScene();
        assertSame("A translation preserves the installed pages", cold, inputs.capture(root, tag).accepted());
        assertEquals(0, cold.reads());
        assertEquals(0, cold.encoded());
        var delivery = root.child("export").child(RuntimeExport.RUNTIME_DIR_NAME).child("atlases");
        for (var page : cold.plan().pages().values()) {
            assertEquals(-1L, Files.mismatch(page, delivery.child(page.getFileName().toString()).file().toPath()));
        }
        assertFalse(delivery.child("input").exists());
        var red = WorldAtlasPacker.colorKey(imageName(db, "image"));
        var alias = WorldAtlasPacker.colorKey(imageName(db, "benchmark"));
        var blue = WorldAtlasPacker.colorKey(imageName(db, "background"));
        var yellow = WorldAtlasPacker.colorKey(imageName(db, "spark"));
        var initial = cold.plan().regions();
        assertEquals(initial.get(red).slot(), initial.get(alias).slot());
        assertNotEquals(initial.get(blue).slot(), initial.get(yellow).slot());
        assertNotEquals(initial.get(blue).pixels(), initial.get(yellow).pixels());

        var paths = new java.util.HashSet<>(inputs.collectRequiredAtlasInputPathsForScene(cfg, canvas.getEcsWorld(),
                cfg.getCurrentSceneMeta(), db, new TileAnimationsMetaDatabase()));
        paths.add(db.findByLogicalPath("later").sourceRelPath());
        assertTrue(inputs.select(root, tag, paths, db));
        SceneAtlasLoaderService.packSceneAtlas(cfg, tag, root, inputs);
        var first = inputs.capture(root, tag).accepted();
        assertEquals(1, first.encoded());
        System.out.println("Cold WORLD addition reads=" + first.reads() + " encoded=" + first.encoded());
        assertEquals(2, first.plan().pages().size());
        initial.forEach((key, region) -> assertEquals(region.slot(), first.plan().regions().get(key).slot()));
        assertPixel(first.plan(), blue, 0xff0000ff);
        assertPixel(first.plan(), yellow, 0xffffff00);
        assertPixel(first.plan(), red, 0xffff0000);

        String path = db.findByLogicalPath("benchmark").sourceRelPath();
        png(root.child(path), Color.GREEN);
        inputs.invalidate(root, tag, java.util.Set.of(java.nio.file.Path.of(path)));
        inputs.select(root, tag, paths, db);
        inputs.resumeInstalled(root, tag, service.getAtlas(tag));
        assertNull(inputs.publishedPlan(root, tag));
        SceneAtlasLoaderService.packSceneAtlas(cfg, tag, root, inputs);
        var split = inputs.publishedPlan(root, tag);
        assertEquals(initial.get(red).slot(), split.regions().get(red).slot());
        assertPixel(split, red, 0xffff0000);
        assertPixel(split, alias, 0xff00ff00);
        assertTrue(paths.remove(path));
        assertTrue(inputs.select(root, tag, paths, db));
        SceneAtlasLoaderService.packSceneAtlas(cfg, tag, root, inputs);
        var removed = inputs.publishedPlan(root, tag);
        assertFalse(removed.regions().containsKey(alias));
        assertPixel(removed, red, 0xffff0000);

        png(root.child("huge.png"), Color.GRAY, 2046);
        paths.add("huge.png");
        assertTrue(inputs.select(root, tag, paths, db));
        SceneAtlasLoaderService.packSceneAtlas(cfg, tag, root, inputs);
        var bigger = inputs.capture(root, tag).accepted();
        assertEquals(3, bigger.plan().pages().size());
        assertEquals(1, bigger.encoded());
        assertEquals(1, bigger.reads());
        inputs.forgetReplacedPages(root, tag);
        inputs.resumeInstalled(root, tag, service.getAtlas(tag));
        assertTrue(inputs.capture(root, tag).accepted().plan().pages().isEmpty());
        var sentinel = Files.createTempFile(root.child("atlases").file().toPath(), "events-", ".end");
        boolean drained = false;
        while (!drained) {
            var key = watcher.poll(5, java.util.concurrent.TimeUnit.SECONDS);
            assertNotNull("Missing filesystem events", key);
            for (var event : key.pollEvents()) {
                assertNotEquals(java.nio.file.StandardWatchEventKinds.OVERFLOW, event.kind());
                assertNotEquals("input", event.context().toString());
                drained |= sentinel.getFileName().equals(event.context());
            }
            key.reset();
        }
        assertFalse(root.child("atlases/input").exists());
        service.markRepackRequired(root, tag);
        scene.tryOpenProject(file, "recovery").ifPresent(error -> { throw new AssertionError(error.cause()); });
        assertNull(inputs.capture(root, tag).accepted());
        scene.saveProjectAndCurrentScene();
        assertNotNull(inputs.publishedPlan(root, tag));

        // A forced pack of an empty scene never visits an external source.
        inputs.select(root, "scene2", java.util.Set.of(), db);
        SceneAtlasLoaderService.packSceneAtlas(cfg, "scene2", root, inputs);
        service.load("scene2", root.child("atlases/scene2.atlas"));
        inputs.resumeInstalled(root, "scene2", service.getAtlas("scene2"));
        assertEquals(1, inputs.publishedPlan(root, "scene2").regions().size());
        service.markRepackRequired(root, "scene2");
        SceneAtlasLoaderService.packSceneAtlas(cfg, "scene2", root, inputs);
        var empty = inputs.capture(root, "scene2").accepted();
        assertEquals(0, empty.encoded());
        assertPixel(empty.plan(), empty.plan().regions().keySet().iterator().next(), 0xffffffff);

        var marker = root.child("atlases/" + tag + ".repack-required");
        marker.writeString("foreign", false);
        var projectFile = scene.getStudioProjectFile();
        var saved = projectFile.readBytes();
        int later = db.findByLogicalPath("later").id();
        assertThrows(IllegalStateException.class, () -> scene.addRuntimeAvailableSprite(later));
        assertFalse(ProjectConfig.getInstance().getCurrentSceneMeta().runtimeAvailability.spriteAssetIds.contains(later));
        assertThrows(IllegalStateException.class, () -> scene.addRuntimeAvailableSprite(later));
        assertArrayEquals(saved, projectFile.readBytes());
        assertEquals("foreign", marker.readString());
        assertTrue(marker.delete());
        scene.saveProjectAndCurrentScene();
        assertFalse(ProjectConfig.ProjectIO.loadProject(projectFile).getCurrentSceneMeta().runtimeAvailability.spriteAssetIds.contains(later));

        // Unlike a rejected new declaration, a deleted asset must stay removed after reopening.
        var current = ProjectConfig.getInstance();
        current.getCurrentSceneMeta().runtimeAvailability.spriteAssetIds.add(later);
        ProjectConfig.ProjectIO.saveProject(current, projectFile);
        assertTrue(inputs.selectScene(current, canvas.getEcsWorld(), current.getCurrentSceneMeta(), db, new TileAnimationsMetaDatabase()));
        // An unreadable model prevents proving that the selection is unused.
        current.getCurrentSceneMeta().runtimeAvailability.gameObjectIds.add("gameobjects/missing.gameobject");
        var failure = assertThrows(RuntimeException.class, () -> scene.deleteProjectAssets(Array.with(later)));
        assertTrue(failure.getMessage(), failure.getMessage().contains("missing.gameobject"));
        assertNotNull(scene.getAssetMetaDatabase().findById(later));
        assertTrue(ProjectConfig.ProjectIO.loadProject(projectFile).getCurrentSceneMeta().runtimeAvailability.spriteAssetIds.contains(later));
        current.getCurrentSceneMeta().runtimeAvailability.gameObjectIds.clear();
        // Keep the post-commit failure witness using a missing frame during derived synchronization.
        var walk = db.findByLogicalPath("walk");
        current.getCurrentSceneMeta().runtimeAvailability.animationAssetIds.add(walk.id());
        assertTrue(root.child(walk.sourceRelPath()).list()[0].delete());
        var syncFailure = assertThrows(RuntimeException.class, () -> scene.deleteProjectAssets(Array.with(later)));
        assertTrue(syncFailure.getMessage(), syncFailure.getMessage().contains("animation"));
        assertNull(scene.getAssetMetaDatabase().findById(later));
        assertFalse(ProjectConfig.ProjectIO.loadProject(projectFile).getCurrentSceneMeta().runtimeAvailability.spriteAssetIds.contains(later));
    }

    enum CellAction { DELETE, REIMPORT, REIMPORT_AFTER_REDO }

    void verifyRestoredCell(CellAction action) throws Exception {
        var fixture = initialize(1);
        var root = fixture.root();
        root.child("export").mkdirs();
        var scene = app.getSceneService();
        var source = root.child("external/Ground");
        png(source.child("a.png"), Color.ORANGE);
        png(source.child("a_n.png"), Color.BLUE);
        png(source.child("b.png"), Color.GREEN);
        png(source.child("c.png"), Color.WHITE);
        var imported = scene.applyTilesetImportPlan(scene.prepareTilesetDirectoryImport(source, null, -1));
        var assets = scene.getAssetMetaDatabase();
        int set = imported.tilesetAssetId();
        int used = imported.localTileAssetIds().get(0);
        int unused = imported.localTileAssetIds().get(1);
        var tile = (TileAssetMeta) assets.findById(used);
        var color = root.child(tile.sourceRelPath());
        var normal = root.child(tile.normalSourceRelPath);
        var free = root.child(assets.findById(unused).sourceRelPath());
        byte[] pixels = color.readBytes();
        byte[] normals = normal.readBytes();

        var documents = app.getEditorDocumentManager();
        var canvas = app.getCanvas();
        var first = documents.activeDocument().key();
        var owner = canvas.getAttachedSceneContext();
        var world = owner.world();
        var history = owner.historyManager();
        var layers = world.getAspectSubscriptionManager().get(Aspect.all(TiledLayerComponent.class));
        var all = world.getAspectSubscriptionManager().get(Aspect.all());
        int layer = canvas.getLayerService().getLayerEntity(0);
        int map = canvas.getEditorOps().addTiledMap(layer, 2, 2, TiledProjection.ORTHO, 32, 32, 2);
        int stable = owner.identityRegistry().getStableId(map);
        long historyId = history.historyIds().ensureForEntity(map);
        var tiled = world.getMapper(TiledLayerComponent.class);
        var brush = new TiledBrushSession(map);
        brush.apply(tiled.get(map), 0, 0, used);
        history.execute(new TiledBrushCommand(world, scene, history.historyIds(), historyId,
                brush.toPlan(), new TiledSpatialMutationPlanner()));
        frame(canvas);
        publish(fixture.executor(), canvas.getAtlasService());
        protectedBundle = null;
        scene.saveProjectAndCurrentScene();
        scene.createNewScene("Other");
        var second = documents.activeDocument().key();
        var other = canvas.getAttachedSceneContext();
        assertTrue(documents.activate(first));
        canvas.getEditorOps().deleteTiledMap(map);
        frame(canvas);
        assertEquals(0, layers.getEntities().size());
        scene.saveProjectAndCurrentScene();
        var cfg = ProjectConfig.getInstance();
        assertFalse(AssetUsageScanner.scanTileset(cfg, assets, set, List.of(other)).used());
        var catalog = root.child(StudioFs.FILE_ASSETS_JSON);
        var before = catalog.readBytes();
        var project = scene.getStudioProjectFile();
        var saved = project.readBytes();
        var graph = root.child("scenes").child(owner.sceneMeta().getFile());
        var graphBefore = graph.readBytes();

        games.pixscape.studio.service.asset.TilesetReimportService.Plan beforeUndo = null;
        if (action == CellAction.REIMPORT) {
            assertTrue(source.child("a.png").delete());
            assertTrue(source.child("a_n.png").delete());
            beforeUndo = scene.prepareTilesetDirectoryImport(source, null, set);
            assertTrue(beforeUndo.removed().contains(used));
        }
        long frames = owner.processedFrameCount();
        assertTrue(app.undoActiveDocument());
        assertTrue(documents.activate(second));
        assertFalse(owner.isActive());
        int restored = owner.identityRegistry().findByStableId(stable);
        assertTrue(restored >= 0);
        assertEquals(restored, history.historyIds().entityOfHistoryId(historyId));
        assertEquals(used, tiled.get(restored).data.getTile(0, 0));
        assertFalse(layers.getActiveEntityIds().get(restored));
        assertFalse(all.getActiveEntityIds().get(restored));
        assertEquals(frames, owner.processedFrameCount());
        if (action == CellAction.REIMPORT) {
            assertEquals(1, AssetUsageScanner.scanTileset(cfg, assets, set, List.of(other, owner)).occurrenceCount());
            assertFalse(all.getActiveEntityIds().get(restored));
            var stale = beforeUndo;
            assertThrows(IllegalArgumentException.class, () -> scene.applyTilesetImportPlan(stale));
            assertArrayEquals(before, catalog.readBytes());
            assertArrayEquals(normals, normal.readBytes());
            assertArrayEquals(pixels, color.readBytes());
            png(source.child("a.png"), Color.ORANGE);
            png(source.child("a_n.png"), Color.BLUE);
            reimportMissing(source, set, used, unused, owner.sceneMeta().getName(), root, free);
            assertEquals(frames, owner.processedFrameCount());
            assertFalse(layers.getActiveEntityIds().get(restored));
            assertArrayEquals(pixels, color.readBytes());
            assertArrayEquals(normals, normal.readBytes());
            return;
        }

        long revision = history.getMutationRevision();
        var declared = List.copyOf(owner.sceneMeta().runtimeAvailability.tiledTileAssetIds);
        var otherDeclared = List.copyOf(other.sceneMeta().runtimeAvailability.tiledTileAssetIds);
        for (boolean published : new boolean[]{false, true}) {
            if (published) {
                assertTrue(documents.activate(first));
                frame(canvas);
                assertTrue(documents.activate(second));
            }
            boolean marker = AtlasStudioService.isRepackRequired(root, owner.sceneIdentity());
            boolean otherMarker = AtlasStudioService.isRepackRequired(root, other.sceneIdentity());
            boolean otherDirty = other.isDirty();
            long beforeRequest = owner.processedFrameCount();
            var refusal = assertThrows(IllegalStateException.class, () -> scene.deleteTilesetDirectory("Ground"));
            assertTrue(refusal.getMessage(), refusal.getMessage().contains(owner.sceneMeta().getName()));
            assertEquals(1, AssetUsageScanner.scanTileset(cfg, assets, set, List.of(other, owner)).occurrenceCount());
            assertEquals(published, layers.getActiveEntityIds().get(restored));
            assertEquals(published ? beforeRequest : frames, owner.processedFrameCount());
            assertEquals(declared, owner.sceneMeta().runtimeAvailability.tiledTileAssetIds);
            assertEquals(otherDeclared, other.sceneMeta().runtimeAvailability.tiledTileAssetIds);
            assertEquals(otherMarker, AtlasStudioService.isRepackRequired(root, other.sceneIdentity()));
            assertEquals(otherDirty, other.isDirty());
            assertTrue(free.exists());
            assertArrayEquals(pixels, color.readBytes());
            assertArrayEquals(normals, normal.readBytes());
            assertArrayEquals(before, catalog.readBytes());
            assertArrayEquals(saved, project.readBytes());
            assertArrayEquals(graphBefore, graph.readBytes());
            assertEquals(marker, AtlasStudioService.isRepackRequired(root, owner.sceneIdentity()));
            assertTrue(owner.isDirty());
            assertTrue(history.canRedo());
            assertEquals(revision, history.getMutationRevision());
        }
        assertTrue(documents.activate(first));
        assertTrue(app.redoActiveDocument());
        frame(canvas);
        assertEquals(-1, owner.identityRegistry().findByStableId(stable));
        scene.saveProjectAndCurrentScene();
        assertTrue(documents.activate(second));
        if (action == CellAction.REIMPORT_AFTER_REDO) {
            reimportMissing(source, set, used, unused, null, root, free);
        } else {
            scene.deleteTilesetDirectory("Ground");
            assertNull(AssetMetaDatabase.load(catalog).findById(set));
        }
        assertFalse(color.exists());
        assertFalse(normal.exists());
        assertNull(AssetMetaDatabase.load(catalog).findById(used));
    }

    private void reimportMissing(FileHandle source, int set, int used, int unused, String sceneName,
                                 FileHandle root, FileHandle free) {
        assertTrue(source.child("a.png").delete());
        assertTrue(source.child("a_n.png").delete());
        assertTrue(source.child("b.png").delete());
        var service = app.getSceneService();
        var plan = service.prepareTilesetDirectoryImport(source, null, set);
        assertEquals(plan.summary(), sceneName == null ? Set.of(used, unused) : Set.of(unused), plan.removed());
        if (sceneName != null) {
            assertEquals(Set.of(used), plan.retained().keySet());
            assertTrue(plan.summary(), plan.retained().get(used).contains(sceneName));
        }
        service.applyTilesetImportPlan(plan);
        var db = AssetMetaDatabase.load(root.child(StudioFs.FILE_ASSETS_JSON));
        assertNull(db.findById(unused));
        assertFalse(free.exists());
        if (sceneName != null) {
            var retained = (TileAssetMeta) db.findById(used);
            assertEquals(set, retained.tilesetId);
            assertTrue(root.child(retained.normalSourceRelPath).exists());
        }
    }

    void verifyClosedAnimationRemoval() throws Exception {
        var fixture = initialize(1);
        var root = fixture.root();
        root.child("export").mkdirs();
        var scene = app.getSceneService();
        var canvas = app.getCanvas();
        var documents = app.getEditorDocumentManager();
        var first = documents.activeDocument().key();
        var owner = canvas.getAttachedSceneContext();
        String name = owner.sceneMeta().getName();
        var graph = root.child("scenes").child(owner.sceneMeta().getFile());
        var animation = fixture.db().findByLogicalPath("walk");
        var free = fixture.db().findByLogicalPath("later");
        var frames = root.child(animation.sourceRelPath());
        var image = root.child(free.sourceRelPath());
        var catalog = root.child(StudioFs.FILE_ASSETS_JSON);
        canvas.getEditorOps().createAnimationSprite("walk", 0, 0);
        frame(canvas);
        scene.saveProjectAndCurrentScene();
        var entities = new JsonReader().parse(graph).get("entities");
        int clips = 0;
        for (var entity : entities) {
            var component = entity.get("components").get("AnimationComponent");
            if (component != null) {
                var ids = component.get("animationAssetIds");
                assertTrue(ids.isObject());
                assertEquals(1, ids.getInt("size"));
                assertEquals(animation.id(), ids.get("items").getInt(0));
                clips++;
            }
        }
        assertEquals(1, clips);
        assertTrue(owner.sceneMeta().runtimeAvailability.animationAssetIds.isEmpty());
        scene.createNewScene("Other");
        var other = documents.activeDocument().key();
        assertTrue(documents.closeNow(first));
        assertTrue(owner.isDisposed());
        var selected = Array.with(free.id(), animation.id());
        var before = catalog.readBytes();
        var firstFrame = frames.child("walk__a" + animation.id() + "_0.png");
        var secondFrame = frames.child("walk__a" + animation.id() + "_1.png");
        var pixels = firstFrame.readBytes();
        var next = secondFrame.readBytes();
        var freePixels = image.readBytes();
        var failure = assertThrows(AssetUsageScanner.AssetDeletionRejectedException.class,
                () -> scene.deleteProjectAssets(selected));
        assertTrue(failure.getMessage(), failure.getMessage().contains(name));
        assertArrayEquals(before, catalog.readBytes());
        var reloaded = AssetMetaDatabase.load(catalog);
        assertNotNull(reloaded.findById(free.id()));
        assertNotNull(reloaded.findById(animation.id()));
        assertArrayEquals(freePixels, image.readBytes());
        assertEquals(2, frames.list().length);
        assertArrayEquals(pixels, firstFrame.readBytes());
        assertArrayEquals(next, secondFrame.readBytes());

        scene.changeSceneNow(name);
        var objects = entitiesForAsset(canvas, animation.id());
        assertEquals(1, objects.size);
        canvas.getEditorOps().deleteEntities(objects);
        frame(canvas);
        scene.saveProjectAndCurrentScene();
        assertTrue(documents.activate(other));
        scene.deleteProjectAssets(selected);
        assertFalse(frames.exists());
        assertFalse(image.exists());
        reloaded = AssetMetaDatabase.load(catalog);
        assertNull(reloaded.findById(animation.id()));
        assertNull(reloaded.findById(free.id()));
    }

    void verifySpriteRemoval() throws Exception {
        var fixture = initialize(1);
        fixture.root().child("export").mkdirs();
        var image = fixture.db().findByLogicalPath("spark");
        var canvas = app.getCanvas();
        canvas.getEditorOps().createStandaloneSprite(imageName(fixture.db(), "spark"), 0, 0);
        frame(canvas);
        app.getSceneService().saveProjectAndCurrentScene();
        games.pixscape.studio.service.TileObjectProject.verifyRestoredUsage(app, image, -1, image.logicalPath(),
                () -> app.getSceneService().deleteProjectAssets(Array.with(image.id())));
    }

    void verifyObjectRemoval(boolean animated) throws Exception {
        var fixture = initialize(1);
        app.getSceneService().unloadProjectToEmptyEditor();
        games.pixscape.studio.service.TileObjectProject.verifyObjectRemoval(fixture.root().file(), app, animated);
    }

    void verifyMutation(boolean reimport) throws Exception {
        var fixture = initialize(1);
        var root = fixture.root();
        var cfg = ProjectConfig.getInstance();
        root.child("export").mkdirs();
        for (String name : new String[]{"Preview", "Stored", "Independent"}) {
            if (cfg.getSceneMeta(name) == null) {
                cfg.createSceneMeta(name);
            }
            root.child("scenes/" + cfg.getSceneMeta(name).getFile()).writeString("{}", false);
        }
        cfg.setCurrentSceneByName("Preview");
        if (reimport) {
            verifySheet(fixture, cfg);
        } else {
            verifyRemovals(fixture, cfg);
        }
    }

    private void verifySheet(Fixture fixture, ProjectConfig cfg) throws Exception {
        var root = fixture.root();
        var scene = app.getSceneService();
        var inputs = app.getCanvas().getAtlasService().inputService();
        var sheet = new ImportDialog.ImportItem(root.child("strip.png"));
        sheet.type = ImportDialog.ImportType.SPRITESHEET;
        sheet.tileWidth = sheet.tileHeight = 4;
        writeStrip(sheet.file, Color.RED, Color.BLUE);
        scene.importAssets(Array.with(sheet));
        var asset = (AnimationAssetMeta) fixture.db().findByLogicalPath(StudioFs.PREFIX_ANIMATIONS + "strip");
        int id = asset.id();
        cfg.getSceneMeta("Stored").runtimeAvailability.animationAssetIds.add(id);
        var file = scene.getStudioProjectFile();
        ProjectConfig.ProjectIO.saveProject(cfg, file);
        var frames = new java.util.HashSet<String>();
        for (var image : root.child(asset.sourceRelPath()).list()) {
            frames.add(asset.sourceRelPath() + "/" + image.name());
        }
        assertEquals(2, frames.size());
        inputs.select(root, "scene2", frames, fixture.db());
        SceneAtlasLoaderService.packSceneAtlas(cfg, "scene2", root, inputs);
        SceneAtlasLoaderService.packSceneAtlas(cfg, "scene3", root, inputs);
        var captured = inputs.capture(root, "scene2");
        var independent = root.child("atlases/scene3.png").readBytes();
        var output = root.child("export");
        RuntimeExport.exportRuntime(cfg, root, output, inputs);
        var atlas = output.child(RuntimeExport.RUNTIME_DIR_NAME).child("atlases/scene2.atlas");
        assertStrip(atlas, 0xffff0000, 0xff0000ff);
        var valid = atlas.sibling("scene2.png").readBytes();
        var descriptor = atlas.readBytes();
        writeStrip(sheet.file, Color.GREEN, Color.YELLOW);
        var marker = root.child("atlases/scene2.repack-required");
        marker.writeString("foreign", false);
        var catalog = root.child("assets.json").readBytes();
        var original = root.child(frames.iterator().next());
        var pixels = original.readBytes();
        var earlier = new ImportDialog.ImportItem(root.child("earlier.png"));
        png(earlier.file, Color.BLUE);
        earlier.type = ImportDialog.ImportType.IMAGE;
        var selection = Array.with(earlier, sheet);
        assertThrows(IllegalStateException.class, () -> scene.importAssets(selection));
        var error = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        scene.importAssetsWithProgress(selection, null, () -> fail("Expected marker conflict"), error::set);
        assertTrue(error.get() instanceof IllegalStateException);
        assertEquals("foreign", marker.readString());
        assertNull(scene.getAssetMetaDatabase().findByLogicalPath(StudioFs.PREFIX_IMAGES + "earlier"));
        assertArrayEquals(catalog, root.child("assets.json").readBytes());
        assertArrayEquals(pixels, original.readBytes());
        assertTrue(marker.delete());
        scene.importAssets(Array.with(sheet));
        assertEquals(id, AssetMetaDatabase.load(root.child("assets.json")).findByLogicalPath(StudioFs.PREFIX_ANIMATIONS + "strip").id());
        var reopened = ProjectConfig.ProjectIO.loadProject(file);
        var fresh = new SceneAtlasInputService();
        var frameFile = root.child(frames.iterator().next());
        var replacement = frameFile.readBytes();
        frameFile.writeString("unreadable PNG", false);
        var failure = assertThrows(RuntimeException.class, () -> RuntimeExport.exportRuntime(reopened, root, output, fresh));
        assertTrue(failure.getMessage(), failure.getMessage().contains("Stored") && failure.getMessage().contains("strip"));
        assertArrayEquals(valid, atlas.sibling("scene2.png").readBytes());
        assertArrayEquals(descriptor, atlas.readBytes());
        frameFile.writeBytes(replacement, false);
        RuntimeExport.exportRuntime(reopened, root, output, fresh);
        assertStrip(atlas, 0xff00ff00, 0xffffff00);
        assertTrue(AtlasStudioService.isRepackRequired(root, "scene2"));
        assertFalse(inputs.isCurrent(captured));
        assertFalse(AtlasStudioService.isRepackRequired(root, "scene3"));
        assertFalse(AtlasStudioService.isRepackRequired(root, "scene1"));
        reopened.setCurrentSceneByName("Stored");
        var world = new com.artemis.World();
        try {
            fresh.resumeInstalled(root, "scene2", null);
            fresh.selectScene(reopened, world, reopened.getCurrentSceneMeta(),
                    AssetMetaDatabase.load(root.child("assets.json")), new TileAnimationsMetaDatabase());
        } finally {
            world.dispose();
        }
        SceneAtlasLoaderService.packSceneAtlas(reopened, "scene2", root, fresh);
        assertFalse(AtlasStudioService.isRepackRequired(root, "scene2"));
        RuntimeExport.exportRuntime(reopened, root, output, fresh);
        assertStrip(atlas, 0xff00ff00, 0xffffff00);
        assertArrayEquals(independent, root.child("atlases/scene3.png").readBytes());
    }

    private static void writeStrip(FileHandle file, Color first, Color second) {
        var pixels = new Pixmap(8, 4, Pixmap.Format.RGBA8888);
        try {
            pixels.setColor(first);
            pixels.fill();
            pixels.setColor(second);
            pixels.fillRectangle(4, 0, 4, 4);
            PixmapIO.writePNG(file, pixels);
        } finally {
            pixels.dispose();
        }
    }

    private static void assertStrip(FileHandle file, int... colors) throws Exception {
        var atlas = new com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData(file, file.parent(), false);
        int count = 0;
        for (var region : atlas.getRegions()) {
            if (region.index >= 0) {
                var image = javax.imageio.ImageIO.read(region.page.textureFile.file());
                assertEquals(colors[region.index], image.getRGB(region.left, region.top));
                count++;
            }
        }
        assertEquals(colors.length, count);
    }

    private void confirmImageDeletion(AssetMeta free, AssetMeta image, String expectedUsage) throws Exception {
        var panel = app.getAssetsPanel();
        var view = field(panel.getClass(), "thumbsView").get(panel);
        var command = AssetsThumbsView.class.getDeclaredMethod("showDeleteAssetDialog", Array.class);
        command.setAccessible(true);
        var actors = app.getUiStage().getActors();
        int before = actors.size;
        var selection = Array.with(
                AssetNode.fromAssetMeta(AssetNode.Kind.IMAGE, AssetNode.Root.IMAGES, free.sourceRelPath(), free),
                AssetNode.fromAssetMeta(AssetNode.Kind.IMAGE, AssetNode.Root.IMAGES, image.sourceRelPath(), image));
        command.invoke(view, selection);
        var confirmation = (StudioDialog) actors.peek();
        assertEquals("Delete Asset", confirmation.getTitleLabel().getText().toString());
        var confirm = confirmation.getClass().getDeclaredMethod("result", Object.class);
        confirm.setAccessible(true);
        selection.clear();
        confirm.invoke(confirmation, true);
        confirmation.remove();
        if (expectedUsage != null) {
            assertEquals(before + 1, actors.size);
            var refusal = (StudioDialog) actors.peek();
            assertEquals("Asset In Use", refusal.getTitleLabel().getText().toString());
            String message = refusal.getContentTable().getChildren().first().toString();
            assertTrue(message, message.contains(expectedUsage));
            assertTrue(message, message.contains(image.logicalPath()));
            refusal.remove();
        }
        assertEquals(before, actors.size);
        app.getUiStage().act(0f);
    }

    private void verifyRemovals(Fixture fixture, ProjectConfig cfg) throws Exception {
        var scene = app.getSceneService();
        var root = fixture.root();
        var db = fixture.db();
        var first = db.findByLogicalPath("later");
        var last = db.findByLogicalPath("image");
        var active = cfg.getCurrentSceneMeta().runtimeAvailability;
        var closed = cfg.getSceneMeta("Stored").runtimeAvailability;
        active.spriteAssetIds.add(first.id());
        closed.spriteAssetIds.add(last.id());
        var project = scene.getStudioProjectFile();
        ProjectConfig.ProjectIO.saveProject(cfg, project);
        var marker = root.child("atlases/scene2.repack-required");
        marker.writeString("foreign", false);
        var original = root.child(first.sourceRelPath()).readBytes();
        var other = root.child(last.sourceRelPath()).readBytes();
        var catalog = root.child("assets.json").readBytes();
        var saved = project.readBytes();
        var selected = Array.with(first.id(), last.id());
        assertThrows(IllegalStateException.class, () -> scene.deleteProjectAssets(selected));
        assertTrue(AtlasStudioService.isRepackRequired(root, "scene1"));
        assertArrayEquals(original, root.child(first.sourceRelPath()).readBytes());
        assertArrayEquals(other, root.child(last.sourceRelPath()).readBytes());
        assertArrayEquals(catalog, root.child("assets.json").readBytes());
        assertArrayEquals(saved, project.readBytes());
        assertNotNull(scene.getAssetMetaDatabase().findById(first.id()));
        assertNotNull(scene.getAssetMetaDatabase().findById(last.id()));
        assertTrue(cfg.getCurrentSceneMeta().runtimeAvailability.spriteAssetIds.contains(first.id()));
        assertTrue(cfg.getSceneMeta("Stored").runtimeAvailability.spriteAssetIds.contains(last.id()));
        assertTrue(ProjectConfig.ProjectIO.loadProject(project).getSceneMeta("Stored").runtimeAvailability.spriteAssetIds.contains(last.id()));
        assertEquals("foreign", marker.readString());
        assertTrue(marker.delete());
        var file = StudioFs.requireGameObjectFile(cfg, "gameobjects/guard.gameobject");
        var model = new games.pixscape.runtime.gameobject.GameObjectAsset();
        model.rootSourceEntityId = 1;
        var parent = new games.pixscape.runtime.gameobject.GameObjectAsset.GameObjectEntityData();
        parent.sourceEntityId = 1;
        parent.transform = new games.pixscape.runtime.gameobject.GameObjectAsset.TransformData();
        parent.transform.scaleX = parent.transform.scaleY = 1f;
        parent.gameObject = new games.pixscape.runtime.gameobject.GameObjectAsset.GameObjectData();
        model.entities.add(parent);
        var visual = new games.pixscape.runtime.gameobject.GameObjectAsset.GameObjectEntityData();
        visual.sourceEntityId = 2;
        visual.parentSourceEntityId = 1;
        visual.transform = new games.pixscape.runtime.gameobject.GameObjectAsset.TransformData();
        visual.transform.scaleX = visual.transform.scaleY = 1f;
        visual.assetRef = new games.pixscape.runtime.gameobject.GameObjectAsset.AssetRefData();
        visual.assetRef.assetId = last.id();
        model.entities.add(visual);
        new games.pixscape.runtime.gameobject.GameObjectAssetLoader().save(file, model);
        closed.gameObjectIds.add("gameobjects/guard.gameobject");
        closed.spriteAssetIds.remove(Integer.valueOf(last.id()));
        ProjectConfig.ProjectIO.saveProject(cfg, project);
        var firstMarker = root.child("atlases/scene1.repack-required");
        byte[] markerBefore = firstMarker.readBytes();
        byte[] withModel = project.readBytes();
        confirmImageDeletion(first, last, "guard.gameobject");
        assertArrayEquals(markerBefore, firstMarker.readBytes());
        assertArrayEquals(withModel, project.readBytes());
        assertFalse(marker.exists());
        var failure = assertThrows(IllegalStateException.class, () -> scene.deleteProjectAssets(selected));
        assertTrue(failure.getMessage(), failure.getMessage().contains("guard.gameobject"));
        assertArrayEquals(original, root.child(first.sourceRelPath()).readBytes());
        assertArrayEquals(other, root.child(last.sourceRelPath()).readBytes());
        assertArrayEquals(catalog, root.child("assets.json").readBytes());
        assertTrue(ProjectConfig.ProjectIO.loadProject(project).getSceneMeta("Stored")
                .runtimeAvailability.gameObjectIds.contains("gameobjects/guard.gameobject"));
        closed.gameObjectIds.clear();
        closed.spriteAssetIds.add(last.id());
        ProjectConfig.ProjectIO.saveProject(cfg, project);
        confirmImageDeletion(first, last, null);
        var reopened = ProjectConfig.ProjectIO.loadProject(project);
        assertFalse(reopened.getCurrentSceneMeta().runtimeAvailability.spriteAssetIds.contains(first.id()));
        assertFalse(reopened.getSceneMeta("Stored").runtimeAvailability.spriteAssetIds.contains(last.id()));
        assertFalse(root.child(first.sourceRelPath()).exists());
        assertFalse(root.child(last.sourceRelPath()).exists());
        assertTrue(AtlasStudioService.isRepackRequired(root, "scene2"));
        assertFalse(AtlasStudioService.isRepackRequired(root, "scene3"));

        var animation = scene.createEmptyTileAnimation("conflict");
        cfg.getSceneMeta("Stored").runtimeAvailability.tiledAnimationIds.add(animation);
        ProjectConfig.ProjectIO.saveProject(cfg, project);
        var definitions = root.child(games.pixscape.runtime.helper.RuntimeFs.FILE_TILE_ANIMATIONS_JSON);
        var before = definitions.readBytes();
        marker.writeString("foreign", false);
        assertThrows(IllegalStateException.class, () -> scene.deleteTileAnimation(animation));
        assertNotNull(scene.findTileAnimationProjectDef(animation));
        assertArrayEquals(before, definitions.readBytes());
        assertTrue(ProjectConfig.ProjectIO.loadProject(project).getSceneMeta("Stored").runtimeAvailability.tiledAnimationIds.contains(animation));
        assertEquals("foreign", marker.readString());
        assertTrue(marker.delete());
        scene.deleteTileAnimation(animation);
        assertNull(scene.findTileAnimationProjectDef(animation));
        assertFalse(ProjectConfig.ProjectIO.loadProject(project).getSceneMeta("Stored").runtimeAvailability.tiledAnimationIds.contains(animation));

        var assets = scene.getAssetMetaDatabase();
        var set = assets.registerIfAbsent(AssetType.TILESET, StudioFs.PREFIX_TILES + "unused", null, AssetMeta.AssetScope.USER);
        var tile = (TileAssetMeta) assets.registerIfAbsent(AssetType.TILE, StudioFs.PREFIX_TILES + "unused/tile",
                StudioFs.DIR_ORIG_TILES + "/unused/tile.png", AssetMeta.AssetScope.USER);
        tile.tilesetId = set.id();
        var image = root.child(tile.sourceRelPath());
        png(image, Color.GREEN);
        assets.save(root.child("assets.json"));
        cfg.getSceneMeta("Stored").runtimeAvailability.tiledTileAssetIds.add(tile.id());
        ProjectConfig.ProjectIO.saveProject(cfg, project);
        marker.writeString("foreign", false);
        assertThrows(IllegalStateException.class, () -> scene.deleteTilesetDirectory("unused"));
        assertTrue(image.exists());
        assertNotNull(assets.findById(tile.id()));
        assertNotNull(AssetMetaDatabase.load(root.child("assets.json")).findById(set.id()));
        assertTrue(ProjectConfig.ProjectIO.loadProject(project).getSceneMeta("Stored").runtimeAvailability.tiledTileAssetIds.contains(tile.id()));
        assertEquals("foreign", marker.readString());
        assertTrue(marker.delete());
        int unusedAnimation = scene.createEmptyTileAnimation("unused without a tab");
        cfg.getSceneMeta("Stored").runtimeAvailability.tiledAnimationIds.add(unusedAnimation);
        ProjectConfig.ProjectIO.saveProject(cfg, project);
        var manager = app.getEditorDocumentManager();
        manager.closeNow(manager.activeDocument().key());
        assertNull(app.getMostRecentSceneEditorContext());
        scene.deleteTileAnimation(unusedAnimation);
        assertFalse(ProjectConfig.ProjectIO.loadProject(project).getSceneMeta("Stored")
                .runtimeAvailability.tiledAnimationIds.contains(unusedAnimation));
        assertEquals(0, TileAnimationsIO.load(definitions).animations.size);
        scene.deleteTilesetDirectory("unused");
        assertFalse(image.exists());
        assertFalse(ProjectConfig.ProjectIO.loadProject(project).getSceneMeta("Stored").runtimeAvailability.tiledTileAssetIds.contains(tile.id()));
        assertFalse(AtlasStudioService.isRepackRequired(root, "scene3"));
    }

    private static void assertPixel(WorldAtlasPacker.Plan plan, WorldAtlasPacker.Key key, int argb) throws Exception {
        var slot = plan.regions().get(key).slot();
        var image = javax.imageio.ImageIO.read(plan.pages().get(slot.page()).toFile());
        assertEquals(argb, image.getRGB(slot.x(), slot.y()));
    }

    void verifyReopenedNormal(FileHandle file) throws Exception {
        var scene = app.getSceneService();
        var service = app.getCanvas().getAtlasService();
        var db = scene.getAssetMetaDatabase();
        var tile = (TileAssetMeta) db.findByLogicalPath("tile");
        var root = file.parent();
        png(root.child(tile.normalSourceRelPath), Color.GREEN);
        service.inputService().invalidate(root, "scene1", java.util.Set.of(java.nio.file.Path.of(tile.normalSourceRelPath)));

        scene.tryOpenProject(file, "normal").ifPresent(error -> { throw new AssertionError(error.cause()); });
        var inputs = service.inputService();
        assertNotNull(service.resolveNormal(tile.id(), "scene1"));
        assertNull(inputs.capture(root, "scene1").accepted());
        assertTrue(AtlasStudioService.isRepackRequired(root, "scene1"));
        scene.saveProjectAndCurrentScene();
        var legacy = root.child("atlases/input/scene1");
        assertEquals("third party", legacy.child("foreign.txt").readString());
        assertEquals("stale", legacy.child(imageName(db, "image")).readString());
        assertFalse(root.child("export").child(games.pixscape.studio.configuration.RuntimeExport.RUNTIME_DIR_NAME)
                .child("atlases/input").exists());
        assertFalse(AtlasStudioService.isRepackRequired(root, "scene1"));
        assertFalse(root.child("atlases/scene1.normals.atlas").exists());
        assertPixel(inputs.publishedPlan(root, "scene1"), new WorldAtlasPacker.Key(
                games.pixscape.runtime.service.NormalMapAtlas.PREFIX + tile.id(), -1), 0xff00ff00);
    }

    private int createTileAnimation(AssetMetaDatabase db) {
        var scene = app.getSceneService();
        int animation = scene.createEmptyTileAnimation("Two tiles");
        scene.addTileToTileAnimation(animation, db.findByLogicalPath("tile").id());
        scene.addTileToTileAnimation(animation, db.findByLogicalPath("tile-frame").id());
        scene.updateTileAnimationFrameDuration(animation, 0, 100);
        scene.updateTileAnimationFrameDuration(animation, 1, 100);
        return animation;
    }

    public FileHandle prepareProjectOpeningFixture() throws Exception {
        Fixture fixture = initialize(2);
        var canvas = app.getCanvas();
        var db = fixture.db();
        var scene = app.getSceneService();
        var cfg = ProjectConfig.getInstance();
        cfg.getCurrentSceneMeta().useNormalMaps = true;
        int layer = canvas.getLayerService().getLayerEntity(0);
        var ops = canvas.getEditorOps();
        ops.createStandaloneSprite(imageName(db, "page-1"), -10000, -10000);
        ops.createStandaloneSprite(imageName(db, "image"), -90, -50);
        ops.createAnimationSprite("walk", 90, -50);
        ops.createParticleEffect("spark.p", -90, 60);
        int animation = createTileAnimation(db);
        int map = ops.addTiledMap(layer, 2, 2, TiledProjection.ORTHO, 32, 32, 2);
        var component = canvas.getEcsWorld().getMapper(TiledLayerComponent.class).get(map);
        var brush = new games.pixscape.studio.service.tiled.TiledBrushSession(map);
        brush.apply(component, 0, 0, db.findByLogicalPath("tile").id());
        brush.apply(component, 1, 1, animation);
        var history = canvas.getHistoryManager();
        history.execute(new games.pixscape.studio.history.commands.TiledBrushCommand(canvas.getEcsWorld(), scene,
                history.historyIds(), history.historyIds().ensureForEntity(map), brush.toPlan(),
                new games.pixscape.studio.service.tiled.TiledSpatialMutationPlanner()));
        frame(canvas);
        publish(fixture.executor(), canvas.getAtlasService());
        frame(canvas);
        assertDomain(canvas, FrameRenderQueue.SOURCE_TILED, true);
        SceneService.saveScene(canvas.getEcsWorld(), fixture.root().child("scenes/scene1.json"), false);
        FileHandle file = fixture.root().child("project.json");
        ProjectConfig.ProjectIO.saveProject(cfg, file);
        protectedBundle = null;
        scene.unloadProjectToEmptyEditor();
        // A pre-existing obsolete directory on this disposable copy must be completely inert.
        var legacy = fixture.root().child("atlases/input/scene1");
        legacy.child("foreign.txt").writeString("third party", false);
        legacy.child(imageName(db, "image")).writeString("stale", false);
        fixture.root().child("export").mkdirs();
        return file;
    }

    public void verifyOpenedScenePixels() throws Exception {
        var canvas = app.getCanvas();
        var db = app.getSceneService().getAssetMetaDatabase();
        frame(canvas);
        int image = entitiesForAsset(canvas, db.findByLogicalPath("image").id()).first();
        int animation = entitiesForAsset(canvas, db.findByLogicalPath("walk").id()).first();
        assertPacked(canvas, image);
        assertPacked(canvas, animation);
        assertTrue("First opened scene contains red image pixels", (pixel(canvas, image) >>> 24) > 100);
        int animatedPixel = pixel(canvas, animation);
        assertTrue("First opened scene contains green/cyan animation pixels", ((animatedPixel >>> 16) & 255) > 100);
        assertDomain(canvas, FrameRenderQueue.SOURCE_TILED, true);
        assertDomain(canvas, FrameRenderQueue.SOURCE_VFX, true);
        var camera = (OrthographicCamera) field(WorldCanvas.class, "camera").get(canvas);
        FrameRenderQueue submitted = queue(canvas);
        for (int i = 0; i < submitted.size; i++) {
            if (submitted.sourceDomain[i] == FrameRenderQueue.SOURCE_VFX) {
                int rgba = readPixel(camera.project(new Vector3(
                        (submitted.x1[i] + submitted.x3[i]) * .5f,
                        (submitted.y1[i] + submitted.y3[i]) * .5f, 0)));
                assertTrue("Particle pixels are visible after opening", (rgba >>> 24) > 100
                        && (rgba >>> 24) > ((rgba >>> 8) & 255) + 32);
                break;
            }
        }
        var normal = canvas.getAtlasService().resolveNormal(db.findByLogicalPath("tile").id(), "scene1");
        assertNotNull("Normal map is available before first rendering", normal);
        assertTrue(Gdx.gl.glIsTexture(TextureRegistry.getByHandle(normal.textureHandle).getTextureObjectHandle()));
        var cfg = ProjectConfig.getInstance();
        checkFilter(TextureRegistry.getByHandle(normal.textureHandle), cfg.sceneAtlasMinFilter, cfg.sceneAtlasMagFilter);
        checkFilter(bundle(canvas).textureArray, cfg.sceneAtlasMinFilter, cfg.sceneAtlasMagFilter);
        var normalTarget = new com.badlogic.gdx.graphics.glutils.FrameBuffer(Pixmap.Format.RGBA8888, 4, 4, false);
        var normalBatch = new com.badlogic.gdx.graphics.g2d.SpriteBatch();
        try {
            normalTarget.begin();
            normalBatch.setProjectionMatrix(new com.badlogic.gdx.math.Matrix4().setToOrtho2D(0, 0, 4, 4));
            normalBatch.begin();
            float u = normal.u0 + .5f * (normal.ux + normal.uy);
            float v = normal.v0 + .5f * (normal.vx + normal.vy);
            normalBatch.draw(TextureRegistry.getByHandle(normal.textureHandle), 0, 0, 4, 4, u, v, u, v);
            normalBatch.end();
            int rgba = readPixel(new Vector3(1, 1, 0));
            assertEquals("Uploaded normal X", 127, rgba >>> 24, 1);
            assertEquals("Uploaded normal Y", 127, (rgba >>> 16) & 255, 1);
            assertEquals("Uploaded normal Z", 255, (rgba >>> 8) & 255);
        } finally {
            normalTarget.end();
            normalBatch.dispose();
            normalTarget.dispose();
        }
        var entities = canvas.getEcsWorld().getAspectSubscriptionManager()
                .get(com.artemis.Aspect.all(TiledLayerComponent.class)).getEntities();
        assertTilePlayback(canvas, canvas.getEcsWorld().getMapper(TiledLayerComponent.class).get(entities.get(0)), true);
        long count = rebuilds(canvas);
        for (int i = 0; i < 5; i++) {
            frame(canvas);
            assertEquals("No redundant GPU rebuild after opening", count, rebuilds(canvas));
        }
    }

    private record Fixture(FileHandle root, AssetMetaDatabase db, ControlledAtlasExecutor executor) {
    }

    private Fixture initialize(int pages) throws Exception {
        FileHandle root = new FileHandle(Files.createTempDirectory("studio-forward-drop-").toFile());
        System.setProperty("user.home", root.path());
        ProjectConfig cfg = new ProjectConfig();
        cfg.projectDirectoryPath = root.path();
        cfg.projectFileName = "test.pixscape";
        cfg.projectTitle = "DnD regression fixture";
        cfg.exportRootPathDir = root.child("export").path();
        ProjectConfig.setInstance(cfg);
        AssetMetaDatabase db = assets(root);
        for (int page = 1; page < pages; page++) {
            var asset = db.registerIfAbsent(AssetType.IMAGE, "page-" + page, null, AssetMeta.AssetScope.USER);
            String path = "orig/images/page-" + page + "__a" + asset.id() + ".png";
            db.updateSourceRelPath(asset.id(), path);
            png(root.child(path), new Color(page / 12f, .25f, .5f, 1), 2040);
        }
        db.save(root.child("assets.json"));
        app = new StudioApplicationAdapter();
        app.create();
        // Studio startup may replace the singleton while restoring its empty workspace.
        ProjectConfig.setInstance(cfg);
        field(SceneService.class, "assetMetaDatabase").set(app.getSceneService(), db);
        field(SceneService.class, "tileAnimationsMetaDatabase").set(app.getSceneService(), new TileAnimationsMetaDatabase());
        cfg.createSceneMeta("Preview");
        var meta = cfg.getCurrentSceneMeta();
        meta.lightingEnabled = true;
        meta.forwardLighting = true;
        meta.ambientMulR = .6f;
        meta.ambientMulG = .7f;
        meta.ambientMulB = .8f;
        String tag = cfg.canonicalSceneTagCurrent();
        WorldCanvas canvas = app.getCanvas();
        var context = canvas.createSceneContext(tag, meta);
        canvas.attach(context);
        app.getEditorDocumentManager().openScene(tag, "Preview", context);
        int index = canvas.getLayerService().addLayerTop("Background");
        int layer = canvas.getLayerService().getLayerEntity(index);
        canvas.getSelectionService().setActivelayerId(layer);
        canvas.refreshProjectBoundServices();
        canvas.getGpuSnapshotManager().syncIfDirty(tag);
        var atlas = canvas.getAtlasService();
        var executor = ControlledAtlasExecutor.install(atlas, clock);
        return new Fixture(root, db, executor);
    }

    private void checkAtlasStatus(WorldAtlasPacker.Plan plan) {
        var bar = app.getBottomBar();
        bar.act(0);
        com.kotcrab.vis.ui.widget.VisTable status = bar.findActor("worldAtlasStatus");
        assertTrue(status.isVisible());
        bar.validate();
        for (int i = 0; i < 3; i++) bar.act(0);
        assertFalse("Stable status must not invalidate the bar", bar.needsLayout());
        var pages = (com.kotcrab.vis.ui.widget.VisLabel) status.getChildren().get(0);
        var rate = (com.kotcrab.vis.ui.widget.VisLabel) status.getChildren().get(1);
        if (plan == null) {
            assertEquals("Atlas: -", pages.getText().toString());
            assertEquals("", rate.getText().toString());
        } else {
            int count = plan.pages().size();
            String text = pages.getText().toString();
            assertTrue(text, text.equals("Atlas: " + count + (count == 1 ? " page •" : " pages •"))
                    || text.equals("Atlas " + count + "p"));
            assertEquals(String.format("%.2f%%", plan.occupancy() * 100), rate.getText().toString());
        }
    }

    public void documentSwitch(String route, boolean save, boolean earlyReturn) throws Exception {
        var fixture = initialize(1);
        var canvas = app.getCanvas();
        var atlas = canvas.getAtlasService();
        var manager = app.getEditorDocumentManager();
        var scene = manager.activeDocument();
        var owner = canvas.getAttachedSceneContext();
        var db = fixture.db();
        int blue = canvas.getEditorOps().createStandaloneSprite(imageName(db, "background"), -90, -50);
        int purple = canvas.getEditorOps().createStandaloneSprite(imageName(db, "later"), 0, -50);
        frame(canvas);
        checkAtlasStatus(null);
        publish(fixture.executor(), atlas);
        frame(canvas);
        int bluePixel = pixel(canvas, blue);
        int purplePixel = pixel(canvas, purple);
        assertTrue("Blue background is visible", (bluePixel >>> 8 & 255) > 100);
        assertTrue("Magenta background is visible", (purplePixel >>> 24) > 100);
        assertPacked(canvas, blue);
        assertPacked(canvas, purple);
        var firstBundle = bundle(canvas);
        var firstPlan = atlas.inputService().installedPlan(fixture.root(), owner.sceneIdentity());
        assertNotNull(firstPlan);
        checkAtlasStatus(firstPlan);
        games.pixscape.studio.document.OpenEditorDocument second = null;
        int secondSprite = -1;
        int secondPixel = 0;
        if (route.equals("SCENE")) {
            protectedBundle = null;
            var cfg = ProjectConfig.getInstance();
            cfg.createSceneMeta("Second");
            var secondContext = canvas.createSceneContext(cfg.canonicalSceneTagCurrent(), cfg.getCurrentSceneMeta());
            second = manager.openScene(secondContext.sceneIdentity(), "Second", secondContext);
            checkAtlasStatus(null);
            int index = canvas.getLayerService().addLayerTop("Other background");
            canvas.getSelectionService().setActivelayerId(canvas.getLayerService().getLayerEntity(index));
            canvas.refreshProjectBoundServices();
            secondSprite = canvas.getEditorOps().createStandaloneSprite(imageName(db, "spark"), -90, -50);
            frame(canvas);
            publish(fixture.executor(), atlas);
            frame(canvas);
            secondPixel = pixel(canvas, secondSprite);
            assertTrue("Second scene has yellow pixels", (secondPixel >>> 24) > 100 && (secondPixel >>> 16 & 255) > 100);
            protectedBundle = null;
            manager.activate(scene.key());
            frame(canvas);
            var catalog = fixture.root().child("assets.json");
            var before = catalog.readBytes();
            var used = db.findByLogicalPath("spark");
            var unused = db.findByLogicalPath("benchmark");
            var history = secondContext.historyManager();
            var revision = history.getMutationRevision();
            var head = history.undoHead();
            assertNotNull(head);
            byte[] original = fixture.root().child(used.sourceRelPath()).readBytes();
            byte[] other = fixture.root().child(unused.sourceRelPath()).readBytes();
            confirmImageDeletion(unused, used, "Second");
            assertSame(head, history.undoHead());
            assertEquals(revision, history.getMutationRevision());
            assertTrue(history.isDirty());
            assertTrue(secondContext.world().getEntityManager().isActive(secondSprite));
            assertArrayEquals(original, fixture.root().child(used.sourceRelPath()).readBytes());
            assertArrayEquals(other, fixture.root().child(unused.sourceRelPath()).readBytes());
            var failure = assertThrows(IllegalStateException.class, () -> app.getSceneService()
                    .deleteProjectAssets(Array.with(unused.id(), used.id())));
            assertTrue(failure.getMessage(), failure.getMessage().contains("Second"));
            assertArrayEquals(before, catalog.readBytes());
            assertNotNull(AssetMetaDatabase.load(catalog).findById(used.id()));
            assertTrue(fixture.root().child(used.sourceRelPath()).exists());
            assertTrue(fixture.root().child(unused.sourceRelPath()).exists());
        }
        int foreground = canvas.getLayerService().addLayerTop("Foreground");
        canvas.getSelectionService().setActivelayerId(canvas.getLayerService().getLayerEntity(foreground));
        int red = canvas.getEditorOps().createStandaloneSprite(imageName(db, "image"), 90, -50);
        frame(canvas);
        int redPixel = pixel(canvas, red);
        assertTrue("Standalone foreground is visible", (redPixel >>> 24) > 100);
        assertPending(canvas, red);
        clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
        frame(canvas);
        assertTrue(atlas.isPackInProgress());
        checkAtlasStatus(firstPlan);
        SceneService.saveScene(owner.world(), fixture.root().child("scenes").child(owner.sceneMeta().file), false);
        long generation = atlas.currentPackGeneration();
        protectedBundle = null;
        games.pixscape.studio.document.GameObjectEditorDocument objectDocument = null;
        int objectSprite = -1;
        int objectHandle = 0;
        int objectPixel = 0;
        for (String document : route.split("-")) {
            if (document.equals("GO")) {
                objectDocument = openObject(fixture.root());
                objectSprite = canvas.getEditorOps().createStandaloneSpriteInGameObject(
                        objectDocument.rootEntityId(), imageName(db, "background"), "Object sprite");
                frame(canvas);
                objectHandle = texture(canvas, objectSprite);
                objectPixel = pixel(canvas, objectSprite);
                assertTrue("Game Object owns a visible blue standalone sprite", (objectPixel >>> 8 & 255) > 100);
            } else if (document.equals("SCENE")) {
                manager.activate(second.key());
            } else {
                new games.pixscape.studio.service.hud.HudScreenAssetAuthoringService().create(fixture.root(), "Screen");
                assertNotNull(app.openHudScreen("hud/Screen"));
            }
        }
        var foreign = manager.activeDocument();
        var foreignBundle = bundle(canvas);
        if (second != null) {
            assertNotSame(firstBundle, foreignBundle);
            ProjectConfig.getInstance().sceneAtlasMagFilter = AtlasFilter.Nearest;
            canvas.applySceneFilter(ProjectConfig.getInstance().sceneFilters());
            checkFilter(firstBundle.textureArray, AtlasFilter.Linear, AtlasFilter.Nearest);
            checkFilter(foreignBundle.textureArray, AtlasFilter.Linear, AtlasFilter.Nearest);
            assertEquals(generation, atlas.currentPackGeneration());
        }
        if (earlyReturn) {
            manager.activate(scene.key());
        }
        while (fixture.executor().queued() > 0) {
            fixture.executor().runNext();
        }
        // Exercise the real application render loop while the world canvas is suspended for HUD.
        if (manager.activeDocument() instanceof games.pixscape.studio.document.HudScreenEditorDocument) {
            app.render();
        } else {
            canvas.act(.1f);
        }
        assertNotNull("Publication must complete while another document is active", atlas.lastPackCompletion());
        assertEquals(generation, atlas.lastPackCompletion().generation());
        assertNull(atlas.lastPackCompletion().failure());
        if (!earlyReturn) {
            assertSame("Foreign document GPU binding is preserved", foreignBundle, bundle(canvas));
        }
        if (objectDocument != null) {
            assertEquals("Foreign publication never rewrites Game Object materials", objectHandle,
                    objectDocument.context().world().getMapper(games.pixscape.runtime.component.RenderMaterialComponent.class)
                            .get(objectSprite).textureHandle);
            assertTrue(Gdx.gl.glIsTexture(TextureRegistry.getByHandle(objectHandle).getTextureObjectHandle()));
        }
        if (second != null) {
            checkAtlasStatus(atlas.inputService().installedPlan(fixture.root(), second.key().domainId()));
            assertSame("Inactive publication cannot replace the visible scene bundle", foreignBundle, bundle(canvas));
            frame(canvas);
            assertEquals("Visible scene pixels remain unchanged", secondPixel, pixel(canvas, secondSprite));
        }
        if (save && !earlyReturn) {
            boolean[] saved = {false};
            app.saveActiveDocumentWithProgress(() -> saved[0] = true, failure -> { throw new AssertionError(failure); });
            assertTrue("Save routes to the active document", saved[0]);
        }
        manager.activate(scene.key());
        frame(canvas);
        if (second != null) {
            checkFilter(bundle(canvas).textureArray, AtlasFilter.Linear, AtlasFilter.Nearest);
        }
        assertEquals("Blue background pixels on FIRST return frame", bluePixel, pixel(canvas, blue));
        assertEquals("Magenta background pixels on FIRST return frame", purplePixel, pixel(canvas, purple));
        assertEquals("Foreground pixels on FIRST return frame", redPixel, pixel(canvas, red));
        for (int entity : new int[]{blue, purple, red}) {
            assertTrue(owner.world().getEntityManager().isActive(entity));
            assertTrue("Live GL texture on first return frame: " + entity, Gdx.gl.glIsTexture(TextureRegistry.getByHandle(texture(canvas, entity)).getTextureObjectHandle()));
            assertPacked(canvas, entity);
        }
        var current = atlas.inputService().installedPlan(fixture.root(), owner.sceneIdentity());
        assertNotSame(firstPlan, current);
        checkAtlasStatus(current);
        assertEquals("Return must not request another pack", generation, atlas.currentPackGeneration());
        for (int i = 0; i < 3; i++) {
            frame(canvas);
            assertEquals(bluePixel, pixel(canvas, blue));
            assertEquals(purplePixel, pixel(canvas, purple));
        }
        long stableRebuilds = rebuilds(canvas);
        int stableRevision = owner.appliedAtlasPublicationRevision();
        long stableRebinds = owner.atlasSynchronizationCount();
        var stableBundle = bundle(canvas);
        var snapshotCount = canvas.getGpuSnapshotManager().getClass().getDeclaredMethod("activeSnapshotCount");
        snapshotCount.setAccessible(true);
        int stableSnapshots = (int) snapshotCount.invoke(canvas.getGpuSnapshotManager());
        for (int i = 0; i < 40; i++) {
            manager.activate(foreign.key());
            if (canvas.getAttachedSceneContext() != null) {
                frame(canvas);
            }
            manager.activate(scene.key());
            frame(canvas);
            assertSame(stableBundle, bundle(canvas));
            assertEquals(bluePixel, pixel(canvas, blue));
            assertEquals(purplePixel, pixel(canvas, purple));
            assertEquals(stableRevision, owner.appliedAtlasPublicationRevision());
        }
        assertEquals("No GPU snapshot accumulation", stableSnapshots, snapshotCount.invoke(canvas.getGpuSnapshotManager()));
        var deferredCount = canvas.getGpuSnapshotManager().getClass().getDeclaredMethod("deferredDisposalCount");
        deferredCount.setAccessible(true);
        assertEquals(0, deferredCount.invoke(canvas.getGpuSnapshotManager()));
        assertEquals("Tab changes do not rebind", stableRebinds, owner.atlasSynchronizationCount());
        assertEquals("Tab changes do not rebuild GPU resources", stableRebuilds, rebuilds(canvas));
        assertEquals("Tab changes do not pack", generation, atlas.currentPackGeneration());
        if (route.equals("HUD") && java.io.File.separatorChar == '\\') {
            assertEquals(SceneService.PreviewAction.SAVE, app.getSceneService().previewDecision().action());
            previewWithLockedHudImage(fixture, red);
        }
    }

    private void previewWithLockedHudImage(Fixture fixture, int sprite) throws Exception {
        var scene = app.getSceneService();
        var canvas = app.getCanvas();
        var root = fixture.root();
        app.bindHudRuntimeProject(root);
        saveForPreview(canvas, fixture.executor());
        var runtime = root.child("export").child(RuntimeExport.RUNTIME_DIR_NAME);
        var graph = runtime.child("scenes/scene1.json");
        var previous = graph.readString();
        var asset = fixture.db().findByLogicalPath("spark");
        var source = root.child(asset.sourceRelPath());
        games.pixscape.studio.service.runtimeavailability.SceneHudRuntimeExportTest.saveRegionScreen(root, source);
        long generation = canvas.getAtlasService().currentPackGeneration();
        canvas.getEditorOps().applyTransform(IntArray.with(sprite), 45678f, null, null, null, null, null, null, null, null);
        frame(canvas);
        assertEquals(SceneService.PreviewAction.SAVE, scene.previewDecision().action());
        var errors = new java.util.ArrayList<Throwable>();
        try (var lock = java.nio.channels.FileChannel.open(source.file().toPath(),
                java.nio.file.StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ)) {
            runSave(canvas, fixture.executor(), (done, fail) ->
                    scene.saveProjectAndCurrentSceneWithProgress(app.getUiStage(), () -> fail("Must not launch"), error -> {
                        errors.add(error);
                        done.run();
                    }));
            assertTrue(lock.isOpen());
        }
        assertEquals(1, errors.size());
        var failure = errors.getFirst();
        games.pixscape.studio.ui.main.PreviewLaunchSupportTest.checkSaveFailure(failure, true);
        assertTrue(failure.getCause().getMessage().contains(source.name()));
        assertTrue(failure.getCause().getCause() instanceof java.io.IOException);
        assertEquals(previous, graph.readString());
        assertFalse(runtime.child("hud/meter.json").exists());
        var history = canvas.getHistoryManager();
        var saved = root.child("scenes/scene1.json").readString();
        assertTrue(saved.contains("45678"));
        assertEquals(history.getCursor(), history.getSavedCursor());
        history.undo();
        assertTrue(history.isDirty());
        assertTrue(scene.requiresSaveBeforeLeavingCurrentScene());
        assertEquals(saved, root.child("scenes/scene1.json").readString());
        history.redo();
        assertFalse(history.isDirty());
        assertEquals(SceneService.PreviewAction.EXPORT, scene.previewDecision().action());
        preview(fixture, true, false);
        assertTrue(graph.readString().contains("45678"));
        assertTrue(runtime.child("hud/meter.json").exists());
        assertEquals(generation, canvas.getAtlasService().currentPackGeneration());
    }

    public void publicationLifecycle(String scenario) throws Exception {
        var fixture = initialize(1);
        var canvas = app.getCanvas();
        var atlas = canvas.getAtlasService();
        var manager = app.getEditorDocumentManager();
        var owner = canvas.getAttachedSceneContext();
        var scene = manager.activeDocument();
        String tag = owner.sceneIdentity();
        int sprite = canvas.getEditorOps().createStandaloneSprite(imageName(fixture.db(), "background"), -90, -50);
        frame(canvas);
        publish(fixture.executor(), atlas);
        frame(canvas);
        int expectedPixel = pixel(canvas, sprite);
        var oldAtlas = atlas.getAtlas(tag);
        // The Game Object tab unbinds the scene. Keep the actual inactive snapshot for inspection.
        var oldBundle = bundle(canvas);
        int oldRevision = atlas.publicationRevision(tag);
        long oldRebinds = owner.atlasSynchronizationCount();
        protectedBundle = null;
        atlas.requestAsyncPack(tag);
        clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
        canvas.act(.1f);
        openObject(fixture.root());
        if (scenario.equals("successive")) {
            // Supersede a scheduled worker, publish two generations while the owner is suspended.
            atlas.requestAsyncPack(tag);
            publish(fixture.executor(), atlas);
            protectedBundle = null;
            int replacedHandle = atlas.getAtlas(tag).getTextures().first().getTextureObjectHandle();
            assertTrue(atlas.inputService().include(fixture.root(), tag,
                    java.util.Set.of(fixture.db().findByLogicalPath("image").sourceRelPath()), fixture.db()));
            atlas.requestAsyncPack(tag);
            publish(fixture.executor(), atlas);
            protectedBundle = null;
            assertFalse("Replaced pages are released", Gdx.gl.glIsTexture(replacedHandle));
            assertEquals("Inactive owner is not rebound", oldRebinds, owner.atlasSynchronizationCount());
            manager.activate(scene.key());
            assertEquals("Only latest publication is applied", oldRebinds + 1, owner.atlasSynchronizationCount());
            assertEquals(atlas.publicationRevision(tag), owner.appliedAtlasPublicationRevision());
            frame(canvas);
            assertEquals(expectedPixel, pixel(canvas, sprite));
            assertPacked(canvas, sprite);
        } else {
            long before = rebuilds(canvas);
            var previousConfig = ProjectConfig.getInstance();
            if (scenario.equals("project")) {
                var replacement = new ProjectConfig();
                replacement.projectDirectoryPath = previousConfig.projectDirectoryPath;
                replacement.projectFileName = previousConfig.projectFileName;
                replacement.createSceneMeta("Preview");
                assertEquals(tag, replacement.canonicalSceneTagCurrent());
                replacement.sceneAtlasMinFilter = AtlasFilter.Nearest;
                ProjectConfig.setInstance(replacement);
                canvas.applySceneFilter(replacement.sceneFilters());
            } else {
                manager.closeNow(scene.key());
                assertTrue(owner.isDisposed());
                app.getBottomBar().act(0);
                assertFalse(app.getBottomBar().findActor("worldAtlasStatus").isVisible());
                var reopened = canvas.createSceneContext(tag, previousConfig.getCurrentSceneMeta());
                manager.openScene(tag, "Reopened", reopened);
                assertNotSame(owner, reopened);
            }
            while (fixture.executor().queued() > 0) {
                fixture.executor().runNext();
            }
            atlas.applyIfPackReady();
            assertNotNull("Stale owner is explicitly rejected", atlas.lastPackCompletion().failure());
            assertSame("Late result does not replace project resources", oldAtlas, atlas.getAtlas(tag));
            if (scenario.equals("project")) {
                checkFilter(oldBundle.textureArray, AtlasFilter.Nearest, AtlasFilter.Linear);
                checkFilter(oldAtlas.getTextures().first(), AtlasFilter.Nearest, AtlasFilter.Linear);
            }
            assertEquals(oldRevision, atlas.publicationRevision(tag));
            assertEquals(before, rebuilds(canvas));
            assertFalse(atlas.hasAsyncPackQueuedOrRunningFor(tag));
            assertFalse("Prepared files are discarded", fixture.root().child("atlases/.tmp/" + tag + "-gen" + atlas.currentPackGeneration()).exists());
            ProjectConfig.setInstance(previousConfig);
        }
    }

    private games.pixscape.studio.document.GameObjectEditorDocument openObject(FileHandle root) {
        var asset = new games.pixscape.runtime.gameobject.GameObjectAsset();
        asset.rootSourceEntityId = 1;
        var data = new games.pixscape.runtime.gameobject.GameObjectAsset.GameObjectEntityData();
        data.sourceEntityId = 1;
        data.transform = new games.pixscape.runtime.gameobject.GameObjectAsset.TransformData();
        data.transform.scaleX = data.transform.scaleY = 1;
        data.entityIndex = new games.pixscape.runtime.gameobject.GameObjectAsset.EntityIndexData();
        data.meta = new games.pixscape.runtime.gameobject.GameObjectAsset.MetaData();
        data.meta.kind = "GAME_OBJECT";
        data.gameObject = new games.pixscape.runtime.gameobject.GameObjectAsset.GameObjectData();
        asset.entities.add(data);
        var file = root.child("object.gameobject");
        new games.pixscape.runtime.gameobject.GameObjectAssetLoader().save(file, asset);
        var document = app.openGameObject(file.path());
        assertNotNull(document);
        return document;
    }

    private void undoSavePreviewRedo(WorldCanvas canvas, ControlledAtlasExecutor executor,
                                    FileHandle root, AssetMetaDatabase db, String tag) throws Exception {
        var history = canvas.getHistoryManager();
        var scene = app.getSceneService();
        int assetId = db.findByLogicalPath("history-walk").id();
        String frameName = "history-walk__a" + assetId + "_0.png";
        int created = canvas.getEditorOps().createAnimationSprite("history-walk", 100, -80);
        frame(canvas);
        long historyId = history.historyIds().historyIdOfEntity(created);
        assertTrue(historyId > 0);
        assertPending(canvas, created);
        // First pass cancels an unpublished drop; the second removes a published animation.
        for (int cycle = 0; cycle < 2; cycle++) {
            history.undo();
            frame(canvas);
            assertEquals(0, entitiesForAsset(canvas, assetId).size);
            saveForPreview(canvas, executor);
            assertTrue("Save preserves the redo stack", history.canRedo());
            assertFalse(root.child("atlases/input/" + tag + "/" + frameName).exists());
            assertNull(canvas.getAtlasService().resolveBinding(assetId, tag));
            assertExportedAnimation(root, assetId, false);
            assertEquals(SceneService.PreviewAction.LAUNCH, scene.previewDecision().action());
            var oldBundle = bundle(canvas);
            long oldRebuilds = rebuilds(canvas);
            history.redo();
            frame(canvas);
            int restored = history.historyIds().entityOfHistoryId(historyId);
            assertTrue(restored >= 0);
            assertEquals(1, entitiesForAsset(canvas, assetId).size);
            assertPending(canvas, restored);
            var transform = canvas.getEcsWorld().getMapper(TransformComponent.class).get(restored);
            assertEquals(100, transform.x, .001f);
            assertEquals(-80, transform.y, .001f);
            assertSame("Redo renders immediately using the saved GPU snapshot", oldBundle, bundle(canvas));
            assertEquals(oldRebuilds, rebuilds(canvas));
            assertEquals(SceneService.PreviewAction.SAVE, scene.previewDecision().action());
            saveForPreview(canvas, executor);
            assertPacked(canvas, restored);
            assertFalse(root.child("atlases/input").exists());
            assertExportedAnimation(root, assetId, true);
            assertEquals(SceneService.PreviewAction.LAUNCH, scene.previewDecision().action());
        }
    }

    private static void assertExportedAnimation(FileHandle root, int assetId, boolean expected) {
        var definitions = new com.badlogic.gdx.utils.JsonReader()
                .parse(root.child("export/pixscape-project/animations.json")).get("animations");
        boolean found = false;
        for (var definition : definitions) {
            found |= definition.getInt("assetId") == assetId;
        }
        assertEquals("Preview metadata follows the saved scene's animation membership", expected, found);
    }

    void readdBeforePublication() throws Exception {
        var fixture = initialize(1);
        var db = fixture.db();
        var canvas = app.getCanvas();
        var atlas = canvas.getAtlasService();
        var ops = canvas.getEditorOps();
        var executor = fixture.executor();
        var scene = app.getSceneService();
        var history = canvas.getHistoryManager();
        var context = canvas.getAttachedSceneContext();
        String tag = context.sceneIdentity();
        int a = ops.createStandaloneSprite(imageName(db, "image"), -80, 0);
        int witness = ops.createStandaloneSprite(imageName(db, "background"), 0, 0);
        frame(canvas);
        publish(executor, atlas);
        long revision = atlas.publicationRevision(tag);
        history.execute(new games.pixscape.studio.history.commands.ReplaceSpriteTextureCommand(
                context.world(), history.historyIds(), a, db.findByLogicalPath("spark").id(),
                canvas.getAssetVisualResolver(), scene::getAssetMeta, entity -> {
                    canvas.getGpuSnapshotManager().markDirty(tag, "sprite-texture-replacement");
                    scene.refreshSceneTextureAtlas(context.world(), context.sceneMeta(), tag);
                }));
        protectedBundle = null; // The inspector deliberately invalidates the snapshot on replacement.
        frame(canvas);
        protect(canvas);
        clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
        atlas.updateAsyncPack();
        ControlledAtlasExecutor.join(executor.startNext(), 120000);
        var red = WorldAtlasPacker.colorKey(imageName(db, "image"));
        assertFalse(atlas.inputService().capture(fixture.root(), tag).sources().stream()
                .anyMatch(source -> source.key().equals(red)));
        int again = ops.createStandaloneSprite(imageName(db, "image"), 80, 0);
        atlas.applyIfPackReady();
        assertEquals("B alone must not publish after A returns", revision, atlas.publicationRevision(tag));
        assertTrue(AtlasStudioService.isRepackRequired(fixture.root(), tag));
        frame(canvas);
        assertPending(canvas, a);
        long generation = atlas.currentPackGeneration();
        clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
        atlas.updateAsyncPack();
        ControlledAtlasExecutor.join(executor.startNext(), 120000);
        int compatible = ops.createStandaloneSprite(imageName(db, "background"), 160, 0);
        assertEquals("Compatible drops share the queued pack", generation, atlas.currentPackGeneration());
        assertTrue("A is visible before publication", (pixel(canvas, again) >>> 24) > 100);
        publish(executor, atlas);
        frame(canvas);
        assertEquals(revision + 1, atlas.publicationRevision(tag));
        var plan = atlas.inputService().publishedPlan(fixture.root(), tag);
        assertPixel(plan, red, 0xffff0000);
        assertPixel(plan, WorldAtlasPacker.colorKey(imageName(db, "spark")), 0xffffff00);
        assertPixel(plan, WorldAtlasPacker.colorKey(imageName(db, "background")), 0xff0000ff);
        assertPacked(canvas, again);
        assertPacked(canvas, a);
        assertPacked(canvas, witness);
        assertPacked(canvas, compatible);
    }

    void brushPreparation() throws Exception {
        var fixture = initialize(1);
        var canvas = app.getCanvas();
        var atlas = canvas.getAtlasService();
        var history = canvas.getHistoryManager();
        int layer = canvas.getLayerService().getLayerEntity(0);
        int map = canvas.getEditorOps().addTiledMap(layer, 2, 2, TiledProjection.ORTHO, 32, 32, 2);
        var tiled = canvas.getEcsWorld().getMapper(TiledLayerComponent.class).get(map);
        var controller = (games.pixscape.studio.service.tiled.TiledMutationController)
                field(WorldCanvas.class, "tiledMutationController").get(canvas);
        int tile = fixture.db().findByLogicalPath("tile").id();
        int second = fixture.db().findByLogicalPath("tile-frame").id();
        canvas.getEditorOps().createGameObject(50, 80);
        history.undo();
        canvas.getAttachedSceneContext().markSaved();
        int revision = tiled.data.contentRevision();
        int cursor = history.getCursor();
        long mutations = history.getMutationRevision();
        long generation = atlas.currentPackGeneration();
        long publication = atlas.publicationRevision("scene1");
        assertTrue(history.canRedo());
        var marker = fixture.root().child("atlases/scene1.repack-required");
        marker.writeString("occupied", false);
        Runnable stage = () -> {
            controller.beginStroke(map);
            controller.updateStroke(tiled, 0, 0, tile, (byte) 0);
            controller.updateStroke(tiled, 0, 1, tile, (byte) 0);
            controller.updateStroke(tiled, 1, 1, second, (byte) 0);
        };
        stage.run();
        var refused = controller.commitStroke();
        assertEquals(games.pixscape.studio.service.tiled.TiledMutationController.Status.REJECTED, refused.status());
        assertTrue(refused.rejection().detail(), refused.rejection().detail().contains("WORLD marker"));
        assertEquals(0, tiled.data.getTile(0, 1));
        assertEquals(0, tiled.data.getTile(0, 0));
        assertEquals(0, tiled.data.getTile(1, 1));
        assertEquals(revision, tiled.data.contentRevision());
        assertEquals(cursor, history.getCursor());
        assertEquals(mutations, history.getMutationRevision());
        assertFalse(canvas.getAttachedSceneContext().isDirty());
        assertTrue(history.canRedo());
        assertEquals(generation, atlas.currentPackGeneration());
        assertEquals(publication, atlas.publicationRevision("scene1"));
        assertEquals("occupied", marker.readString());
        assertTrue(marker.delete());
        stage.run();
        assertEquals(games.pixscape.studio.service.tiled.TiledMutationController.Status.ACCEPTED,
                controller.commitStroke().status());
        assertTrue(history.isDirty());
        assertEquals(revision + 1, tiled.data.contentRevision());
        assertEquals(cursor + 1, history.getCursor());
        assertFalse(history.canRedo());
        assertEquals(tile, tiled.data.getTile(0, 0));
        assertEquals(second, tiled.data.getTile(0, 1));
        assertEquals(second, tiled.data.getTile(1, 1));
        var original = fixture.root().child(fixture.db().findById(second).sourceRelPath());
        var bytes = original.readBytes();
        assertTrue(original.delete());
        publish(fixture.executor(), atlas, false);
        assertNotNull(atlas.lastPackCompletion().failure());
        assertEquals(publication, atlas.publicationRevision("scene1"));
        original.writeBytes(bytes, false);
        history.undo();
        assertEquals(0, tiled.data.getTile(0, 0));
        assertEquals(0, tiled.data.getTile(1, 1));
        history.redo();
        assertEquals(tile, tiled.data.getTile(0, 0));
        assertEquals(second, tiled.data.getTile(0, 1));
        assertEquals(second, tiled.data.getTile(1, 1));
    }

    private void saveTabAndReopen(Fixture fixture) throws Exception {
        var scene = app.getSceneService();
        var docs = app.getEditorDocumentManager();
        var document = (games.pixscape.studio.document.SceneEditorDocument) docs.activeDocument();
        runSave(app.getCanvas(), fixture.executor(), (done, fail) ->
                scene.saveSceneDocumentWithProgress(document, () -> {
                    assertTrue(docs.closeNow(document.key()));
                    done.run();
                }, fail));
        scene.changeSceneNow("Preview");
        assertFalse(scene.requiresSaveBeforeLeavingCurrentScene());
    }

    private void preview(Fixture fixture, boolean refresh, boolean html) throws Exception {
        var cfg = ProjectConfig.getInstance();
        cfg.previewTarget = html ? games.pixscape.studio.ui.preview.PreviewTarget.HTML
                : games.pixscape.studio.ui.preview.PreviewTarget.DESKTOP;
        var launches = new java.util.ArrayList<com.badlogic.gdx.utils.JsonValue>();
        runSave(app.getCanvas(), fixture.executor(), (done, fail) ->
                app.getSceneService().preparePreviewWithProgress(app.getUiStage(), project -> {
                    launches.add(project);
                    done.run();
                }, fail));
        assertEquals(1, launches.size());
        assertEquals("Only immediate handoffs reuse JSON", refresh, launches.getFirst() == null);
        games.pixscape.studio.ui.preview.HtmlPreviewPipelineTest.checkHandoff(cfg, launches.getFirst(), html);
    }

    private Throwable refusedPreview(Fixture fixture) throws Exception {
        var errors = new java.util.ArrayList<Throwable>();
        runSave(app.getCanvas(), fixture.executor(), (done, fail) ->
                app.getSceneService().preparePreviewWithProgress(app.getUiStage(), project -> fail("Unexpected launch"), error -> {
                    errors.add(error);
                    done.run();
                }));
        assertEquals(1, errors.size());
        return errors.getFirst();
    }

    private void ambientPreview(Fixture fixture) throws Exception {
        var canvas = app.getCanvas();
        var scene = app.getSceneService();
        var cfg = ProjectConfig.getInstance();
        var context = canvas.getAttachedSceneContext();
        var meta = context.sceneMeta();
        var inspector = new games.pixscape.studio.ui.property.SceneProperties(context.world(),
                context.historyManager(), canvas.getPhysicsService(), canvas.getSelectionService(),
                canvas.getLayerService(), context.physicsSelectionReconciler(),
                canvas::disposeBox2dAfterPhysicsPurge, scene::markCurrentSceneSaveRequired);
        inspector.bindLighting(meta, enabled -> {});
        var slider = (com.badlogic.gdx.scenes.scene2d.ui.Slider)
                field(inspector.getClass(), "ambientIntensitySlider").get(inspector);
        var runtime = fixture.root().child("export").child(RuntimeExport.RUNTIME_DIR_NAME);
        var graph = fixture.root().child("scenes/scene1.json");
        var before = graph.readBytes();
        assertAmbient(runtime, .8125f, .875f, .9375f);
        long generation = canvas.getAtlasService().currentPackGeneration();
        assertTrue(slider.setValue(.75f));
        assertEquals(.75f, meta.ambientIntensity, .00001f);
        assertTrue(scene.requiresSaveBeforeLeavingCurrentScene());
        saveTabAndReopen(fixture);
        assertArrayEquals(before, graph.readBytes());
        assertEquals(.75f, ProjectConfig.ProjectIO.loadProject(scene.getStudioProjectFile())
                .getCurrentSceneMeta().ambientIntensity, .00001f);
        assertAmbient(runtime, .8125f, .875f, .9375f);
        preview(fixture, true, false);
        assertAmbient(runtime, .4375f, .625f, .8125f);
        preview(fixture, false, true);
        assertAmbient(runtime, .4375f, .625f, .8125f);

        int entity = entitiesForAsset(canvas, fixture.db().findByLogicalPath("background").id()).first();
        canvas.getEditorOps().applyTransform(IntArray.with(entity), 321f, null, null, null, null, null, null, null, null);
        frame(canvas);
        saveTabAndReopen(fixture);
        var pose = runtime.child("scenes/scene1.json");
        assertFalse(pose.readString().contains("321"));
        preview(fixture, true, true);
        assertTrue(pose.readString().contains("321"));
        cfg.sceneAtlasMagFilter = cfg.sceneAtlasMagFilter == AtlasFilter.Linear ? AtlasFilter.Nearest : AtlasFilter.Linear;
        preview(fixture, false, false);
        assertEquals(cfg.sceneAtlasMagFilter,
                games.pixscape.runtime.loading.RuntimeProjectIO.loadProject(runtime).sceneAtlasMagFilter);
        assertEquals(generation, canvas.getAtlasService().currentPackGeneration());
    }


    private static void assertAmbient(FileHandle runtime, float red, float green, float blue) {
        var meta = games.pixscape.runtime.loading.RuntimeProjectIO.loadProject(runtime).scenes.get("Preview");
        assertTrue(meta.lightingEnabled);
        assertArrayEquals(new float[]{red, green, blue},
                new float[]{meta.ambientMulR, meta.ambientMulG, meta.ambientMulB}, .00001f);
    }


    private void previewRepairsTileAnimations(Fixture fixture) throws Exception {
        var scene = app.getSceneService();
        var root = fixture.root();
        var runtime = root.child("export").child(RuntimeExport.RUNTIME_DIR_NAME);
        int id = createTileAnimation(fixture.db());
        assertTrue(scene.addRuntimeAvailableTiledAnimation(id));
        saveForPreview(app.getCanvas(), fixture.executor());
        assertFalse(scene.requiresSaveBeforeLeavingCurrentScene());
        var source = root.child("tiled-animations.json");
        var authored = source.readBytes();
        var delivery = runtime.child("tiled-animations.json");
        assertEquals(id, TileAnimationsIO.load(delivery).animations.first().id);
        preview(fixture, false, false);

        String valid = delivery.readString();
        delivery.writeString(valid.replaceFirst("\"1\"", "\"99\""), false);
        assertEquals("99", new com.badlogic.gdx.utils.JsonReader().parse(delivery).getString("version"));
        assertThrows(IllegalArgumentException.class, () -> TileAnimationsIO.load(delivery));
        assertEquals(id, TileAnimationsIO.load(source).animations.first().id);
        assertFalse(scene.requiresSaveBeforeLeavingCurrentScene());
        preview(fixture, true, true);
        assertEquals(valid, delivery.readString());
        assertArrayEquals(authored, source.readBytes());
        preview(fixture, false, false);
        source.writeString(valid.replaceFirst("\"1\"", "\"99\""), false);
        var unsupported = source.readBytes();
        try {
            var failure = assertThrows(java.util.concurrent.CancellationException.class, scene::previewDecision);
            assertTrue(failure.getMessage(), failure.getMessage().contains("tiled-animations.json"));
            assertTrue(failure.getMessage(), failure.getMessage().contains("99"));
            assertArrayEquals(unsupported, source.readBytes());
            assertEquals(valid, delivery.readString());
        } finally {
            source.writeBytes(authored, false);
        }
        preview(fixture, false, false);
    }

    void reimportFullCollection() throws Exception {
        var fixture = initialize(1);
        var root = fixture.root();
        var scene = app.getSceneService();
        var canvas = app.getCanvas();
        var atlas = canvas.getAtlasService();
        var inputs = atlas.inputService();
        var source = root.child("external/Ground");
        var a = source.child("a.png");
        var b = source.child("b.png");
        solidTile(a, Color.RED);
        solidTile(b, Color.GREEN);
        var imported = scene.applyTilesetImportPlan(scene.prepareTilesetDirectoryImport(source, null, -1));
        int set = imported.tilesetAssetId();
        int id = imported.localTileAssetIds().get(0);
        int witness = imported.localTileAssetIds().get(1);
        var first = WorldAtlasPacker.tileColorKey(java.nio.file.Path.of(fixture.db().findById(id).sourceRelPath()), id);
        var second = WorldAtlasPacker.tileColorKey(java.nio.file.Path.of(fixture.db().findById(witness).sourceRelPath()), witness);
        assertTrue(scene.addRuntimeAvailableTiledTile(id));
        assertTrue(scene.addRuntimeAvailableTiledTile(witness));
        saveForPreview(canvas, fixture.executor());
        var file = scene.getStudioProjectFile();
        String tag = "scene1";
        boolean reused = false;
        int encoded = -1;
        for (boolean change : new boolean[]{false, true}) {
            scene.tryOpenProject(file, "collection").ifPresent(error -> { throw new AssertionError(error.cause()); });
            var cold = inputs.capture(root, tag).accepted();
            assertNotNull(cold);
            var regions = cold.plan().regions();
            assertNull(regions.get(second).pixels().identity());
            assertNotEquals(regions.get(first).slot().page(), regions.get(second).slot().page());
            var installed = atlas.getAtlas(tag);
            if (change) {
                var time = Files.getLastModifiedTime(a.file().toPath());
                long size = a.length();
                solidTile(a, Color.BLUE);
                Files.setLastModifiedTime(a.file().toPath(), time);
                assertEquals(size, a.length());
                assertEquals(time, Files.getLastModifiedTime(a.file().toPath()));
            }
            var plan = scene.prepareTilesetDirectoryImport(source, null, set);
            assertEquals(2, plan.matches().size());
            scene.applyTilesetImportPlan(plan);
            var after = inputs.capture(root, tag).accepted();
            System.out.printf("Collection changed=%b reused=%b atlas=%b reads=%d encoded=%d%n",
                    change, after == cold, installed == atlas.getAtlas(tag), after.reads(), after.encoded());
            regions.forEach((key, region) -> assertEquals(region.slot(), after.plan().regions().get(key).slot()));
            assertPixel(after.plan(), first, change ? 0xff0000ff : 0xffff0000);
            assertPixel(after.plan(), second, 0xff00ff00);
            if (change) {
                encoded = after.encoded();
            } else {
                reused = after == cold && installed == atlas.getAtlas(tag);
            }
        }
        assertEquals(1, encoded);
        assertTrue("An identical collection must keep the accepted plan and GL atlas", reused);
        var warm = inputs.capture(root, tag).accepted();
        scene.applyTilesetImportPlan(scene.prepareTilesetDirectoryImport(source, null, set));
        assertSame(warm, inputs.capture(root, tag).accepted());
        solidTile(a, Color.RED);
        scene.applyTilesetImportPlan(scene.prepareTilesetDirectoryImport(source, null, set));
        var red = inputs.capture(root, tag).accepted();
        assertEquals(1, red.encoded());
        assertPixel(red.plan(), first, 0xffff0000);
        assertFalse(AtlasStudioService.isRepackRequired(root, tag));
        assertPixel(red.plan(), second, 0xff00ff00);
        checkReimportOwners(fixture, set, id, witness, first, second);
    }

    private void checkReimportOwners(Fixture fixture, int set, int id, int witness, WorldAtlasPacker.Key first,
                                     WorldAtlasPacker.Key second) throws Exception {
        var scene = app.getSceneService();
        var atlas = app.getCanvas().getAtlasService();
        var inputs = atlas.inputService();
        var root = fixture.root();
        var source = root.child("external/Ground");
        var a = source.child("a.png");
        var b = source.child("b.png");
        var original = root.child(scene.getAssetMetaDatabase().findById(id).sourceRelPath());
        var previous = original.readBytes();
        var review = scene.prepareTilesetDirectoryImport(source, null, set);
        assertTrue(b.delete());
        assertThrows(IllegalArgumentException.class, () -> scene.applyTilesetImportPlan(review));
        solidTile(b, Color.GREEN);
        png(a, Color.BLUE);
        assertThrows(IllegalArgumentException.class, () -> scene.applyTilesetImportPlan(review));
        assertArrayEquals(previous, original.readBytes());
        solidTile(a, Color.BLUE);

        // A closed owner has no in-memory plan. Its durable descriptor must still protect it.
        scene.createNewScene("Neighbor");
        assertTrue(scene.addRuntimeAvailableTiledTile(witness));
        saveForPreview(app.getCanvas(), fixture.executor());
        var file = scene.getStudioProjectFile();
        scene.tryOpenProject(file, "neighbor").ifPresent(error -> { throw new AssertionError(error.cause()); });
        assertNull(inputs.capture(root, "scene1").accepted());
        var independent = inputs.capture(root, "scene2").accepted();
        assertNotNull(independent);
        var installed = atlas.getAtlas("scene2");
        var marker = root.child("atlases/scene1.repack-required");
        marker.writeString("foreign", false);
        var plan = scene.prepareTilesetDirectoryImport(source, null, set);
        var catalog = root.child("assets.json").readBytes();
        var rejected = assertThrows(IllegalArgumentException.class, () -> scene.applyTilesetImportPlan(plan));
        assertTrue(rejected.getMessage(), rejected.getMessage().contains("marker"));
        assertArrayEquals(previous, original.readBytes());
        assertArrayEquals(catalog, root.child("assets.json").readBytes());
        assertEquals("foreign", marker.readString());
        assertTrue(marker.delete());
        scene.applyTilesetImportPlan(plan);
        assertTrue(AtlasStudioService.isRepackRequired(root, "scene1"));
        assertFalse(AtlasStudioService.isRepackRequired(root, "scene2"));
        assertSame(independent, inputs.capture(root, "scene2").accepted());
        assertSame(installed, atlas.getAtlas("scene2"));
        assertPixel(independent.plan(), second, 0xff00ff00);
        scene.changeSceneNow("Preview");
        saveForPreview(app.getCanvas(), fixture.executor());
        assertFalse(AtlasStudioService.isRepackRequired(root, "scene1"));
        assertPixel(inputs.publishedPlan(root, "scene1"), first, 0xff0000ff);

        // Reject catalog publication after both page sets have been installed.
        var sceneOne = inputs.capture(root, "scene1").accepted();
        var sceneTwo = inputs.capture(root, "scene2").accepted();
        var oldPath = java.nio.file.Path.of(scene.getAssetMetaDatabase().findById(id).sourceRelPath());
        var newPath = java.nio.file.Path.of(scene.getAssetMetaDatabase().findById(witness).sourceRelPath());
        var green = root.child(newPath.toString()).readBytes();
        var assets = root.child("assets.json");
        var saved = assets.readBytes();
        inputs.invalidate(root, "scene1", Set.of(oldPath));
        solidTile(b, Color.MAGENTA);
        var both = scene.prepareTilesetDirectoryImport(source, null, set);
        try (var lock = java.nio.channels.FileChannel.open(assets.file().toPath(),
                java.nio.file.StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
            var failure = assertThrows(IllegalArgumentException.class, () -> scene.applyTilesetImportPlan(both));
            assertTrue(failure.getMessage(), failure.getMessage().contains("assets.json"));
        }
        assertArrayEquals(green, root.child(newPath.toString()).readBytes());
        assertArrayEquals(saved, assets.readBytes());
        assertSame(sceneOne, inputs.capture(root, "scene1").accepted());
        assertSame(sceneTwo, inputs.capture(root, "scene2").accepted());
        assertTrue(inputs.capture(root, "scene1").changed().containsAll(Set.of(oldPath, newPath)));
        for (String tag : java.util.List.of("scene1", "scene2")) {
            assertTrue(AtlasStudioService.isRepackRequired(root, tag));
            assertNull(inputs.publishedPlan(root, tag));
            assertPixel(inputs.installedPlan(root, tag), second, 0xff00ff00);
        }
        scene.applyTilesetImportPlan(both);
        for (String tag : java.util.List.of("scene1", "scene2")) {
            assertFalse(AtlasStudioService.isRepackRequired(root, tag));
            assertTrue(inputs.capture(root, tag).changed().isEmpty());
            assertPixel(inputs.publishedPlan(root, tag), second, 0xffff00ff);
        }
        assertPixel(inputs.publishedPlan(root, "scene1"), first, 0xff0000ff);
    }

    private static void solidTile(FileHandle file, Color color) {
        file.parent().mkdirs();
        var pixels = new Pixmap(1100, 1100, Pixmap.Format.RGBA8888);
        try {
            pixels.setColor(color);
            pixels.fill();
            PixmapIO.writePNG(file, pixels, 0, false);
        } finally {
            pixels.dispose();
        }
    }

    void previewAfterPixelChange(boolean reopen, boolean bestEffort) throws Exception {
        var fixture = initialize(1);
        var root = fixture.root();
        var output = root.child("export");
        output.mkdirs();
        var runtime = output.child(RuntimeExport.RUNTIME_DIR_NAME);
        var scene = app.getSceneService();
        var canvas = app.getCanvas();
        var source = root.child("external/Ground");
        png(source.child("a.png"), Color.RED);
        var imported = scene.applyTilesetImportPlan(scene.prepareTilesetDirectoryImport(source, null, -1));
        int tile = imported.localTileAssetIds().get(0);
        var key = WorldAtlasPacker.tileColorKey(java.nio.file.Path.of(fixture.db().findById(tile).sourceRelPath()), tile);
        int layer = canvas.getLayerService().getLayerEntity(0);
        int map = canvas.getEditorOps().addTiledMap(layer, 2, 2, TiledProjection.ORTHO, 32, 32, 2);
        var history = canvas.getHistoryManager();
        var brush = new TiledBrushSession(map);
        brush.apply(canvas.getEcsWorld().getMapper(TiledLayerComponent.class).get(map), 0, 0, tile);
        history.execute(new TiledBrushCommand(canvas.getEcsWorld(), scene, history.historyIds(),
                history.historyIds().ensureForEntity(map), brush.toPlan(), new TiledSpatialMutationPlanner()));
        frame(canvas);
        saveForPreview(canvas, fixture.executor());
        var project = scene.getStudioProjectFile();
        try (var noSecondDelivery = protectAuthor(runtime.child("project.json"))) {
            preview(fixture, false, false);
        }
        var descriptor = runtime.child("atlases/scene1.atlas");
        var graph = runtime.child("scenes/scene1.json");
        var previous = graph.readBytes();
        var author = root.child("scenes/scene1.json").readBytes();
        assertEquals(0xffff0000, deliveredPixel(descriptor, key));
        protectedBundle = null;
        png(source.child("a.png"), Color.BLUE);
        var result = scene.applyTilesetImportPlan(scene.prepareTilesetDirectoryImport(source, null, imported.tilesetAssetId()));
        int reimported = result.localTileAssetIds().get(0);
        assertEquals(tile, reimported);
        frame(canvas);
        var plan = canvas.getAtlasService().inputService().publishedPlan(root, "scene1");
        assertNotNull(plan);
        assertPixel(plan, key, 0xff0000ff);
        assertFalse(AtlasStudioService.isRepackRequired(root, "scene1"));
        assertEquals(0xffff0000, deliveredPixel(descriptor, key));
        assertTrue(scene.requiresSaveBeforeLeavingCurrentScene());
        var errors = new java.util.ArrayList<Throwable>();
        int cursor = history.getCursor();
        var target = runtime.child("project.json");
        try (var lock = java.nio.channels.FileChannel.open(target.file().toPath(),
                java.nio.file.StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
            if (bestEffort) {
                scene.saveProjectAndCurrentScene();
            } else {
                runSave(canvas, fixture.executor(), (done, fail) ->
                        scene.saveProjectAndCurrentSceneWithProgress(app.getUiStage(), () -> fail("Unexpected launch"), error -> {
                            errors.add(error);
                            done.run();
                        }));
                assertEquals(1, errors.size());
                games.pixscape.studio.ui.main.PreviewLaunchSupportTest.checkReplacementFailure(errors.getFirst());
            }
            assertTrue(lock.isOpen());
        }
        assertFalse(scene.requiresSaveBeforeLeavingCurrentScene());
        assertEquals(cursor, history.getSavedCursor());
        assertArrayEquals(author, root.child("scenes/scene1.json").readBytes());
        assertArrayEquals(previous, graph.readBytes());
        assertEquals(0xffff0000, deliveredPixel(descriptor, key));
        if (reopen) {
            var previousConfig = ProjectConfig.getInstance();
            scene.tryOpenProject(project, "reopen").ifPresent(error -> { throw new AssertionError(error.cause()); });
            assertNotSame(previousConfig, ProjectConfig.getInstance());
            assertEquals(0xffff0000, deliveredPixel(descriptor, key));
            var animationFile = root.child("tiled-animations.json");
            String original = animationFile.readString();
            String future = original.replaceFirst("\"1\"", "\"99\"");
            assertNotEquals(original, future);
            animationFile.writeString(future, false);
            assertTrue(refusedPreview(fixture).getMessage().contains("99"));
            assertEquals(future, animationFile.readString());
            assertEquals(0xffff0000, deliveredPixel(descriptor, key));
            animationFile.writeString(original, false);
        }
        assertFalse(AtlasStudioService.isRepackRequired(root, "scene1"));
        assertFalse(scene.requiresSaveBeforeLeavingCurrentScene());
        var active = app.getEditorDocumentManager().activeDocument();
        var current = canvas.getHistoryManager();
        long revision = current.getMutationRevision();
        int saved = current.getSavedCursor();
        int position = current.getCursor();
        boolean redo = current.canRedo();
        long generation = canvas.getAtlasService().currentPackGeneration();
        assertEquals(SceneService.PreviewAction.EXPORT, scene.previewDecision().action());
        try (var configLock = protectAuthor(project);
             var sceneLock = protectAuthor(root.child("scenes/scene1.json"));
             var animationsLock = protectAuthor(root.child("tiled-animations.json"))) {
            preview(fixture, true, false);
            int received = deliveredPixel(descriptor, key);
            System.out.printf("Pixel handoff after refusal reopen=%b bestEffort=%b ARGB=%08x%n",
                    reopen, bestEffort, received);
            assertEquals("Stale V1 at Preview handoff", 0xff0000ff, received);
            try (var deliveryLock = protectAuthor(target)) {
                preview(fixture, false, true);
                assertEquals(0xff0000ff, deliveredPixel(descriptor, key));
            }
        }
        assertSame(active, app.getEditorDocumentManager().activeDocument());
        assertEquals(generation, canvas.getAtlasService().currentPackGeneration());
        assertEquals(revision, current.getMutationRevision());
        assertEquals(saved, current.getSavedCursor());
        assertEquals(position, current.getCursor());
        assertEquals(redo, current.canRedo());
        if (reopen) {
            // Recover a failed same-name pack after restart without acknowledging Studio's marker.
            png(root.child(scene.getAssetMetaDatabase().findById(tile).sourceRelPath()), Color.RED);
            canvas.getAtlasService().markRepackRequired(root, "scene1");
            scene.tryOpenProject(project, "recovery").ifPresent(error -> { throw new AssertionError(error.cause()); });
            assertEquals(0xff0000ff, deliveredPixel(descriptor, key));
            assertTrue(AtlasStudioService.isRepackRequired(root, "scene1"));
            assertEquals(SceneService.PreviewAction.EXPORT, scene.previewDecision().action());
            preview(fixture, true, false);
            assertEquals(0xffff0000, deliveredPixel(descriptor, key));
            preview(fixture, false, true);
            assertTrue(AtlasStudioService.isRepackRequired(root, "scene1"));
        } else if (!bestEffort) {
            checkPreviewDestinations(fixture);
        }
    }

    private void checkPreviewDestinations(Fixture fixture) throws Exception {
        var scene = app.getSceneService();
        var cfg = ProjectConfig.getInstance();
        var root = fixture.root();
        var first = root.child("export");
        var second = root.child("second");
        var target = second.child(RuntimeExport.RUNTIME_DIR_NAME);
        cfg.exportRootPathDir = second.path();
        var refusals = new java.util.ArrayList<Throwable>();
        runSave(app.getCanvas(), fixture.executor(), (done, fail) -> {
            scene.preparePreviewWithProgress(app.getUiStage(), project -> fail("Obsolete launch"), refused -> {
                refusals.add(refused);
                done.run();
            });
            cfg.exportRootPathDir = first.path();
        });
        assertTrue(refusals.getFirst() instanceof java.util.concurrent.CancellationException);
        assertFalse(target.exists());
        preview(fixture, true, false);
        cfg.exportRootPathDir = second.path();
        preview(fixture, true, true);
        assertTrue(target.child("project.json").exists());
        cfg.exportRootPathDir = first.path();
        preview(fixture, true, false);
        preview(fixture, false, false);

        var keep = target.child("scenes/keep.txt");
        keep.writeString("foreign", false);
        cfg.exportRootPathDir = second.path();
        assertTrue(refusedPreview(fixture) instanceof SceneService.DeliveryFailure);
        assertEquals("foreign", keep.readString());
        cfg.exportRootPathDir = first.path();
    }

    private static java.nio.channels.FileChannel protectAuthor(FileHandle file) throws Exception {
        return java.nio.channels.FileChannel.open(file.file().toPath(), java.nio.file.StandardOpenOption.READ,
                com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE);
    }

    private static int deliveredPixel(FileHandle file, WorldAtlasPacker.Key key) throws Exception {
        var atlas = new com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData(file, file.parent(), false);
        for (var region : atlas.getRegions()) {
            if (key.name().equals(region.name) && key.index() == region.index) {
                assertEquals(32, region.width);
                assertEquals(32, region.height);
                var image = javax.imageio.ImageIO.read(region.page.textureFile.file());
                return image.getRGB(region.left, region.top);
            }
        }
        throw new AssertionError("Missing region " + key);
    }

    private void previewWithLockedDelivery(Fixture fixture) throws Exception {
        var canvas = app.getCanvas();
        var scene = app.getSceneService();
        var root = fixture.root();
        int sprite = entitiesForAsset(canvas, fixture.db().findByLogicalPath("image").id()).first();
        var runtime = root.child("export").child(RuntimeExport.RUNTIME_DIR_NAME);
        var graph = runtime.child("scenes/scene1.json");
        var project = runtime.child("project.json");
        var v1 = graph.readString();
        var v1Project = project.readBytes();
        assertFalse(v1.contains("45678"));
        canvas.getEditorOps().applyTransform(IntArray.with(sprite), 45678f, null, null, null, null, null, null, null, null);
        frame(canvas);
        var history = canvas.getHistoryManager();
        int cursor = history.getCursor();
        long revision = history.getMutationRevision();
        assertTrue(history.isDirty());
        assertEquals(SceneService.PreviewAction.SAVE, scene.previewDecision().action());
        int saved = history.getSavedCursor();
        try (var lock = protectAuthor(scene.getStudioProjectFile())) {
            var authorFailure = refusedPreview(fixture);
            assertTrue(authorFailure instanceof com.badlogic.gdx.utils.GdxRuntimeException);
            assertTrue(authorFailure.getMessage().contains(scene.getStudioProjectFile().name()));
            assertTrue(history.isDirty());
            assertEquals(saved, history.getSavedCursor());
            assertEquals(v1, graph.readString());
        }

        Throwable failure;
        try (var lock = java.nio.channels.FileChannel.open(project.file().toPath(),
                java.nio.file.StandardOpenOption.READ, com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE)) {
            failure = refusedPreview(fixture);
            assertTrue(lock.isOpen());
        }
        assertTrue(root.child("scenes/scene1.json").readString().contains("45678"));
        assertEquals(v1, graph.readString());
        assertArrayEquals(v1Project, project.readBytes());
        assertEquals(revision, history.getMutationRevision());
        assertEquals(cursor, history.getCursor());
        assertTrue(history.canUndo());
        assertTrue(failure instanceof SceneService.DeliveryFailure);
        var publication = failure.getCause();
        assertTrue(publication instanceof IllegalStateException);
        assertTrue(publication.getCause() instanceof IllegalStateException);
        var io = (java.nio.file.FileSystemException) publication.getCause().getCause();
        assertEquals(runtime.file().toPath().toAbsolutePath(), java.nio.file.Path.of(io.getFile()).toAbsolutePath());
        games.pixscape.studio.ui.main.PreviewLaunchSupportTest.checkReplacementFailure(failure);
        assertEquals(cursor, history.getSavedCursor());
        assertFalse(scene.requiresSaveBeforeLeavingCurrentScene());
        history.undo();
        assertTrue(scene.requiresSaveBeforeLeavingCurrentScene());
        assertEquals(cursor, history.getSavedCursor());
        assertTrue(root.child("scenes/scene1.json").readString().contains("45678"));
        history.redo();
        assertFalse(scene.requiresSaveBeforeLeavingCurrentScene());
        canvas.getEditorOps().applyTransform(IntArray.with(sprite), 12f, null, null, null, null, null, null, null, null);
        history.undo();
        assertTrue(history.canRedo());
        assertFalse(scene.requiresSaveBeforeLeavingCurrentScene());
        revision = history.getMutationRevision();
        preview(fixture, true, false);
        assertTrue(history.canRedo());
        assertEquals(cursor, history.getCursor());
        assertEquals(cursor, history.getSavedCursor());
        assertTrue(graph.readString().contains("45678"));
        assertEquals(revision, history.getMutationRevision());
        preview(fixture, false, true);

        history.redo();
        assertTrue(scene.requiresSaveBeforeLeavingCurrentScene());
        preview(fixture, true, true);
        assertFalse(scene.requiresSaveBeforeLeavingCurrentScene());
        assertFalse(graph.readString().contains("45678"));
        preview(fixture, false, false);
    }

    void incrementalWorld() throws Exception {
        var fixture = initialize(3);
        var canvas = app.getCanvas();
        var atlas = canvas.getAtlasService();
        var inputs = atlas.inputService();
        var root = fixture.root();
        var db = fixture.db();
        var paths = new java.util.HashSet<String>();
        for (String name : new String[]{"image", "page-1"}) paths.add(db.findByLogicalPath(name).sourceRelPath());
        int sprite = canvas.getEditorOps().createStandaloneSprite(imageName(db, "image"), 0, 0);
        frame(canvas);
        assertPending(canvas, sprite);
        inputs.select(root, "scene1", paths, db);
        gpuStep(fixture, "initial", true);
        frame(canvas);
        assertPacked(canvas, sprite);
        int red = pixel(canvas, sprite);
        assertEquals(2, inputs.installedPlan(root, "scene1").pages().size());
        var original = bundle(canvas);
        var witness = checkGpu(fixture, "page-1", new Color(1 / 12f, .25f, .5f, 1));
        var small = checkGpu(fixture, "image", Color.RED);
        gpuStep(fixture, "same", true);
        frame(canvas);
        assertEquals(red, pixel(canvas, sprite));
        assertSame(original, bundle(canvas));
        paths.add(db.findByLogicalPath("benchmark").sourceRelPath());
        inputs.select(root, "scene1", paths, db);
        gpuStep(fixture, "alias", true);
        assertSame(original, bundle(canvas));
        assertSame(small, checkGpu(fixture, "benchmark", Color.RED));
        var path = db.findByLogicalPath("image").sourceRelPath();
        png(root.child(path), Color.GREEN);
        inputs.invalidate(root, "scene1", java.util.Set.of(java.nio.file.Path.of(path)));
        inputs.select(root, "scene1", paths, db);
        gpuStep(fixture, "one", true);
        var cfg = ProjectConfig.getInstance();
        checkFilter(bundle(canvas).textureArray, cfg.sceneAtlasMinFilter, cfg.sceneAtlasMagFilter);
        checkFilter(witness, cfg.sceneAtlasMinFilter, cfg.sceneAtlasMagFilter);
        checkFilter(checkGpu(fixture, "image", Color.GREEN), cfg.sceneAtlasMinFilter, cfg.sceneAtlasMagFilter);
        canvas.applySceneFilter(cfg.sceneFilters());
        frame(canvas);
        assertNotEquals(red, pixel(canvas, sprite));
        assertNotSame(original, bundle(canvas));
        assertNotSame(small, checkGpu(fixture, "image", Color.GREEN));
        checkGpu(fixture, "benchmark", Color.RED);
        assertSame(witness, checkGpu(fixture, "page-1", new Color(1 / 12f, .25f, .5f, 1)));
        paths.add(db.findByLogicalPath("page-2").sourceRelPath());
        inputs.select(root, "scene1", paths, db);
        gpuStep(fixture, "grow", true);
        frame(canvas);
        assertEquals(3, inputs.installedPlan(root, "scene1").pages().size());
        var grown = bundle(canvas);
        var visible = inputs.installedPlan(root, "scene1");
        int green = pixel(canvas, sprite);
        var installed = checkGpu(fixture, "image", Color.GREEN);
        var added = checkGpu(fixture, "page-2", new Color(2 / 12f, .25f, .5f, 1));
        var descriptorBefore = Files.readAllBytes(visible.descriptor());
        var pagesBefore = new java.util.HashMap<java.nio.file.Path, byte[]>();
        for (var page : visible.pages().values()) {
            pagesBefore.put(page, Files.readAllBytes(page));
        }
        png(root.child(path), Color.BLUE);
        inputs.invalidate(root, "scene1", java.util.Set.of(java.nio.file.Path.of(path)));
        inputs.select(root, "scene1", paths, db);
        // Fail after the real batch has seen the candidate, before the runtime can retire the old pages.
        var manager = canvas.getGpuSnapshotManager();
        var batch = field(manager.getClass(), "metricsBatch");
        var delegate = batch.get(manager);
        var type = games.pixscape.runtime.render.batch.MetricsBatch.class;
        var refusal = new IllegalStateException("Refuse candidate binding");
        batch.set(manager, java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> {
                    var value = method.invoke(delegate, args);
                    if (method.getName().equals("setTextureArrayBundle") && args[0] != grown) throw refusal;
                    return value;
                }));
        try {
            gpuStep(fixture, "refused", false);
            assertSame(refusal, atlas.lastPackCompletion().failure());
        } finally {
            batch.set(manager, delegate);
        }
        assertArrayEquals(descriptorBefore, Files.readAllBytes(visible.descriptor()));
        for (var page : pagesBefore.entrySet()) {
            assertArrayEquals(page.getValue(), Files.readAllBytes(page.getKey()));
        }
        assertTrue(AtlasStudioService.isRepackRequired(root, "scene1"));
        frame(canvas);
        assertSame(grown, bundle(canvas));
        assertSame(visible, inputs.installedPlan(root, "scene1"));
        assertEquals(green, pixel(canvas, sprite));
        assertSame(installed, checkGpu(fixture, "image", Color.GREEN));
        assertSame(witness, checkGpu(fixture, "page-1", new Color(1 / 12f, .25f, .5f, 1)));
        gpuStep(fixture, "afterGrow", true);
        frame(canvas);
        assertNotEquals(green, pixel(canvas, sprite));
        checkGpu(fixture, "image", Color.BLUE);
        assertSame(added, checkGpu(fixture, "page-2", new Color(2 / 12f, .25f, .5f, 1)));
        assertSame(witness, checkGpu(fixture, "page-1", new Color(1 / 12f, .25f, .5f, 1)));
        splitTiles(fixture, paths);
    }

    private void splitTiles(Fixture fixture, java.util.Set<String> paths) throws Exception {
        var canvas = app.getCanvas();
        var atlas = canvas.getAtlasService();
        var inputs = atlas.inputService();
        var root = fixture.root();
        var db = fixture.db();
        var tile = db.findByLogicalPath("tile").sourceRelPath();
        var other = db.findByLogicalPath("tile-frame").sourceRelPath();
        png(root.child(other), Color.ORANGE);
        paths.add(tile);
        paths.add(other);
        inputs.select(root, "scene1", paths, db);
        gpuStep(fixture, "tiles", true);
        frame(canvas);
        var before = inputs.installedPlan(root, "scene1");
        checkAtlasStatus(before);
        checkGpu(fixture, "tile-frame", Color.ORANGE);
        png(root.child(other), Color.PURPLE);
        inputs.invalidate(root, "scene1", java.util.Set.of(java.nio.file.Path.of(other)));
        inputs.select(root, "scene1", paths, db);
        var tags = java.util.Set.of("scene1");
        atlas.beginImport();
        try {
            atlas.repackImportedScenes(ProjectConfig.getInstance(), root, tags, () -> {
                atlas.load("scene1", root.child(StudioFs.DIR_ATLASES).child("scene1.atlas"));
                canvas.rebindImportedSceneResources(tags);
                assertSame(before, inputs.installedPlan(root, "scene1"));
                app.getBottomBar().act(0);
            }, ignored -> {});
        } finally {
            atlas.endImport();
        }
        frame(canvas);
        var split = inputs.installedPlan(root, "scene1");
        assertTrue(split.occupancy() > before.occupancy());
        checkGpu(fixture, "tile", Color.ORANGE);
        checkGpu(fixture, "tile-frame", Color.PURPLE);
        checkAtlasStatus(split);
    }

    private com.badlogic.gdx.graphics.Texture checkGpu(Fixture fixture, String logical, Color expected) {
        var canvas = app.getCanvas();
        var atlas = canvas.getAtlasService();
        var key = WorldAtlasPacker.colorKey(imageName(fixture.db(), logical));
        var slot = atlas.inputService().installedPlan(fixture.root(), "scene1").regions().get(key).slot();
        var region = atlas.getAtlas("scene1").findRegion(key.name(), key.index());
        assertEquals(slot.x(), region.getRegionX());
        assertEquals(slot.y(), region.getRegionY());
        var texture = region.getTexture();
        var active = bundle(canvas);
        int layer = active.normalLayer(TextureRegistry.findHandle(texture));
        var gl = Gdx.gl30;
        var saved = com.badlogic.gdx.utils.BufferUtils.newIntBuffer(1);
        gl.glGetIntegerv(GL30.GL_READ_FRAMEBUFFER_BINDING, saved);
        int fbo = gl.glGenFramebuffer();
        try {
            gl.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, fbo);
            for (int i = 0; i < 2; i++) {
                if (i == 0) gl.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL20.GL_COLOR_ATTACHMENT0,
                        GL20.GL_TEXTURE_2D, texture.getTextureObjectHandle(), 0);
                else gl.glFramebufferTextureLayer(GL30.GL_READ_FRAMEBUFFER, GL20.GL_COLOR_ATTACHMENT0,
                        active.textureArray.getTextureObjectHandle(), 0, layer);
                assertEquals(GL20.GL_FRAMEBUFFER_COMPLETE, gl.glCheckFramebufferStatus(GL30.GL_READ_FRAMEBUFFER));
                var bytes = com.badlogic.gdx.utils.BufferUtils.newByteBuffer(4);
                gl.glReadPixels(slot.x() + slot.width() / 2, slot.y() + slot.height() / 2,
                        1, 1, GL20.GL_RGBA, GL20.GL_UNSIGNED_BYTE, bytes);
                assertEquals(logical + (i == 0 ? " 2D" : " array"), Color.rgba8888(expected),
                        bytes.order(java.nio.ByteOrder.BIG_ENDIAN).getInt(0));
            }
        } finally {
            gl.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, saved.get(0));
            gl.glDeleteFramebuffer(fbo);
        }
        return texture;
    }

    private void gpuStep(Fixture fixture, String gesture, boolean success) throws Exception {
        var atlas = app.getCanvas().getAtlasService();
        var gl = Gdx.gl30;
        var ops = new java.util.ArrayList<String>();
        var monitor = (GL30) java.lang.reflect.Proxy.newProxyInstance(
                gl.getClass().getClassLoader(), new Class<?>[]{GL30.class},
                (proxy, method, args) -> {
                    var value = method.invoke(gl, args);
                    switch (method.getName()) {
                        case "glTexImage2D" -> ops.add("2D=" + args[3] + "/" + (args[8] != null));
                        case "glTexSubImage2D" -> ops.add("sub2D=" + args[4]);
                        case "glTexImage3D" -> ops.add("allocArray=" + args[5]);
                        case "glTexSubImage3D" -> ops.add("array=" + args[4]);
                        case "glCopyTexSubImage3D" -> ops.add("copy=" + args[4]);
                        case "glGenTexture" -> ops.add("new=" + value);
                    }
                    return value;
                });
        var prop = games.pixscape.studio.service.StartupDiagnostics.PROPERTY;
        var previous = System.setProperty(prop, "true");
        var counts = (java.util.Map<?, ?>) field(games.pixscape.studio.service.StartupDiagnostics.class, "COUNTS").get(null);
        long before = (Long) counts.get("atlas-page-decode") == null ? 0L : (Long) counts.get("atlas-page-decode");
        var oldGl = Gdx.gl;
        var old20 = Gdx.gl20;
        Gdx.gl = Gdx.gl20 = Gdx.gl30 = monitor;
        try {
            protectedBundle = null;
            atlas.requestAsyncPack("scene1");
            clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
            atlas.updateAsyncPack();
            while (fixture.executor().queued() > 0) ControlledAtlasExecutor.join(fixture.executor().startNext(), 120000);
            if (gesture.equals("one")) {
                // Settings have committed. The GL refresh has not run yet.
                var cfg = ProjectConfig.getInstance();
                cfg.sceneAtlasMinFilter = AtlasFilter.Nearest;
                cfg.sceneAtlasMagFilter = AtlasFilter.Linear;
            }
            atlas.applyIfPackReady();
            var failure = atlas.lastPackCompletion().failure();
            if (success && failure != null) throw new AssertionError(gesture, failure);
            if (!success) assertNotNull(failure);
            var result = atlas.inputService().capture(fixture.root(), "scene1").accepted();
            long decoded = (Long) counts.get("atlas-page-decode") - before;
            System.out.println("WORLD_OPS " + gesture + " decodes=" + decoded
                    + (success ? " original=" + result.reads() + " encoded=" + result.encoded() : "") + " calls=" + ops);
            if (!success) {
                for (String op : ops) if (op.startsWith("new="))
                    assertFalse("Abandoned " + op, gl.glIsTexture(Integer.parseInt(op.substring(4))));
            }
            if (!gesture.equals("initial")) {
                int changed = gesture.equals("same") || gesture.equals("alias") ? 0 : 1;
                assertEquals(gesture, changed, decoded);
                assertEquals(gesture, changed, ops.stream().filter(op -> op.startsWith("2D=")).count());
                assertEquals(gesture, changed, ops.stream().filter(op -> op.startsWith("array=")).count());
                assertEquals(gesture, changed * 2, ops.stream().filter(op -> op.startsWith("new=")).count());
            }
        } finally {
            Gdx.gl30 = gl;
            Gdx.gl20 = old20;
            Gdx.gl = oldGl;
            if (previous == null) System.clearProperty(prop); else System.setProperty(prop, previous);
        }
    }

    void previewAfterTabSave() throws Exception {
        var fixture = initialize(1);
        var canvas = app.getCanvas();
        var scene = app.getSceneService();
        var cfg = ProjectConfig.getInstance();
        var atlas = canvas.getAtlasService();
        var ops = canvas.getEditorOps();
        var root = fixture.root();
        root.child("export").mkdirs();
        ops.createStandaloneSprite(imageName(fixture.db(), "background"), -80, 0);
        frame(canvas);
        var meta = cfg.getCurrentSceneMeta();
        meta.ambientColorR = .25f;
        meta.ambientColorG = .5f;
        meta.ambientColorB = .75f;
        meta.ambientIntensity = .25f;
        saveForPreview(canvas, fixture.executor());
        assertEquals("Valid WORLD must not be encoded again", 0,
                games.pixscape.studio.service.TileObjectDependenciesTest.encodes(() -> {
                    try {
                        ambientPreview(fixture);
                    } catch (Exception failure) {
                        throw new AssertionError(failure);
                    }
                }));
        var runtime = root.child("export").child(RuntimeExport.RUNTIME_DIR_NAME);
        var graph = runtime.child("scenes/scene1.json");
        var descriptor = runtime.child("atlases/scene1.atlas");
        String v1 = graph.readString();
        String image = imageName(fixture.db(), "image");
        String region = WorldAtlasPacker.colorKey(image).name();
        assertFalse(descriptor.readString().contains(region));
        canvas.getEditorOps().createStandaloneSprite(image, 12345, 0);
        frame(canvas);
        saveTabAndReopen(fixture);
        assertTrue(root.child("scenes/scene1.json").readString().contains("12345"));
        assertEquals(v1, graph.readString());
        long generation = atlas.currentPackGeneration();
        var prepare = games.pixscape.studio.ui.preview.PreviewLauncher.class.getDeclaredMethod(
                "preparePreviewExport", ProjectConfig.class, FileHandle.class);
        prepare.setAccessible(true);
        var launches = new java.util.ArrayList<String>();
        Runnable launch = () -> {
            try {
                prepare.invoke(null, cfg, runtime);
                launches.add(graph.readString());
            } catch (ReflectiveOperationException error) {
                throw new AssertionError(error);
            }
        };
        var history = canvas.getHistoryManager();
        long revision = history.getMutationRevision();
        var project = scene.getStudioProjectFile();
        var blocked = project.sibling("." + project.name() + ".tmp").child("occupied");
        blocked.writeString("keep", false);
        var errors = new java.util.ArrayList<Throwable>();
        runSave(canvas, fixture.executor(), (done, fail) ->
                scene.saveProjectAndCurrentSceneWithProgress(app.getUiStage(), launch, error -> {
                    errors.add(error);
                    done.run();
                }));
        assertEquals(1, errors.size());
        games.pixscape.studio.ui.main.PreviewLaunchSupportTest.checkSaveFailure(errors.removeFirst(), false);
        assertTrue(launches.isEmpty());
        assertTrue(blocked.delete());
        assertTrue(blocked.parent().delete());
        // A delivery failure after the tab write must not start a player or replace V1.
        var catalog = root.child("assets.json");
        var saved = catalog.readBytes();
        catalog.writeString("{", false);
        try {
            assertEquals(SceneService.PreviewAction.EXPORT, scene.previewDecision().action());
            runSave(canvas, fixture.executor(), (done, fail) ->
                    scene.saveProjectAndCurrentSceneWithProgress(app.getUiStage(), launch, error -> {
                        errors.add(error);
                        done.run();
                    }));
            assertEquals(1, errors.size());
            games.pixscape.studio.ui.main.PreviewLaunchSupportTest.checkSaveFailure(errors.getFirst(), true);
            assertEquals(revision, history.getMutationRevision());
            assertTrue(launches.isEmpty());
            assertEquals(v1, graph.readString());
            assertFalse(descriptor.readString().contains(region));
            assertTrue(root.child("scenes/scene1.json").readString().contains("12345"));
        } finally {
            catalog.writeBytes(saved, false);
        }
        assertFalse(scene.requiresSaveBeforeLeavingCurrentScene());
        for (int click = 1; click <= 2; click++) {
            runSave(canvas, fixture.executor(), (done, fail) ->
                    scene.preparePreviewWithProgress(app.getUiStage(), checked -> {
                        assertEquals("Unchanged Preview must reuse V2", launches.isEmpty(), checked == null);
                        launch.run();
                        done.run();
                    }, fail));
            assertEquals(click, launches.size());
            assertTrue("Reader received V1 instead of V2", launches.getLast().contains("12345"));
            assertTrue(descriptor.readString().contains(region));
            assertEquals(generation, atlas.currentPackGeneration());
        }
        previewRepairsTileAnimations(fixture);
        if (java.io.File.separatorChar == '\\') previewWithLockedDelivery(fixture);
    }

    /** Drive the real Save steps with only event-loop and worker scheduling controlled. */
    private void saveForPreview(WorldCanvas canvas, ControlledAtlasExecutor executor) throws Exception {
        runSave(canvas, executor, (done, fail) ->
                app.getSceneService().saveProjectAndCurrentSceneWithProgress(app.getUiStage(), done, fail));
        frame(canvas);
        protect(canvas);
    }

    private void runSave(WorldCanvas canvas, ControlledAtlasExecutor executor,
                         java.util.function.BiConsumer<Runnable, java.util.function.Consumer<Throwable>> start) throws Exception {
        var originalApp = Gdx.app;
        var callbacks = new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
        boolean[] completed = {false};
        Throwable[] failure = {null};
        Gdx.app = (com.badlogic.gdx.Application) java.lang.reflect.Proxy.newProxyInstance(
                com.badlogic.gdx.Application.class.getClassLoader(), new Class<?>[]{com.badlogic.gdx.Application.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("postRunnable")) {
                        callbacks.add((Runnable) arguments[0]);
                        return null;
                    }
                    return method.invoke(originalApp, arguments);
                });
        protectedBundle = null; // Save publication legitimately replaces the snapshot.
        try {
            start.accept(() -> completed[0] = true, error -> failure[0] = error);
            for (int turn = 0; turn < 200 && !completed[0] && failure[0] == null; turn++) {
                int pending = callbacks.size();
                for (int i = 0; i < pending; i++) {
                    callbacks.remove().run();
                }
                clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
                canvas.getAtlasService().updateAsyncPack();
                while (executor.queued() > 0) {
                    ControlledAtlasExecutor.join(executor.startNext(), 120000);
                }
            }
            if (failure[0] != null) {
                throw new AssertionError("Save before Preview failed", failure[0]);
            }
            assertTrue("Save/Preview continuation completes after publication and export", completed[0]);
        } finally {
            Gdx.app = originalApp;
        }
    }

    @Override
    public void close() throws Exception {
        try {
            if (app != null) app.dispose();
        } finally {
            globals.close();
            System.setProperty("user.home", home);
            ProjectConfig.setInstance(previous);
            if (previousDiagnostics == null) {
                System.clearProperty(games.pixscape.studio.service.GpuSnapshotManager.PROPERTY_DIAGNOSTICS);
            } else {
                System.setProperty(games.pixscape.studio.service.GpuSnapshotManager.PROPERTY_DIAGNOSTICS, previousDiagnostics);
            }
        }
    }

    private static IntArray entitiesForAsset(WorldCanvas canvas, int assetId) {
        var world = canvas.getEcsWorld();
        var refs = world.getMapper(games.pixscape.runtime.component.AssetRefComponent.class);
        var entities = world.getAspectSubscriptionManager().get(com.artemis.Aspect.all(
                games.pixscape.runtime.component.AssetRefComponent.class)).getEntities();
        IntArray result = new IntArray();
        for (int i = 0; i < entities.size(); i++) {
            int id = entities.get(i);
            if (refs.get(id).assetId == assetId) {
                result.add(id);
            }
        }
        return result;
    }

    /** Guards the real drop entry point against reintroducing its old per-frame filesystem loop. */
    private static final class ManifestOnlyFileHandle extends FileHandle {
        private final boolean[] duringDrop;

        ManifestOnlyFileHandle(FileHandle source, boolean[] duringDrop) {
            super(source.file(), source.type());
            this.duringDrop = duringDrop;
        }

        @Override
        public FileHandle child(String name) {
            return new ManifestOnlyFileHandle(super.child(name), duringDrop);
        }

        @Override
        public FileHandle[] list() {
            if (duringDrop[0] && path().replace('\\', '/').endsWith("/orig/animations/bulk")) {
                throw new AssertionError("Animation drop must reuse the resolver manifest, not FileHandle.list");
            }
            return super.list();
        }
    }

    private static AssetMetaDatabase assets(FileHandle root) throws Exception {
        AssetMetaDatabase db = new AssetMetaDatabase();
        String[] names = {"background", "image", "later", "spark", "benchmark"};
        Color[] colors = {Color.BLUE, Color.RED, Color.MAGENTA, Color.YELLOW, Color.RED};
        for (int i = 0; i < names.length; i++) {
            var asset = db.registerIfAbsent(AssetType.IMAGE, names[i], null, AssetMeta.AssetScope.USER);
            String path = "orig/images/" + names[i] + "__a" + asset.id() + ".png";
            db.updateSourceRelPath(asset.id(), path);
            png(root.child(path), colors[i]);
        }
        var anim = (AnimationAssetMeta) db.registerIfAbsent(AssetType.ANIMATION, "walk", "orig/animations/walk", AssetMeta.AssetScope.USER);
        png(root.child("orig/animations/walk/walk__a" + anim.id() + "_0.png"), Color.GREEN);
        png(root.child("orig/animations/walk/walk__a" + anim.id() + "_1.png"), Color.CYAN);
        anim.frameCount = 2;
        anim.fps = 8;
        anim.currentClip = "all";
        anim.clips.put("all", new AnimationClipMeta(0, 1));
        var objectAnim = (AnimationAssetMeta) db.registerIfAbsent(AssetType.ANIMATION, "object-walk", "orig/animations/object-walk", AssetMeta.AssetScope.USER);
        png(root.child("orig/animations/object-walk/object-walk__a" + objectAnim.id() + "_0.png"), Color.GREEN);
        png(root.child("orig/animations/object-walk/object-walk__a" + objectAnim.id() + "_1.png"), Color.CYAN);
        objectAnim.frameCount = 2;
        objectAnim.fps = 8;
        objectAnim.currentClip = "all";
        objectAnim.clips.put("all", new AnimationClipMeta(0, 1));
        var idle = (AnimationAssetMeta) db.registerIfAbsent(AssetType.ANIMATION, "object-idle", "orig/animations/object-idle", AssetMeta.AssetScope.USER);
        png(root.child("orig/animations/object-idle/object-idle__a" + idle.id() + "_0.png"), Color.PINK);
        png(root.child("orig/animations/object-idle/object-idle__a" + idle.id() + "_1.png"), Color.WHITE);
        idle.frameCount = 2;
        idle.fps = 8;
        idle.currentClip = "all";
        idle.clips.put("all", new AnimationClipMeta(0, 1));
        for (String name : new String[]{"retry", "history-walk"}) {
            var clip = (AnimationAssetMeta) db.registerIfAbsent(AssetType.ANIMATION, name,
                    "orig/animations/" + name, AssetMeta.AssetScope.USER);
            png(root.child(clip.sourceRelPath() + "/" + name + "__a" + clip.id() + "_0.png"), Color.GREEN);
            png(root.child(clip.sourceRelPath() + "/" + name + "__a" + clip.id() + "_1.png"), Color.CYAN);
            clip.frameCount = 2;
            clip.fps = 8;
            clip.currentClip = "all";
            clip.clips.put("all", new AnimationClipMeta(0, 1));
        }
        var bulk = (AnimationAssetMeta) db.registerIfAbsent(AssetType.ANIMATION, "bulk", "orig/animations/bulk", AssetMeta.AssetScope.USER);
        for (int frame = 0; frame < 128; frame++) {
            png(root.child(String.format(java.util.Locale.ROOT, "orig/animations/bulk/bulk__a%d_%03d.png", bulk.id(), frame)),
                    new Color(frame / 128f, 1, .5f, 1));
        }
        bulk.frameCount = 128;
        bulk.fps = 8;
        bulk.currentClip = "all";
        bulk.clips.put("all", new AnimationClipMeta(0, 127));
        var set = (TilesetAssetMeta) db.registerIfAbsent(AssetType.TILESET, "set", null, AssetMeta.AssetScope.USER);
        set.tileWidth = set.tileHeight = set.referenceCellWidth = set.referenceCellHeight = 32;
        set.columns = 2;
        set.rows = 1;
        set.imageWidth = 64;
        set.imageHeight = 32;
        var tile = (TileAssetMeta) db.registerIfAbsent(AssetType.TILE, "tile", null, AssetMeta.AssetScope.USER);
        String tilePath = "orig/tiles/tile__a" + tile.id() + ".png";
        db.updateSourceRelPath(tile.id(), tilePath);
        png(root.child(tilePath), Color.ORANGE);
        tile.normalSourceRelPath = "orig/tiles/tile__a" + tile.id() + "_normal.png";
        png(root.child(tile.normalSourceRelPath), new Color(.5f, .5f, 1, 1));
        tile.tilesetId = set.id();
        tile.sheetIndex = 0;
        tile.cellX = tile.cellY = 0;
        var tileFrame = (TileAssetMeta) db.registerIfAbsent(AssetType.TILE, "tile-frame", null, AssetMeta.AssetScope.USER);
        String tileFramePath = "orig/tiles/tile-frame__a" + tileFrame.id() + ".png";
        db.updateSourceRelPath(tileFrame.id(), tileFramePath);
        png(root.child(tileFramePath), Color.PURPLE);
        tileFrame.tilesetId = set.id();
        tileFrame.sheetIndex = 1;
        tileFrame.cellX = 1;
        tileFrame.cellY = 0;
        ParticleEmitter emitter = new ParticleEmitter();
        emitter.setName("spark");
        emitter.setContinuous(true);
        emitter.setAdditive(true);
        emitter.setMaxParticleCount(10);
        emitter.getDuration().setLow(1000);
        emitter.getEmission().setHigh(20);
        emitter.getLife().setHigh(1000);
        emitter.getXScale().setHigh(16);
        emitter.getTransparency().setHigh(1);
        emitter.setImagePaths(Array.with(imageName(db, "spark"), imageName(db, "image")));
        FileHandle effect = root.child("orig/effects/spark.p");
        effect.parent().mkdirs();
        try (var writer = effect.writer(false)) {
            emitter.save(writer);
        }
        db.registerIfAbsent(AssetType.PARTICLE, "spark-effect", "orig/effects/spark.p", AssetMeta.AssetScope.USER);
        return db;
    }

    private static void png(FileHandle file, Color color) {
        png(file, color, 32);
    }

    private static void png(FileHandle file, Color color, int size) {
        file.parent().mkdirs();
        Pixmap p = new Pixmap(size, size, Pixmap.Format.RGBA8888);
        p.setColor(color);
        p.fill();
        PixmapIO.writePNG(file, p);
        p.dispose();
    }

    private static String imageName(AssetMetaDatabase db, String logical) {
        return new FileHandle(db.findByLogicalPath(logical).sourceRelPath()).name();
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static FrameRenderQueue queue(WorldCanvas c) throws Exception {
        return (FrameRenderQueue) field(WorldCanvas.class, "frameQueue").get(c);
    }

    private static games.pixscape.runtime.service.AtlasRuntimeService.TextureArrayBundle bundle(WorldCanvas c) {
        return ((TextureArrayMeshBatchStudio) c.getMetricsBatch()).getBundle();
    }

    private void frame(WorldCanvas c) throws Exception {
        c.act(.1f);
        Gdx.gl.glClearColor(.07f, .07f, .07f, 1);
        Gdx.gl.glClear(com.badlogic.gdx.graphics.GL20.GL_COLOR_BUFFER_BIT);
        c.draw();
        if (protectedBundle != null) {
            assertEquals("Zero unnecessary rebuilds before publication", protectedRebuildCount, rebuilds(c));
            assertSame("Keep the GPU bundle until publication", protectedBundle, bundle(c));
        }
        var submit = c.getEcsWorld().getSystem(StudioRenderSubmitSystem.class);
        if (submit.forwardRenderer() != null)
            assertEquals("Canvas must present every frame", 1, submit.forwardRenderer().presentationDraws);
        var rendered = queue(c);
        for (int i = 0; i < rendered.size; i++) {
            if (rendered.textureHandle[i] > 0) {
                var texture = TextureRegistry.getByHandle(rendered.textureHandle[i]);
                assertNotNull("Every submitted handle resolves to a texture", texture);
                assertTrue("No submitted domain references a freed GL texture", Gdx.gl.glIsTexture(texture.getTextureObjectHandle()));
            }
        }
        Object boundary = field(WorldCanvas.class, "spatialInvariantBoundary").get(c);
        assertFalse("The canvas never pauses", field(boundary.getClass(), "blocked").getBoolean(boundary));
    }

    private static int texture(WorldCanvas c, int entity) throws Exception {
        FrameRenderQueue q = queue(c);
        for (int i = 0; i < q.size; i++)
            if (q.sourceEntity[i] == entity && q.sourceDomain[i] == FrameRenderQueue.SOURCE_ECS)
                return q.textureHandle[i];
        throw new AssertionError("Entity missing from canvas queue: " + entity);
    }

    private static int pixel(WorldCanvas c, int entity) throws Exception {
        FrameRenderQueue q = queue(c);
        var camera = (OrthographicCamera) field(WorldCanvas.class, "camera").get(c);
        for (int i = 0; i < q.size; i++)
            if (q.sourceEntity[i] == entity && q.sourceDomain[i] == FrameRenderQueue.SOURCE_ECS) {
                return readPixel(camera.project(new Vector3((q.x1[i] + q.x3[i]) * .5f, (q.y1[i] + q.y3[i]) * .5f, 0)));
            }
        throw new AssertionError("Missing entity pixels: " + entity);
    }

    public static int readPixel(Vector3 point) {
        assertTrue("Sample outside framebuffer: " + point, point.x >= 0 && point.x < Gdx.graphics.getBackBufferWidth()
                && point.y >= 0 && point.y < Gdx.graphics.getBackBufferHeight());
        var bytes = BufferUtils.newByteBuffer(4);
        Gdx.gl.glReadPixels((int) point.x, (int) point.y, 1, 1, GL20.GL_RGBA, GL20.GL_UNSIGNED_BYTE, bytes);
        return (bytes.get(0) & 255) << 24 | (bytes.get(1) & 255) << 16 | (bytes.get(2) & 255) << 8 | (bytes.get(3) & 255);
    }

    private static void assertPending(WorldCanvas c, int e) throws Exception {
        int handle = texture(c, e);
        assertFalse(bundle(c).handle2layer.containsKey(handle));
        assertNotNull(TextureRegistry.getByHandle(handle));
    }

    private static void assertPacked(WorldCanvas c, int e) throws Exception {
        assertTrue(bundle(c).handle2layer.containsKey(texture(c, e)));
    }

    private static void assertDomain(WorldCanvas c, byte domain, boolean packed) throws Exception {
        FrameRenderQueue q = queue(c);
        int count = 0;
        for (int i = 0; i < q.size; i++)
            if (q.sourceDomain[i] == domain) {
                count++;
                assertEquals(packed, bundle(c).handle2layer.containsKey(q.textureHandle[i]));
            }
        assertTrue("Visible domain " + domain, count > 0);
    }

    private void assertTilePlayback(WorldCanvas canvas, TiledLayerComponent layer, boolean packed) throws Exception {
        var chunk = layer.data.getChunk(0, 0);
        var camera = (OrthographicCamera) field(WorldCanvas.class, "camera").get(canvas);
        Color previous = null;
        for (int step = 0; step < 4; step++) {
            frame(canvas); // 100 ms of simulation per step, matching the authored frame duration.
            assertEquals(Color.ORANGE, tileColor(canvas, camera, chunk.renderRefFor(0, 0), packed));
            Color current = tileColor(canvas, camera, chunk.renderRefFor(1, 1), packed);
            if (previous != null) assertNotEquals("Animated cell must switch color every 100 ms", previous, current);
            previous = current;
        }
    }

    private static Color tileColor(WorldCanvas canvas, OrthographicCamera camera,
                                   int ref, boolean packed) throws Exception {
        FrameRenderQueue q = queue(canvas);
        for (int i = 0; i < q.size; i++) {
            if (q.sourceDomain[i] != FrameRenderQueue.SOURCE_TILED || q.sourceSlot[i] != ref) continue;
            assertEquals("Texture binding for tiled ref " + ref, packed, bundle(canvas).handle2layer.containsKey(q.textureHandle[i]));
            // Interior of the quad, away from its edges and the centre gizmo.
            int rgba = readPixel(camera.project(new Vector3(.3f * q.x1[i] + .7f * q.x3[i], .3f * q.y1[i] + .7f * q.y3[i], 0)));
            int red = rgba >>> 24, green = (rgba >>> 16) & 255, blue = (rgba >>> 8) & 255;
            // Lighting changes intensity. Both fixture colors retain their distinct channel ordering.
            if (red > green && green > blue + 32) return Color.ORANGE;
            if (blue > red && red > green + 32) return Color.PURPLE;
            throw new AssertionError("Expected orange or purple at tiled ref " + ref + ", got RGB " + red + "," + green + "," + blue);
        }
        throw new AssertionError("Missing tiled ref on canvas: " + ref);
    }

    private void publish(ControlledAtlasExecutor executor, AtlasStudioService service) throws Exception {
        publish(executor, service, true);
    }

    private void publish(ControlledAtlasExecutor executor, AtlasStudioService service, boolean success) throws Exception {
        long before = rebuilds(app.getCanvas());
        protectedBundle = null;
        clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
        service.updateAsyncPack();
        long workerStart = System.nanoTime();
        while (executor.queued() > 0) {
            // Ten real 2048px pages require more than the small-fixture watchdog on software GL.
            ControlledAtlasExecutor.join(executor.startNext(), 120000);
        }
        long applyStart = System.nanoTime();
        service.applyIfPackReady();
        System.out.printf(java.util.Locale.ROOT, "DND_PACK success=%s workerMs=%.3f publicationMs=%.3f%n",
                success, (applyStart - workerStart) / 1e6, (System.nanoTime() - applyStart) / 1e6);
        assertNotNull(service.lastPackCompletion());
        if (success) assertNull(service.lastPackCompletion().failure());
        assertEquals("Only a successful publication builds a new snapshot", before + (success ? 1 : 0),
                rebuilds(app.getCanvas()));
        protect(app.getCanvas());
    }

    private static long rebuilds(WorldCanvas canvas) throws Exception {
        var method = games.pixscape.studio.service.GpuSnapshotManager.class.getDeclaredMethod("rebuildCount");
        method.setAccessible(true);
        return (long) method.invoke(canvas.getGpuSnapshotManager());
    }

    private void protect(WorldCanvas canvas) throws Exception {
        protectedBundle = bundle(canvas);
        protectedRebuildCount = rebuilds(canvas);
    }

    private void benchmarkDrops(WorldCanvas canvas, AssetMetaDatabase db, int pages) throws Exception {
        protectedBundle = null;
        long before = rebuilds(canvas);
        var previousBundle = bundle(canvas);
        long[] create = new long[7];
        long[] visible = new long[7];
        long[] gpu = new long[7];
        for (int sample = 0; sample < create.length; sample++) {
            long rebuildBefore = rebuilds(canvas);
            long start = System.nanoTime();
            int entity = canvas.getEditorOps().createStandaloneSprite(imageName(db, "benchmark"), -160, -100);
            create[sample] = System.nanoTime() - start;
            frame(canvas);
            assertPending(canvas, entity);
            assertTrue("Benchmark sample is visibly red", (pixel(canvas, entity) >>> 24) > 100);
            visible[sample] = System.nanoTime() - start;
            gpu[sample] = rebuilds(canvas) == rebuildBefore ? 0
                    : field(games.pixscape.studio.service.GpuSnapshotManager.class, "lastRebuildNs")
                            .getLong(canvas.getGpuSnapshotManager());
            canvas.getEditorOps().deleteEntities(IntArray.with(entity));
            frame(canvas);
        }
        System.out.println("DND_BENCH pages=" + pages + " unnecessaryRebuilds=" + (rebuilds(canvas) - before));
        printTimings(pages, "create", create);
        printTimings(pages, "firstVisible", visible);
        printTimings(pages, "gpuRebuild", gpu);
        assertEquals("Zero unnecessary rebuilds for seven successive drops", before, rebuilds(canvas));
        assertSame(previousBundle, bundle(canvas));
    }

    private static void printTimings(int pages, String phase, long[] samples) {
        long[] warm = java.util.Arrays.copyOfRange(samples, 1, samples.length);
        java.util.Arrays.sort(warm);
        System.out.printf(java.util.Locale.ROOT,
                "DND_BENCH pages=%d phase=%s coldMs=%.3f warmN=%d minMs=%.3f medianMs=%.3f maxMs=%.3f%n",
                pages, phase, samples[0] / 1e6, warm.length, warm[0] / 1e6,
                (warm[2] + warm[3]) / 2e6, warm[warm.length - 1] / 1e6);
    }

    private static void capture(FileHandle root, String name) {
        Pixmap pixels = com.badlogic.gdx.utils.ScreenUtils.getFrameBufferPixmap(0, 0, Gdx.graphics.getWidth(), Gdx.graphics.getHeight());
        PixmapIO.writePNG(root.child(name), pixels);
        pixels.dispose();
    }
}
