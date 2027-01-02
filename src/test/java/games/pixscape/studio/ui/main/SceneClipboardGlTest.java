package games.pixscape.studio.ui.main;

import com.artemis.Aspect;
import com.artemis.World;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.utils.ClickListener;
import com.badlogic.gdx.utils.Json;
import com.kotcrab.vis.ui.widget.MenuItem;
import com.kotcrab.vis.ui.widget.PopupMenu;
import games.pixscape.runtime.component.*;
import games.pixscape.runtime.particle.ParticleEffect;
import games.pixscape.runtime.render.FrameRenderQueue;
import games.pixscape.runtime.system.RenderParticleSyncSystem;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.importer.tmx.TmxSceneImportRequest;
import games.pixscape.studio.service.atlas.AsyncAtlasRepackCoordinator;
import games.pixscape.studio.service.atlas.AtlasStudioService;
import games.pixscape.studio.service.atlas.ControlledAtlasExecutor;
import games.pixscape.studio.service.atlas.StudioForwardDropGlCheck;
import games.pixscape.studio.system.StudioParticleFallbackSystem;
import games.pixscape.studio.ui.contextmenu.StudioContextMenu;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

public class SceneClipboardGlTest {
    @Test
    public void shortcutsMenusCountersAndSessionLifetime() throws Exception {
        withStudio(800, (studio, root) -> {
            var project = project(studio, root.child("one"));
            open(studio, project);
            var docs = studio.getEditorDocumentManager();
            var canvas = studio.getCanvas();
            var a = studio.getSceneEditorContext();
            var keyA = docs.activeKey();
            var old = canvas.getClipboardService();
            int original = canvas.getEditorOps().createGameObject(50, 80);
            a.selectionService().selectOnly(original);
            studio.render();
            shortcut(studio, Input.Keys.C);
            assertTrue(old.hasContent());
            studio.getSceneService().createNewScene("B");
            var keyB = docs.activeKey();
            var b = studio.getSceneEditorContext();
            var layer = b.selectionService().getActivelayerId();
            b.selectionService().setActivelayerId(-1);
            assertFalse(canvas.getClipboardService().paste());
            b.selectionService().setActivelayerId(layer);
            int first = pasteAt(studio, 50, 80);
            b.world().getMapper(TransformComponent.class).get(first).x = 123;
            pasteAt(studio, 66, 64);
            studio.getSceneService().createNewScene("C");
            pasteAt(studio, 50, 80);
            assertTrue(docs.activate(keyB));
            pasteAt(studio, 82, 48);
            assertTrue(docs.activate(keyA));
            pasteAt(studio, 66, 64);
            a.selectionService().selectOnly(original);
            contextItem(studio, "Copy");
            a.world().getMapper(TransformComponent.class).get(original).x = -200;
            assertTrue(docs.activate(keyB));
            assertTrue(docs.closeNow(keyA));
            assertTrue(a.isDisposed());
            old.clear();
            assertFalse(old.paste());
            contextItem(studio, "Paste");
            assertPose(studio, 50, 80);
            assertEquals(123, b.world().getMapper(TransformComponent.class).get(first).x, 0);
            var previous = canvas.getClipboardService();
            studio.getSceneService().unloadProjectToEmptyEditor();
            open(studio, project);
            assertFalse(canvas.getClipboardService().hasContent());
            var current = studio.getSceneEditorContext();
            current.selectionService().selectOnly(canvas.getEditorOps().createGameObject(4, 5));
            assertTrue(canvas.getClipboardService().copySelection());
            previous.clear();
            assertFalse(previous.copySelection());
            assertTrue(canvas.getClipboardService().hasContent());
        });
    }

    @Test
    public void shortcutsRespectTextFocusAndSwitchingTabsInvalidatesTheLightingPrompt() throws Exception {
        withStudio(800, (studio, root) -> {
            open(studio, project(studio, root.child("shortcuts")));
            var docs = studio.getEditorDocumentManager();
            var canvas = studio.getCanvas();
            var a = studio.getSceneEditorContext();
            var keyA = docs.activeKey();
            studio.getSceneService().createNewScene("B");
            var b = studio.getSceneEditorContext();
            var keyB = docs.activeKey();
            assertTrue(docs.activate(keyA));
            int source = canvas.getEditorOps().createGameObject(19, 51);
            a.selectionService().selectOnly(source);
            studio.render();
            var input = new com.kotcrab.vis.ui.widget.VisTextField("Text");
            // Observe delivery to the field without exercising the OS clipboard.
            input.clearListeners();
            var received = new com.badlogic.gdx.utils.IntArray();
            input.addListener(new com.badlogic.gdx.scenes.scene2d.InputListener() {
                @Override
                public boolean keyDown(InputEvent event, int keycode) {
                    received.add(keycode);
                    return true;
                }
            });
            studio.getUiStage().addActor(input);
            studio.getUiStage().setKeyboardFocus(input);
            shortcut(studio, Input.Keys.C);
            shortcut(studio, Input.Keys.V);
            assertEquals(com.badlogic.gdx.utils.IntArray.with(Input.Keys.C, Input.Keys.V), received);
            assertFalse(canvas.getClipboardService().hasContent());
            studio.getUiStage().setKeyboardFocus(null);
            input.remove();
            shortcut(studio, Input.Keys.C);
            assertTrue(docs.activate(keyB));
            pasteAt(studio, 19, 51);
            assertTrue(docs.activate(keyA));
            a.world().getMapper(games.pixscape.runtime.component.light.PointLightComponent.class)
                    .create(source).enabled = true;
            studio.render();
            contextItem(studio, "Copy visual only");
            assertTrue(docs.activate(keyB));
            int existing = canvas.getEditorOps().createGameObject(10, 10);
            b.world().getMapper(games.pixscape.runtime.component.light.PointLightComponent.class)
                    .create(existing).enabled = true;
            studio.render();
            var confirmation = new java.util.concurrent.atomic.AtomicReference<Runnable>();
            b.sceneMeta().lightingEnabled = b.sceneMeta().forwardLighting = true;
            b.historyManager().configureSceneLighting(b.world(), b.sceneMeta(), confirmation::set);
            int cursor = b.historyManager().getCursor();
            assertFalse(canvas.getClipboardService().paste());
            assertNotNull(confirmation.get());
            assertTrue(docs.activate(keyA));
            assertTrue(docs.activate(keyB));
            confirmation.get().run();
            assertEquals(cursor, b.historyManager().getCursor());
            assertTrue(b.sceneMeta().forwardLighting);
            assertEquals(existing, b.selectionService().getFirstSelectedEntityId());
        });
    }

    @Test
    public void cutAndPasteIntoHaveIndependentUndoAndAutonomousDocumentsKeepTheirOwnCopy() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("documents"));
            var asset = file.parent().child("gameobjects/Assembly.gameobject");
            new games.pixscape.runtime.gameobject.GameObjectAssetLoader().save(asset, gameObjectAsset());
            open(studio, file);
            var docs = studio.getEditorDocumentManager();
            var a = studio.getSceneEditorContext();
            var keyA = docs.activeKey();
            var canvas = studio.getCanvas();
            int original = canvas.getEditorOps().createGameObject(50, 80);
            a.selectionService().selectOnly(original);
            studio.render();
            int stable = a.identityRegistry().getStableId(original);
            shortcut(studio, Input.Keys.X);
            assertFalse(a.world().getEntityManager().isActive(original));
            assertNotNull(studio.openHudScreen("hud/Screen"));
            assertFalse(canvas.getClipboardService().hasContent());
            var document = studio.openGameObject(asset.path());
            assertNotNull(document);
            assertFalse(canvas.getClipboardService().hasContent());
            document.context().selectionService().selectOnly(document.rootEntityId());
            assertTrue(canvas.getClipboardService().copySelection());
            assertTrue(docs.activate(keyA));
            studio.getSceneService().createNewScene("B");
            var b = studio.getSceneEditorContext();
            int parent = canvas.getEditorOps().createGameObject(20, 30);
            b.selectionService().selectOnly(parent);
            studio.render();
            int cursor = b.historyManager().getCursor();
            contextItem(studio, "Paste into Game Object");
            assertEquals(cursor + 1, b.historyManager().getCursor());
            int child = b.selectionService().getFirstSelectedEntityId();
            assertEquals(b.identityRegistry().getStableId(parent),
                    b.world().getMapper(GameObjectMemberComponent.class).get(child).parentStableId);
            assertEquals(30, b.world().getMapper(TransformComponent.class).get(child).x, 0);
            assertTrue(studio.undoActiveDocument());
            studio.render();
            assertFalse(b.world().getEntityManager().isActive(child));
            assertTrue(docs.activate(keyA));
            assertTrue(studio.undoActiveDocument());
            studio.render();
            assertTrue(a.identityRegistry().findByStableId(stable) >= 0);
            assertTrue(b.historyManager().canRedo());
        });
    }

    @Test
    public void missingCatalogEntryRejectsBeforeAllocationAndPreservesRedo() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("missing"));
            int id = addImage(file.parent(), "sprite", 20, 20);
            open(studio, file);
            var canvas = studio.getCanvas();
            var a = studio.getSceneEditorContext();
            int source = canvas.getEditorOps().createGameObject(5, 6);
            a.world().getMapper(AssetRefComponent.class).create(source).assetId = id;
            a.selectionService().selectOnly(source);
            assertTrue(canvas.getClipboardService().copySelection());
            studio.getSceneService().createNewScene("B");
            var b = studio.getSceneEditorContext();
            int target = canvas.getEditorOps().createGameObject(0, 0);
            canvas.getEditorOps().createGameObject(10, 10);
            assertTrue(studio.undoActiveDocument());
            studio.render();
            b.selectionService().selectOnly(target);
            int next = b.sceneMeta().nextEntityStableId;
            long revision = b.historyManager().getMutationRevision();
            assertTrue(studio.getSceneService().getAssetMetaDatabase().removeById(id));
            assertFalse(canvas.getClipboardService().paste());
            assertTrue(canvas.getClipboardService().hasContent());
            assertEquals(next, b.sceneMeta().nextEntityStableId);
            assertEquals(revision, b.historyManager().getMutationRevision());
            assertTrue(b.historyManager().canRedo());
            assertEquals(target, b.selectionService().getFirstSelectedEntityId());
        });
    }

    @Test
    public void spriteAndParticleShareOneDestinationPublicationAndKeepTheirSettings() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("particles"));
            var dir = file.parent();
            var initial = games.pixscape.studio.asset.AssetMetaDatabase.load(dir.child("assets.json"));
            String region = "spark__a" + initial.nextId();
            int id = addImage(dir, region, 20, 20);
            var pixels = new Pixmap(20, 20, Pixmap.Format.RGBA8888);
            try {
                pixels.setColor(1, 0, 0, 1);
                pixels.fill();
                PixmapIO.writePNG(dir.child("orig/images/" + region + ".png"), pixels);
            } finally {
                pixels.dispose();
            }
            addEffect(dir, "spark", region + ".png");
            open(studio, file);
            var canvas = studio.getCanvas();
            var a = studio.getSceneEditorContext();
            int sprite = canvas.getEditorOps().createStandaloneSprite(region + ".png", 30, 50);
            int particle = canvas.getEditorOps().createParticleEffect("spark.p", 30, 80);
            awaitAtlas(studio);
            a.world().getMapper(RenderRepeatComponent.class).create(sprite).repeatX = true;
            a.world().getMapper(QuadDeformComponent.class).create(sprite).blX = 3;
            a.selectionService().selectOnly(sprite);
            a.selectionService().selectAdd(particle);
            assertTrue(canvas.getClipboardService().copySelection());
            studio.getSceneService().createNewScene("B");
            var b = studio.getSceneEditorContext();
            var atlas = canvas.getAtlasService();
            var clock = new AtomicLong();
            var worker = ControlledAtlasExecutor.install(atlas, clock);
            long generation = atlas.currentPackGeneration();
            long frames = b.processedFrameCount();
            canvas.focusCameraAt(40, 65);
            assertTrue(canvas.getClipboardService().paste());
            frame(canvas);
            assertEquals(frames + 1, b.processedFrameCount());
            assertEquals(generation + 1, atlas.currentPackGeneration());
            assertTrue(atlas.isPackRequested());
            assertEquals(0, worker.queued());
            var w = b.world();
            int copy = only(w, RenderRepeatComponent.class);
            int spark = only(w, ParticleEmitterComponent.class);
            var selection = b.selectionService().getSelectionSnapshot();
            assertEquals(2, selection.size);
            assertTrue(selection.contains(copy));
            assertTrue(selection.contains(spark));
            var runtime = w.getSystem(RenderParticleSyncSystem.class);
            assertFalse(runtime.isPrepared(b.sceneIdentity(), "spark.p"));
            var live = standalone(canvas, spark);
            assertNotNull(live);
            var emitter = live.getEmitters().first();
            assertEquals(1, emitter.getActiveCount());
            var point = emitter.getParticles()[0];
            int life = (int) field(point, "currentLife");
            assertPastedPixels(canvas, copy, -1);

            clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
            atlas.updateAsyncPack();
            assertEquals(1, worker.queued());
            float x = w.getMapper(TransformComponent.class).get(copy).x;
            float particleX = emitter.getX();
            canvas.getEditorOps().applyTransform(selection, null, null, 36f, 0f, null, null, null, null, null);
            frame(canvas);
            assertEquals(1, worker.queued());
            assertEquals(x + 36f, w.getMapper(TransformComponent.class).get(copy).x, .01f);
            assertEquals(particleX + 36f, emitter.getX(), .01f);
            assertSame(live, standalone(canvas, spark));
            assertEquals(life - 100, field(point, "currentLife"));
            assertEquals(selection, b.selectionService().getSelectionSnapshot());
            assertPastedPixels(canvas, copy, -1);
            worker.runNext();
            atlas.applyIfPackReady();
            assertNull(atlas.lastPackCompletion().failure());
            assertNull(standalone(canvas, spark));
            assertSame(live, runtime.prepareEffect(spark));
            assertSame(point, emitter.getParticles()[0]);
            assertEquals(life - 100, field(point, "currentLife"));
            assertEquals(particleX + 36f, emitter.getX(), .01f);
            assertEquals(w.getMapper(ParticleEmitterComponent.class).get(spark).looping, emitter.isContinuous());
            frame(canvas);
            assertEquals(life - 200, field(point, "currentLife"));
            assertPastedPixels(canvas, copy, atlas.particleImage(b.sceneIdentity(), region).textureHandle());
            assertSame(live, runtime.prepareEffect(spark));
            assertNull(standalone(canvas, spark));
            assertEquals(generation + 1, atlas.currentPackGeneration());
            assertEquals(selection, b.selectionService().getSelectionSnapshot());
            assertTrue(w.getMapper(RenderRepeatComponent.class).get(copy).repeatX);
            assertEquals(3, w.getMapper(QuadDeformComponent.class).get(copy).blX, 0);
            assertEquals(b.sceneIdentity(), w.getMapper(AssetRefComponent.class).get(copy).atlasTag);
            assertNotNull(atlas.resolveBinding(id, b.sceneIdentity()));
            assertEquals(b.sceneIdentity(), w.getMapper(ParticleEmitterComponent.class).get(spark).atlasTag);
            assertTrue(runtime.isPrepared(b.sceneIdentity(), "spark.p"));
        });
    }

    @Test
    public void newEffectsJoinOnlyThePublicationCoveringAllTheirImages() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("mixed"));
            var dir = file.parent();
            addImage(dir, "blue__a3", 20, 20);
            addImage(dir, "red__a4", 20, 20);
            addEffect(dir, "covered", "blue__a3.png");
            addEffect(dir, "extra", "blue__a3.png");
            addEffect(dir, "again", "blue__a3.png");
            addEffect(dir, "later", "red__a4.png", "blue__a3.png");
            open(studio, file);
            var canvas = studio.getCanvas();
            var a = studio.getSceneEditorContext();
            var documents = studio.getEditorDocumentManager();
            var first = documents.activeDocument().key();
            int x = canvas.getEditorOps().createParticleEffect("covered.p", -40, 0);
            int y = canvas.getEditorOps().createParticleEffect("later.p", 40, 0);
            awaitAtlas(studio);
            a.selectionService().selectOnly(x);
            a.selectionService().selectAdd(y);
            assertTrue(canvas.getClipboardService().copySelection());

            studio.getSceneService().createNewScene("B");
            var b = studio.getSceneEditorContext();
            var tag = b.sceneIdentity();
            var atlas = canvas.getAtlasService();
            var clock = new AtomicLong();
            var worker = ControlledAtlasExecutor.install(atlas, clock);
            var runtime = b.world().getSystem(RenderParticleSyncSystem.class);
            var second = documents.activeDocument().key();
            canvas.getEditorOps().createStandaloneSprite("blue__a3.png", 0, -40);
            finishWorker(atlas, clock, worker);
            long generation = atlas.currentPackGeneration();
            assertTrue(canvas.getClipboardService().paste());
            assertFalse(runtime.isPrepared(tag, "covered.p"));
            assertFalse(runtime.isPrepared(tag, "later.p"));
            atlas.applyIfPackReady();
            assertNotNull(atlas.lastPackCompletion());
            assertNull(atlas.lastPackCompletion().failure());
            var ids = b.world().getAspectSubscriptionManager().get(Aspect.all(ParticleEmitterComponent.class)).getEntities();
            assertEquals(2, ids.size());
            assertNotNull(atlas.particleImage(tag, "blue__a3"));
            assertNull(atlas.particleImage(tag, "red__a4"));
            assertTrue(runtime.isPrepared(tag, "covered.p"));
            assertFalse(runtime.isPrepared(tag, "later.p"));
            frame(canvas);
            var emitters = b.world().getMapper(ParticleEmitterComponent.class);
            int later = emitters.get(ids.get(0)).effectPath.equals("later.p") ? ids.get(0) : ids.get(1);
            int covered = later == ids.get(0) ? ids.get(1) : ids.get(0);
            assertNull(standalone(canvas, covered));
            var running = runtime.prepareEffect(covered);
            var waiting = standalone(canvas, later);
            assertNotNull(waiting);
            assertEquals(generation + 1, atlas.currentPackGeneration());
            assertEquals(0, worker.queued());

            // A promised image is a hard failure, even when the other image is still on its way.
            int extra = canvas.getEditorOps().createParticleEffect("extra.p", 0, 40);
            assertFalse(runtime.isPrepared(tag, "extra.p"));
            var indexes = (com.badlogic.gdx.utils.ObjectMap<?, ?>) field(atlas, "indexesByTag");
            @SuppressWarnings("unchecked")
            var exact = (com.badlogic.gdx.utils.ObjectMap<String, Object>) field(
                    ((com.badlogic.gdx.utils.ObjectMap<String, ?>) indexes).get(tag), "exact");
            var blue = exact.remove("blue__a3");
            assertNotNull(blue);
            try {
                var failure = assertThrows(games.pixscape.runtime.particle.MissingParticleAtlasRegionException.class,
                        () -> frame(canvas));
                assertTrue(failure.getMessage(), failure.getMessage().contains("blue__a3"));
            } finally {
                exact.put("blue__a3", blue);
            }
            frame(canvas);
            assertTrue(runtime.isPrepared(tag, "extra.p"));
            assertNull(standalone(canvas, extra));
            assertSame(waiting, standalone(canvas, later));
            assertFalse(runtime.isPrepared(tag, "later.p"));
            assertEquals(generation + 1, atlas.currentPackGeneration());
            finishWorker(atlas, clock, worker);
            atlas.applyIfPackReady();
            assertNull(atlas.lastPackCompletion().failure());
            assertSame(waiting, runtime.prepareEffect(later));
            assertSame(running, runtime.prepareEffect(covered));
            assertNull(standalone(canvas, later));
            assertEquals(generation + 1, atlas.currentPackGeneration());

            // A new model can share the installed pixels. Its projection has no publication to await.
            assertTrue(documents.activate(first));
            int again = canvas.getEditorOps().createParticleEffect("again.p", 50, 40);
            frame(canvas);
            a.selectionService().selectOnly(again);
            assertTrue(canvas.getClipboardService().copySelection());
            assertTrue(documents.activate(second));
            assertFalse(runtime.isPrepared(tag, "again.p"));
            long before = atlas.currentPackGeneration();
            assertTrue(canvas.getClipboardService().paste());
            frame(canvas);
            assertTrue(runtime.isPrepared(tag, "again.p"));
            assertFalse(atlas.hasAsyncPackQueuedOrRunningFor(tag));
            assertEquals(before, atlas.currentPackGeneration());
            assertSame(waiting, runtime.prepareEffect(later));

            long revision = b.historyManager().getMutationRevision();
            assertTrue(dir.child("orig/images/blue__a3.png").delete());
            assertFalse(canvas.getClipboardService().paste());
            assertEquals(revision, b.historyManager().getMutationRevision());
            assertEquals(before, atlas.currentPackGeneration());
        });
    }

    private static void addEffect(FileHandle dir, String name, String... images) throws Exception {
        var emitter = new com.badlogic.gdx.graphics.g2d.ParticleEmitter();
        emitter.setName(name);
        emitter.setContinuous(true);
        emitter.setAttached(true);
        emitter.setMaxParticleCount(1);
        emitter.getDuration().setLow(5000);
        emitter.getEmission().setHigh(10);
        emitter.getLife().setHigh(5000);
        emitter.getXScale().setHigh(20);
        emitter.getTransparency().setHigh(1);
        emitter.setImagePaths(com.badlogic.gdx.utils.Array.with(images));
        var effect = dir.child("orig/effects/" + name + ".p");
        effect.parent().mkdirs();
        try (var writer = effect.writer(false)) {
            emitter.save(writer);
        }
        var database = AssetMetaDatabase.load(dir.child("assets.json"));
        database.registerIfAbsent(AssetType.PARTICLE, name + "-effect",
                "orig/effects/" + name + ".p", AssetMeta.AssetScope.USER);
        database.save(dir.child("assets.json"));
    }

    private static void assertPastedPixels(WorldCanvas canvas, int sprite, int packed) throws Exception {
        var queue = (FrameRenderQueue) field(canvas, "frameQueue");
        var camera = (com.badlogic.gdx.graphics.OrthographicCamera) field(canvas, "camera");
        var bundle = ((games.pixscape.studio.batch.TextureArrayMeshBatchStudio) canvas.getMetricsBatch()).getBundle();
        int sprites = 0;
        int particles = 0;
        for (int i = 0; i < queue.size; i++) {
            if (queue.sourceDomain[i] == FrameRenderQueue.SOURCE_VFX) {
                particles++;
            } else if (queue.sourceDomain[i] == FrameRenderQueue.SOURCE_ECS && queue.sourceEntity[i] == sprite) {
                sprites++;
            } else {
                continue;
            }
            assertEquals(packed > 0, bundle.handle2layer.containsKey(queue.textureHandle[i]));
            if (packed > 0) {
                assertEquals(packed, queue.textureHandle[i]);
            }
            var sample = camera.project(new com.badlogic.gdx.math.Vector3(
                    queue.x1[i] * .7f + queue.x3[i] * .3f, queue.y1[i] * .7f + queue.y3[i] * .3f, 0));
            int rgba = StudioForwardDropGlCheck.readPixel(sample);
            assertTrue("Expected red pixels for domain " + queue.sourceDomain[i] + " at " + sample
                    + " but got " + Integer.toHexString(rgba), (rgba >>> 24) > 100 && ((rgba >> 8) & 255) < 70);
        }
        assertEquals("One sprite", 1, sprites);
        assertEquals("One live particle", 1, particles);
    }

    private static void frame(WorldCanvas canvas) {
        canvas.act(.1f);
        Gdx.gl.glClearColor(0, 0, 0, 1);
        Gdx.gl.glClear(com.badlogic.gdx.graphics.GL20.GL_COLOR_BUFFER_BIT);
        canvas.draw();
    }

    private static void finishWorker(AtlasStudioService atlas, AtomicLong clock, ControlledAtlasExecutor worker)
            throws Exception {
        clock.addAndGet(AsyncAtlasRepackCoordinator.PACK_DEBOUNCE_MS);
        atlas.updateAsyncPack();
        assertEquals(1, worker.queued());
        worker.runNext();
    }

    private static ParticleEffect standalone(WorldCanvas canvas, int entity) throws Exception {
        var fallback = canvas.getEcsWorld().getSystem(StudioParticleFallbackSystem.class);
        return (ParticleEffect) ((com.badlogic.gdx.utils.IntMap<?>) field(fallback, "effects")).get(entity);
    }

    private static void contextItem(StudioApplicationAdapter studio, String label) throws Exception {
        var menu = (StudioContextMenu) field(studio.getCanvas(), "contextMenu");
        var event = new InputEvent();
        event.setStage(studio.getUiStage());
        event.setTarget(studio.getUiStage().getRoot());
        event.setStageX(500);
        event.setStageY(400);
        assertTrue(menu.touchDown(event, 500, 400, 0, Input.Buttons.RIGHT));
        var popup = (PopupMenu) field(menu, "menu");
        for (var child : popup.getChildren()) {
            if (child instanceof MenuItem item && label.contentEquals(item.getText())) {
                assertFalse(item.isDisabled());
                for (var listener : item.getListeners()) {
                    if (listener instanceof ClickListener click) {
                        click.clicked(event, 0, 0);
                    }
                }
                popup.remove();
                studio.render();
                return;
            }
        }
        fail(label);
    }

    // Only the OS modifier is simulated. The Stage dispatches the real application shortcut.
    static void shortcut(StudioApplicationAdapter studio, int key) {
        Input input = Gdx.input;
        try {
            Gdx.input = (Input) Proxy.newProxyInstance(Input.class.getClassLoader(), new Class[]{Input.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("isKeyPressed") && args[0].equals(Input.Keys.CONTROL_LEFT)) {
                            return true;
                        }
                        return method.invoke(input, args);
                    });
            assertTrue(studio.getUiStage().keyDown(key));
            studio.getUiStage().keyUp(key);
        } finally {
            Gdx.input = input;
        }
        studio.render();
    }

    private static int pasteAt(StudioApplicationAdapter studio, float x, float y) {
        var history = studio.getSceneEditorContext().historyManager();
        int cursor = history.getCursor();
        shortcut(studio, Input.Keys.V);
        assertEquals(cursor + 1, history.getCursor());
        return assertPose(studio, x, y);
    }

    private static int assertPose(StudioApplicationAdapter studio, float x, float y) {
        var context = studio.getSceneEditorContext();
        assertEquals(1, context.selectionService().getSelectionSnapshot().size);
        int entity = context.selectionService().getFirstSelectedEntityId();
        var pose = context.world().getMapper(TransformComponent.class).get(entity);
        assertEquals(x, pose.x, 0);
        assertEquals(y, pose.y, 0);
        return entity;
    }

    @Test
    public void closedTiledSourceRebindsOnlyItsUsedAssetsAndInternalLinks() throws Exception {
        withStudio(800, (studio, root) -> {
            var file = project(studio, root.child("maps"));
            open(studio, file);
            var docs = studio.getEditorDocumentManager();
            var service = studio.getSceneService();
            var canvas = studio.getCanvas();
            importScene(studio, fixture(root, false), "Test");
            var b = studio.getSceneEditorContext();
            var keyB = docs.activeKey();
            var tag = b.sceneIdentity();
            var before = new Json().toJson(b.sceneMeta().runtimeAvailability);
            var original = links(b.world());
            assertEquals(2, original.size());
            var atlas = canvas.getAtlasService();
            int marker = service.getAssetMetaDatabase().findByLogicalPath("tiles/Cible/1").id();
            assertNotNull(atlas.resolveBinding(marker, tag));
            importScene(studio, fixture(root, true), "Source");
            var a = studio.getSceneEditorContext();
            var keyA = docs.activeKey();
            var assets = service.getAssetMetaDatabase();
            var frame = (games.pixscape.studio.asset.TileAssetMeta) assets.findByLogicalPath("tiles/Source/4");
            assertNull(atlas.resolveBinding(frame.id(), tag));
            frame.normalSourceRelPath = "orig/tiles/test-normal.png";
            root.child("Source4.png").copyTo(file.parent().child(frame.normalSourceRelPath));
            assets.save(file.parent().child("assets.json"));
            int map = only(a.world(), TiledMapComponent.class);
            int image = -1;
            var layers = a.world().getAspectSubscriptionManager()
                    .get(Aspect.all(TiledMapLayerComponent.class, AssetRefComponent.class)).getEntities();
            for (int i = 0; i < layers.size(); i++) {
                int entity = layers.get(i);
                if (a.world().getMapper(TiledMapLayerComponent.class).get(entity).kind == TiledMapLayerComponent.Kind.IMAGE) {
                    image = a.world().getMapper(AssetRefComponent.class).get(entity).assetId;
                }
            }
            assertTrue(image > 0);
            assertNull(atlas.resolveBinding(image, tag));
            int animation = only(a.world(), TiledAnimationComponent.class);
            int definition = a.world().getMapper(TiledAnimationComponent.class).get(animation).animationId;
            a.selectionService().selectOnly(map);
            shortcut(studio, Input.Keys.C);
            assertTrue(canvas.getClipboardService().hasContent());
            assertTrue(docs.activate(keyB));
            assertTrue(docs.closeNow(keyA));
            assertTrue(a.isDisposed());
            int layer = b.layerService().addLayerTop("New layer");
            b.selectionService().setActivelayerId(b.layerService().getLayerEntity(layer));
            studio.render();
            long generation = atlas.currentPackGeneration();
            int cursor = b.historyManager().getCursor();
            var camera = (com.badlogic.gdx.graphics.OrthographicCamera) field(canvas, "camera");
            var position = camera.position.cpy();
            float zoom = camera.zoom;
            shortcut(studio, Input.Keys.V);
            assertEquals(position, camera.position);
            assertEquals(zoom, camera.zoom, 0);
            assertTrue(b.isDirty());
            assertEquals(cursor + 1, b.historyManager().getCursor());
            assertEquals(1, b.selectionService().getSelectionSnapshot().size);
            int rootId = b.selectionService().getFirstSelectedEntityId();
            assertTrue(b.world().getMapper(TiledMapComponent.class).has(rootId));
            assertEquals(layer, b.world().getMapper(EntityIndexComponent.class).get(rootId).layerIndex);
            awaitAtlas(studio);
            assertEquals(generation + 1, atlas.currentPackGeneration());
            assertNotNull(atlas.resolveBinding(image, tag));
        assertNotNull(atlas.inputService().publishedPlan(
                games.pixscape.studio.io.StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()), tag)
                .regions().get(new games.pixscape.studio.service.atlas.WorldAtlasPacker.Key(
                        games.pixscape.runtime.service.NormalMapAtlas.PREFIX + frame.id(), -1)));
            for (int local : new int[]{0, 1, 3, 4, 5}) {
                int asset = assets.findByLogicalPath("tiles/Source/" + local).id();
                assertNotNull("tile " + local, atlas.resolveBinding(asset, tag));
            }
            assertNotNull(atlas.resolveBinding(marker, tag));
            verifyMaps(b.world(), original, definition, tag);
            assertEquals(before, new Json().toJson(b.sceneMeta().runtimeAvailability));
            shortcut(studio, Input.Keys.Z);
            assertEquals(cursor, b.historyManager().getCursor());
            assertEquals(original, links(b.world()));
            only(b.world(), TiledMapComponent.class);
            b.selectionService().selectOnly(only(b.world(), TiledMapComponent.class));
            assertTrue(canvas.getClipboardService().copySelection());
            assertTrue(studio.redoActiveDocument());
            awaitAtlas(studio);
            verifyMaps(b.world(), original, definition, tag);
            service.saveProjectAndCurrentScene();
            service.unloadProjectToEmptyEditor();
            open(studio, file);
            awaitAtlas(studio);
            verifyMaps(studio.getSceneEditorContext().world(), original, definition, tag);
            assertEquals(before, new Json().toJson(ProjectConfig.getInstance().getCurrentSceneMeta().runtimeAvailability));
        });
    }

    @Test
    public void depthConflictAndUndoDuringPublicationLeaveTheDestinationIntact() throws Exception {
        withStudio(800, (studio, root) -> {
            open(studio, project(studio, root.child("late")));
            var docs = studio.getEditorDocumentManager();
            var canvas = studio.getCanvas();
            var empty = docs.activeKey();
            importScene(studio, fixture(root, false), "Test");
            var b = studio.getSceneEditorContext();
            var keyB = docs.activeKey();
            var w = b.world();
            var existing = w.getMapper(TiledLayerComponent.class).get(only(w, TiledLayerComponent.class));
            existing.spatialEnabled = existing.data.spatialEnabled = true;
            importScene(studio, fixture(root, true), "Source");
            var a = studio.getSceneEditorContext();
            var source = a.world().getMapper(TiledLayerComponent.class).get(only(a.world(), TiledLayerComponent.class));
            source.spatialEnabled = source.data.spatialEnabled = true;
            a.selectionService().selectOnly(only(a.world(), TiledMapComponent.class));
            assertTrue(canvas.getClipboardService().copySelection());
            assertTrue(docs.activate(keyB));
            int target = only(w, TiledMapComponent.class);
            b.selectionService().selectOnly(target);
            int next = b.sceneMeta().nextEntityStableId;
            int cursor = b.historyManager().getCursor();
            assertFalse(canvas.getClipboardService().paste());
            assertEquals(next, b.sceneMeta().nextEntityStableId);
            assertEquals(cursor, b.historyManager().getCursor());
            assertEquals(target, b.selectionService().getFirstSelectedEntityId());
            existing.spatialEnabled = existing.data.spatialEnabled = false;
            assertTrue(canvas.getClipboardService().paste());
            studio.render();
            assertTrue(studio.undoActiveDocument());
            studio.render();
            assertTrue(docs.activate(empty));
            var other = studio.getSceneEditorContext();
            var atlas = canvas.getAtlasService();
            long until = System.nanoTime() + 60_000_000_000L;
            while (atlas.hasAsyncPackQueuedOrRunningFor(b.sceneIdentity()) || atlas.isPublicationPending(b.sceneIdentity())) {
                assertTrue(System.nanoTime() < until);
                studio.render();
                Thread.sleep(5);
            }
            assertSame(other, studio.getSceneEditorContext());
            assertEquals(0, other.world().getAspectSubscriptionManager().get(Aspect.all(TiledMapComponent.class))
                    .getEntities().size());
            assertTrue(docs.activate(keyB));
            awaitAtlas(studio);
            assertEquals(target, only(w, TiledMapComponent.class));
            assertTrue(b.historyManager().canRedo());
        });
    }

    static void importScene(StudioApplicationAdapter studio, FileHandle map, String name) throws Exception {
        var result = studio.getSceneService().importTmxAsNewScene(new TmxSceneImportRequest(map, name, true));
        assertTrue(result.diagnostics() + " " + result.failure(), result.imported());
        awaitAtlas(studio);
    }

    static void awaitAtlas(StudioApplicationAdapter studio) throws Exception {
        var atlas = studio.getCanvas().getAtlasService();
        String tag = studio.getSceneEditorContext().sceneIdentity();
        long deadline = System.nanoTime() + 60_000_000_000L;
        do {
            studio.render();
            studio.render();
            if (!atlas.hasAsyncPackQueuedOrRunningFor(tag) && !atlas.isPublicationPending(tag)) {
                return;
            }
            Thread.sleep(5);
        } while (System.nanoTime() < deadline);
        fail("Atlas publication timed out for " + tag);
    }

    static int only(World world, Class<? extends com.artemis.Component> type) {
        var ids = world.getAspectSubscriptionManager().get(Aspect.all(type)).getEntities();
        assertEquals(type.getSimpleName(), 1, ids.size());
        return ids.get(0);
    }

    static Set<Integer> links(World world) {
        var entities = world.getAspectSubscriptionManager().get(Aspect.all(CustomPropertiesComponent.class)).getEntities();
        var ids = world.getMapper(PixscapeIdentityComponent.class);
        var links = new java.util.HashMap<Integer, Integer>();
        for (int i = 0; i < entities.size(); i++) {
            int id = entities.get(i);
            var properties = world.getMapper(CustomPropertiesComponent.class).get(id).properties;
            int target = properties.getObjectStableId("target", -1);
            if (target > 0) {
                links.put(ids.get(id).stableId, target);
            }
        }
        links.forEach((source, target) -> {
            assertNotEquals(source, target);
            assertEquals(source, links.get(target));
        });
        return new HashSet<>(links.keySet());
    }

    static void verifyMaps(World world, Set<Integer> original, int definition, String tag) {
        var maps = world.getAspectSubscriptionManager().get(Aspect.all(TiledMapComponent.class)).getEntities();
        assertEquals(2, maps.size());
        var ids = links(world);
        assertEquals(4, ids.size());
        assertTrue(ids.containsAll(original));
        int animated = only(world, TiledAnimationComponent.class);
        assertFalse(original.contains(world.getMapper(PixscapeIdentityComponent.class).get(animated).stableId));
        assertEquals(definition, world.getMapper(TiledAnimationComponent.class).get(animated).animationId);
        assertEquals(tag, world.getMapper(AssetRefComponent.class).get(animated).atlasTag);
        var tiles = world.getAspectSubscriptionManager().get(Aspect.all(TiledLayerComponent.class)).getEntities();
        assertEquals(2, tiles.size());
        for (int i = 0; i < tiles.size(); i++) {
            var layer = world.getMapper(TiledLayerComponent.class).get(tiles.get(i));
            assertEquals(tag, layer.atlasTag);
            assertNotNull(layer.data);
        }
    }

    static FileHandle fixture(FileHandle root, boolean source) {
        String name = source ? "Source" : "Cible";
        var map = root.child("CP1_" + name + ".tmx");
        int[] colors = source ? new int[]{0xff3030ff, 0x40ff20ff, 0x444444ff, 0xffffffff, 0xffff00ff, 0x00ffffff}
                : new int[]{0x904090ff, 0x1020ffff};
        var tiles = new StringBuilder();
        var pixels = new Pixmap(32, 32, Pixmap.Format.RGBA8888);
        try {
            for (int i = 0; i < colors.length; i++) {
                pixels.setColor(colors[i]);
                pixels.fill();
                PixmapIO.writePNG(root.child(name + i + ".png"), pixels);
                tiles.append("<tile id='%d'><image width='32' height='32' source='%s%d.png'/>".formatted(i, name, i));
                if (i == 3) {
                    tiles.append("<animation><frame tileid='4' duration='250'/><frame tileid='5' duration='250'/></animation>");
                }
                tiles.append("</tile>");
            }
            pixels.setColor(0x807060ff);
            pixels.fill();
            PixmapIO.writePNG(root.child("sky.png"), pixels);
        } finally {
            pixels.dispose();
        }
        map.writeString("""
                <map orientation="orthogonal" width="4" height="3" tilewidth="32" tileheight="32">
                  <tileset firstgid="1" name="%s" tilewidth="32" tileheight="32" tilecount="%d" columns="0">%s</tileset>
                  <layer id="1" name="Sol" width="4" height="3"><data encoding="csv">1,0,0,0,0,0,0,0,0,0,0,0</data></layer>
                  %s
                  <objectgroup id="3" name="Objets">
                    <object id="1" name="Gardien" gid="2" x="0" y="64" width="32" height="32">
                      <properties><property name="target" type="object" value="2"/></properties>
                    </object>
                    <object id="2" name="Portail" gid="%d" x="%d" y="64" width="32" height="32">
                      <properties><property name="target" type="object" value="1"/></properties>
                    </object>
                    %s
                  </objectgroup>
                </map>
                """.formatted(name, colors.length, tiles,
                source ? "<imagelayer id='2' name='Sky' offsetx='96'><image source='sky.png' width='32' height='32'/></imagelayer>" : "",
                source ? 4 : 2, source ? 32 : 96,
                source ? "<object id='3' name='Decor' gid='1' x='64' y='64' width='32' height='32'/>" : ""), false);
        return map;
    }
}
