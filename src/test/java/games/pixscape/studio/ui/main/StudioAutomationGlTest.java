package games.pixscape.studio.ui.main;

import com.badlogic.gdx.scenes.scene2d.ui.Window;
import com.badlogic.gdx.utils.IntArray;
import games.pixscape.runtime.component.AnimationComponent;
import games.pixscape.runtime.component.LayerComponent;
import games.pixscape.runtime.component.TransformComponent;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.automation.StudioAutomation.Edit;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.automation.StudioAutomation.Page;
import games.pixscape.studio.automation.StudioAutomation.Position;
import games.pixscape.studio.automation.StudioAutomation.Read;
import games.pixscape.studio.component.LayerMetaComponent;
import games.pixscape.studio.history.HistoryManager;
import games.pixscape.studio.service.asset.AnimationImportService;
import games.pixscape.studio.service.asset.ImageImportService;
import games.pixscape.studio.service.asset.ImageImportSource;
import games.pixscape.studio.mcp.PublicationProbe;
import org.junit.Test;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

/** Opt-in test of the actual desktop commands and the active document router. */
public class StudioAutomationGlTest {
    private static final Page PAGE = new Page(0, 50);

    private static void dismissPlacementDialog(StudioApplicationAdapter app, String title) {
        Window found = null;
        for (var actor : app.getUiStage().getActors()) {
            if (actor instanceof Window window && window.isModal() && window.isVisible()) {
                assertNull(found);
                found = window;
            }
        }
        assertNotNull(found);
        assertEquals(title, found.getTitleLabel().getText().toString());
        found.remove();
    }

    @Test
    public void finalPublicationTurnRechecksMemberPoseWithoutRevisionChange() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("publication"));
            var inbox = directory.child("inbox");
            inbox.mkdirs();
            open(app, file);
            app.render();
            var editor = app.getCanvas().getEditorOps();
            int root = editor.createGameObject(50, 25);
            app.render();
            int member = editor.createGameObjectInGameObject(root);
            app.render();
            app.render();
            var context = app.getSceneEditorContext();
            var pose = context.world().getMapper(TransformComponent.class).get(member);
            long revision = context.historyManager().getMutationRevision();
            new PublicationProbe().check(app::automationSession, new ImageImportSource(inbox.file().toPath()),
                    () -> pose.x += 33);
            app.render();
            assertEquals(revision, context.historyManager().getMutationRevision());
            assertFalse(file.parent().child("gameobjects/Witness.gameobject").exists());
        });
    }

    @Test
    public void persistentImageImportKeepsSceneProofsAndManualHistoryAcrossRedo() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("import"));
            addImage(file.parent(), "existing", 16, 16);
            var inbox = directory.child("inbox");
            inbox.mkdirs();
            file.parent().child("orig/images/existing.png").copyTo(inbox.child("incoming.png"));
            var input = new ImageImportSource(inbox.file().toPath());
            open(app, file);
            app.render();
            var client = app.automationSession();
            var other = app.automationSession();
            var scene = client.scene(PAGE);
            String owner = scene.sceneRef();
            String layer = scene.activeLayer().layerRef();
            String old = client.assets(owner, PAGE).images().getFirst().assetRef();
            var context = app.getSceneEditorContext();
            var history = context.historyManager();
            app.getCanvas().getEditorOps().createStandaloneSprite("existing.png", 15, 20);
            app.render();
            var witness = client.scene(PAGE);
            var edit = new Edit(owner, layer, witness.revision(), new Position(100, 120));
            var placed = client.place(edit, old);
            app.render();
            var current = client.scene(PAGE);
            var initial = client.beginImport(owner, null);
            var approval = ImageImportService.preview(input, initial.snapshot(), "incoming.png", "new_stone");
            String token = (String) client.approveImport(owner, initial, approval).get("importToken");
            var foreign = other.scene(PAGE);
            assertThrows(Failure.class, () -> other.beginImport(foreign.sceneRef(), token));
            var request = client.beginImport(owner, token);
            assertThrows(Failure.class, () -> client.beginImport(owner, token));
            String ref;
            try (var staged = ImageImportService.stage(input, request.snapshot(), request.approval())) {
                ref = (String) client.publishImport(owner, request, staged).get("assetRef");
            }
            assertEquals(current, client.scene(PAGE));
            assertEquals(old, client.assets(owner, PAGE).images().getFirst().assetRef());
            assertEquals(ref, client.assets(owner, PAGE).images().getLast().assetRef());
            client.undo(owner, placed.revision(), placed.undoToken());
            app.render();
            assertTrue(history.canRedo());
            assertEquals(witness.sprites(), client.scene(PAGE).sprites());
            var previous = client.scene(PAGE);
            String manual = previous.sprites().getFirst().entityRef();
            client.delete(owner, manual, previous.revision(), true, null);
            var start = client.beginImport(owner, null);
            var second = ImageImportService.preview(input, start.snapshot(), "incoming.png", "another");
            String next = (String) client.approveImport(owner, start, second).get("importToken");
            var claim = client.beginImport(owner, next);
            try (var staged = ImageImportService.stage(input, claim.snapshot(), claim.approval())) {
                client.publishImport(owner, claim, staged);
            }
            assertEquals(previous, client.scene(PAGE));
            assertTrue(history.canRedo());
            assertTrue(history.isDirty());
            int active = context.selectionService().getActivelayerId();
            var meta = context.world().getMapper(LayerMetaComponent.class).get(active);
            meta.locked = true;
            var locked = new Edit(owner, layer, previous.revision(), edit.position());
            assertEquals("LAYER_LOCKED", assertThrows(Failure.class, () -> client.place(locked, ref)).getMessage());
            meta.locked = false;
            assertTrue(history.canRedo());
            client.delete(owner, manual, previous.revision(), false, java.util.List.of(manual));
            app.render();
            assertTrue(app.undoActiveDocument());
            app.render();
            assertEquals(witness.sprites(), client.scene(PAGE).sprites());
            assertEquals(3, client.assets(owner, PAGE).total());
        });
    }

    @Test
    public void catalogueUsesLiveUniqueSourcesAndSessionScopedHandles() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("catalogue"));
            var root = file.parent();
            int first = addImage(root, "first", 12, 12);
            int second = addImage(root, "second", 16, 16);
            addParticle(root, "effect", true);
            var db = AssetMetaDatabase.load(root.child("assets.json"));
            db.updateLogicalPath(first, "one/twin");
            db.updateLogicalPath(second, "two/twin");
            db.registerIfAbsent(AssetType.IMAGE, "spark", "orig/images/spark.png", AssetMeta.AssetScope.INTERNAL);
            AnimationAssetInspectorGlTest.animation(db, root, "actor");
            db.save(root.child("assets.json"));
            open(app, file);
            app.render();
            var client = app.automationSession();
            var scene = client.scene(PAGE);
            String owner = scene.sceneRef();
            var edit = new Edit(owner, scene.activeLayer().layerRef(), scene.revision(), new Position(12, 20));
            var all = client.placeableAssets(owner, null, PAGE);
            assertEquals(4, all.total());
            var entries = all.assets();
            assertEquals(java.util.List.of("twin", "twin", "actor", "effect"),
                    entries.stream().map(a -> a.name()).toList());
            String ref = entries.getFirst().assetRef();
            assertNotEquals(ref, entries.get(1).assetRef());
            assertEquals(ref, client.assets(owner, PAGE).images().getFirst().assetRef());
            assertEquals(entries.get(1), client.placeableAssets(owner, "IMAGE", new Page(1, 1)).assets().getFirst());
            assertEquals(1, client.placeableAssets(owner, "PARTICLE", new Page(1, 100)).total());
            assertTrue(client.placeableAssets(owner, null, new Page(Integer.MAX_VALUE, 100)).assets().isEmpty());
            assertEquals(all, client.placeableAssets(owner, null, PAGE));
            var other = app.automationSession();
            String foreign = other.scene(PAGE).sceneRef();
            String alien = other.placeableAssets(foreign, "IMAGE", PAGE).assets().getFirst().assetRef();
            for (String invalid : java.util.List.of(alien, "1", "orig/images/first.png", "twin")) {
                assertThrows(Failure.class, () -> client.place(edit, invalid));
            }
            var live = app.getSceneService().getAssetMetaDatabase();
            live.findById(first).scope = AssetMeta.AssetScope.INTERNAL;
            assertEquals(3, client.placeableAssets(owner, null, PAGE).total());
            assertEquals(1, client.assets(owner, PAGE).total());
            live.findById(first).scope = AssetMeta.AssetScope.USER;
            assertEquals(all, client.placeableAssets(owner, null, PAGE));
            live.updateLogicalPath(second, "two/alpha");
            assertThrows(Failure.class, () -> client.place(edit, entries.get(1).assetRef()));
            assertEquals("alpha", client.assets(owner, PAGE).images().getFirst().name());
            String renamed = client.assets(owner, PAGE).images().getFirst().assetRef();
            assertTrue(live.removeById(second));
            assertThrows(Failure.class, () -> client.place(edit, renamed));
            assertEquals(1, client.assets(owner, PAGE).total());
            live.replaceStateFrom(AssetMetaDatabase.load(root.child("assets.json")));
            assertEquals(2, client.assets(owner, PAGE).total());
            assertEquals("twin", client.assets(owner, PAGE).images().getLast().name());
            assertThrows(IllegalStateException.class, () -> live.updateSourceRelPath(first, "orig/images/second.png"));
            var restored = client.assets(owner, PAGE).images().getFirst().assetRef();
            assertNotEquals(ref, restored);
            live.updateSourceRelPath(first, "orig/images/unavailable.png");
            assertEquals(2, client.placeableAssets(owner, "IMAGE", PAGE).total());
            assertThrows(Failure.class, () -> client.place(edit, restored));
            live.updateSourceRelPath(first, "orig/images/first.png");
            assertNotEquals(ref, client.placeableAssets(owner, "IMAGE", PAGE).assets().getFirst().assetRef());
            assertThrows(Failure.class, () -> client.place(edit, ref));
            var beforeRemoval = client.placeableAssets(owner, null, PAGE);
            String current = beforeRemoval.assets().getFirst().assetRef();
            assertTrue(root.child("orig/images/first.png").delete());
            assertEquals(beforeRemoval, client.placeableAssets(owner, null, PAGE));
            assertEquals("MISSING_DEPENDENCY", assertThrows(Failure.class, () -> client.place(edit, current)).getMessage());
            dismissPlacementDialog(app, "Missing asset");
            assertEquals(scene, client.scene(PAGE));

            var next = project(app, directory.child("next"));
            assertEquals(first, addImage(next.parent(), "first", 12, 12));
            var otherDb = AssetMetaDatabase.load(next.parent().child("assets.json"));
            otherDb.updateLogicalPath(first, "one/twin");
            otherDb.save(next.parent().child("assets.json"));
            open(app, next);
            app.render();
            assertThrows(Failure.class, () -> client.placeableAssets(owner, null, PAGE));
            var nextScene = client.scene(PAGE);
            assertEquals(1, client.placeableAssets(nextScene.sceneRef(), null, PAGE).total());
            assertNotEquals(current, client.assets(nextScene.sceneRef(), PAGE).images().getFirst().assetRef());
            assertThrows(Failure.class, () -> client.place(new Edit(nextScene.sceneRef(), nextScene.activeLayer().layerRef(),
                    nextScene.revision(), edit.position()), current));
        });
    }

    @Test
    public void restoredAnimationReplacesNegativeManifestAndIgnoresNestedFolders() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("restore"));
            var root = file.parent();
            var db = AssetMetaDatabase.load(root.child("assets.json"));
            var actor = AnimationAssetInspectorGlTest.animation(db, root, "actor");
            db.save(root.child("assets.json"));
            open(app, file);
            app.render();
            var resolver = app.getCanvas().getAssetVisualResolver();
            var folder = root.child(actor.sourceRelPath());
            var hidden = directory.child("hidden");
            folder.moveTo(hidden);
            resolver.invalidateStandalone();
            assertEquals(0, resolver.standaloneAnimationFrameCount(actor.id()));
            hidden.moveTo(folder);
            folder.child("nested.png").mkdirs();
            assertTrue(app.getCanvas().getEditorOps().createAnimationSprite("actor", 20, 20) >= 0);
            assertEquals(4, resolver.standaloneAnimationFrameCount(actor.id()));
        });
    }

    @Test
    public void invalidEmitterNumberIsDiagnosedBeforeNativeAndMcpPlacement() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("emitter"));
            var root = file.parent();
            addParticle(root, "fire", true);
            open(app, file);
            app.render();
            var effect = root.child("orig/effects/fire.p");
            String original = effect.readString();
            var client = app.automationSession();
            var scene = client.scene(PAGE);
            var drop = new games.pixscape.studio.ui.asset.dnd.DragPayload();
            drop.path = "fire.p";
            var ref = client.placeableAssets(scene.sceneRef(), "PARTICLE", PAGE).assets().getFirst().assetRef();
            var edit = new Edit(scene.sceneRef(), scene.activeLayer().layerRef(), scene.revision(), new Position(20, 20));
            for (String malformed : java.util.List.of(
                    original.replaceFirst("min: [0-9]+", "min: invalid"),
                    original.replace("spriteMode: single", "spriteMode: invalid"),
                    original.replace("shape: point", "shape: invalid"),
                    original.replace("shape: point", "shape: ellipse\nedges: true\nside: invalid"))) {
                assertNotEquals(original, malformed);
                effect.writeString(malformed, false);
                app.getCanvas().handleEffectDrop(drop, 400, 300);
                dismissPlacementDialog(app, "Invalid asset");
                assertEquals("CREATION_FAILED", assertThrows(Failure.class, () -> client.place(edit, ref)).getMessage());
                dismissPlacementDialog(app, "Invalid asset");
                assertEquals(scene, client.scene(PAGE));
            }
            effect.writeString(original, false);
            var image = root.child("orig/images/spark.png");
            var sibling = root.child("orig/effects/spark.png");
            image.moveTo(sibling);
            assertFalse(image.exists());
            app.getCanvas().handleEffectDrop(drop, 400, 300);
            assertArrayEquals(sibling.readBytes(), image.readBytes());
            assertTrue(client.scene(PAGE).revision() > scene.revision());
        });
    }

    @Test
    public void typedDropsProtectUndoFromRefusalsAndIncompatibleChanges() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("typed"));
            var root = file.parent();
            addImage(root, "image", 18, 18);
            addParticle(root, "fire", true);
            var db = AssetMetaDatabase.load(root.child("assets.json"));
            db.registerIfAbsent(AssetType.IMAGE, "spark", "orig/images/spark.png", AssetMeta.AssetScope.INTERNAL);
            int actor = AnimationAssetInspectorGlTest.animation(db, root, "actor").id();
            db.save(root.child("assets.json"));
            open(app, file);
            app.render();
            var client = app.automationSession();
            var scene = client.scene(PAGE);
            String owner = scene.sceneRef();
            String layer = scene.activeLayer().layerRef();
            var context = app.getSceneEditorContext();
            var world = context.world();
            int active = context.selectionService().getActivelayerId();
            var entries = client.placeableAssets(owner, null, PAGE).assets();
            var image = entries.getFirst().assetRef();
            var anim = entries.get(1).assetRef();
            var effect = entries.getLast().assetRef();
            var start = new Edit(owner, layer, scene.revision(), new Position(352, 157));
            var meta = world.getMapper(LayerMetaComponent.class).get(active);
            meta.locked = true;
            assertEquals("LAYER_LOCKED", assertThrows(Failure.class, () -> client.place(start, image)).getMessage());
            meta.locked = false;
            var target = world.getMapper(LayerComponent.class).get(active);
            target.spatialEnabled = true;
            assertEquals("INCOMPATIBLE_LAYER", assertThrows(Failure.class, () -> client.place(start, anim)).getMessage());
            target.spatialEnabled = false;
            assertEquals(scene, client.scene(PAGE));
            var sprite = client.place(start, image);
            app.render();
            var next = new Edit(owner, layer, sprite.revision(), start.position());
            assertFalse(client.move(next, sprite.entityRef()).changed());
            var prior = client.scene(PAGE);
            assertEquals("STALE_REVISION", assertThrows(Failure.class, () -> client.place(start, effect)).getMessage());
            assertThrows(Failure.class, () -> client.create(next, anim));
            assertThrows(Failure.class, () -> client.create(next, effect));
            var animation = (AnimationAssetMeta) app.getSceneService().getAssetMeta(actor);
            var frame = root.child(animation.sourceRelPath()).child("frame0.png");
            byte[] original = frame.readBytes();
            frame.writeString("broken", false);
            assertEquals("CREATION_FAILED", assertThrows(Failure.class, () -> client.place(next, anim)).getMessage());
            dismissPlacementDialog(app, "Invalid asset");
            frame.writeBytes(original, false);
            animation.clips.get("idle").start = 4;
            assertEquals("CREATION_FAILED", assertThrows(Failure.class, () -> client.place(next, anim)).getMessage());
            dismissPlacementDialog(app, "Invalid asset");
            animation.clips.get("idle").start = 0;
            var spark = root.child("orig/images/spark.png");
            var duplicate = root.child("orig/effects/spark.png");
            spark.copyTo(duplicate);
            assertEquals("CREATION_FAILED", assertThrows(Failure.class, () -> client.place(next, effect)).getMessage());
            var particle = new games.pixscape.studio.ui.asset.dnd.DragPayload();
            particle.path = "fire.p";
            var atlasImage = root.child("atlases/input/scene1/spark.png");
            assertFalse(atlasImage.exists());
            spark.writeString("broken", false);
            app.getCanvas().handleEffectDrop(particle, 400, 300);
            dismissPlacementDialog(app, "Invalid asset");
            assertEquals("CREATION_FAILED", assertThrows(Failure.class, () -> client.place(next, effect)).getMessage());
            dismissPlacementDialog(app, "Invalid asset");
            assertEquals("broken", spark.readString());
            assertFalse(atlasImage.exists());
            assertTrue(spark.delete());
            app.getCanvas().handleEffectDrop(particle, 400, 300);
            dismissPlacementDialog(app, "Missing asset");
            assertEquals("MISSING_DEPENDENCY", assertThrows(Failure.class, () -> client.place(next, effect)).getMessage());
            dismissPlacementDialog(app, "Missing asset");
            assertFalse(spark.exists());
            assertFalse(atlasImage.exists());
            assertEquals(prior, client.scene(PAGE));
            if (java.io.File.separatorChar == '\\') {
                var emitter = root.child("orig/effects/fire.p");
                String saved = emitter.readString();
                emitter.writeString(saved.replace("spark.png", "Spark.png"), false);
                assertNotEquals(saved, emitter.readString());
                app.getCanvas().handleEffectDrop(particle, 400, 300);
                dismissPlacementDialog(app, "Missing asset");
                assertEquals("MISSING_DEPENDENCY", assertThrows(Failure.class, () -> client.place(next, effect)).getMessage());
                dismissPlacementDialog(app, "Missing asset");
                assertFalse(root.child("orig/images/Spark.png").exists());
                assertFalse(atlasImage.exists());
                assertEquals(prior, client.scene(PAGE));
                emitter.writeString(saved, false);
            }
            assertTrue(duplicate.delete());
            app.getCanvas().handleEffectDrop(particle, 400, 300);
            dismissPlacementDialog(app, "Missing asset");
            assertEquals(prior, client.scene(PAGE));
            assertEquals("MISSING_DEPENDENCY", assertThrows(Failure.class, () -> client.place(next, effect)).getMessage());
            dismissPlacementDialog(app, "Missing asset");
            root.child("orig/effects/fire.p").writeString("broken", false);
            var broken = client.placeableAssets(owner, "PARTICLE", PAGE).assets().getFirst().assetRef();
            assertThrows(Failure.class, () -> client.place(next, effect));
            dismissPlacementDialog(app, "Invalid asset");
            assertEquals("CREATION_FAILED", assertThrows(Failure.class, () -> client.place(next, broken)).getMessage());
            dismissPlacementDialog(app, "Invalid asset");
            assertEquals(prior, client.scene(PAGE));
            var removed = client.undo(owner, sprite.revision(), sprite.undoToken());
            app.render();
            var retry = new Edit(owner, layer, removed.revision(), start.position());
            assertThrows(Failure.class, () -> client.place(retry, broken));
            dismissPlacementDialog(app, "Invalid asset");
            assertTrue(context.historyManager().canRedo());
            assertTrue(app.redoActiveDocument());
            app.render();
            assertEquals(sprite.entityRef(), client.scene(PAGE).sprites().getFirst().entityRef());
            assertTrue(app.undoActiveDocument());
            app.render();
            var placed = client.place(new Edit(owner, layer, client.scene(PAGE).revision(), start.position()), anim);
            app.render();
            assertFalse(context.historyManager().canRedo());
            assertThrows(Failure.class, () -> client.entity(new Read(owner, null), sprite.entityRef()));
            assertThrows(Failure.class, () -> client.move(new Edit(owner, layer, placed.revision(), start.position()),
                    placed.entityRef()));
            int id = context.selectionService().getFirstSelectedEntityId();
            world.getMapper(AnimationComponent.class).get(id).fps = 21f;
            assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () ->
                    client.undo(owner, placed.revision(), placed.undoToken())).getMessage());
            assertEquals(21f, world.getMapper(AnimationComponent.class).get(id).fps, 0);
        });
    }

    @Test
    public void notificationFailureAfterRegistrationKeepsOneNativeUndoAndTheUnsavedWitness() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("late"));
            var root = file.parent();
            addImage(root, "image", 18, 18);
            addParticle(root, "fire", true);
            var db = AssetMetaDatabase.load(root.child("assets.json"));
            db.registerIfAbsent(AssetType.IMAGE, "spark", "orig/images/spark.png", AssetMeta.AssetScope.INTERNAL);
            db.save(root.child("assets.json"));
            open(app, file);
            app.render();
            var client = app.automationSession();
            app.getCanvas().getEditorOps().createStandaloneSprite("image.png", 30, 40);
            app.render();
            var witness = client.scene(PAGE);
            var owner = witness.sceneRef();
            var edit = new Edit(owner, witness.activeLayer().layerRef(), witness.revision(), new Position(100, 120));
            String ref = client.placeableAssets(owner, "PARTICLE", PAGE).assets().getFirst().assetRef();
            var history = app.getSceneEditorContext().historyManager();
            var listener = (HistoryManager.Listener) field(history, "listener");
            try {
                history.setListener((undo, redo, undoLabel, redoLabel, dirty) -> {
                    throw new IllegalStateException("late observer");
                });
                assertThrows(RuntimeException.class, () -> client.place(edit, ref));
            } finally {
                history.setListener(listener);
            }
            app.render();
            assertEquals(witness.revision() + 1, history.getMutationRevision());
            assertEquals(witness.cursor() + 1, history.getCursor());
            assertEquals(witness.entityTotal() + 1, client.scene(PAGE).entityTotal());
            assertTrue(app.undoActiveDocument());
            app.render();
            assertEquals(witness.sprites(), client.scene(PAGE).sprites());
            assertEquals(witness.entityTotal(), client.scene(PAGE).entityTotal());
            assertTrue(history.isDirty());
        });
    }

    @Test
    public void sessionWritesShareTheNativeHistoryAndCannotUndoManualEdits() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("automation"));
            addImage(file.parent(), "image", 80, 40);
            open(app, file);
            app.render();
            var studio = app.automationSession();
            var scene = studio.scene(PAGE);
            String owner = scene.sceneRef();
            String layer = scene.activeLayer().layerRef();
            var image = studio.assets(owner, PAGE).images().getFirst();
            assertEquals(0, studio.assets(owner, new Page(1, 1)).images().size());
            var start = new Position(200, 200);
            var creation = studio.create(new Edit(owner, layer, scene.revision(), start), image.assetRef());
            app.render();
            var created = studio.scene(PAGE);
            assertEquals(1, created.total());
            assertEquals(start, created.sprites().getFirst().position());
            assertTrue(created.dirty());
            var edit = new Edit(owner, layer, created.revision(), start);
            assertFalse(studio.move(edit, creation.entityRef()).changed());
            assertEquals(created, studio.scene(PAGE));
            var other = app.automationSession();
            var foreign = other.scene(PAGE);
            var foreignEdit = new Edit(foreign.sceneRef(), foreign.activeLayer().layerRef(), foreign.revision(), start);
            assertThrows(Failure.class, () -> other.move(foreignEdit, foreign.sprites().getFirst().entityRef()));
            var move = new Edit(owner, layer, created.revision(), new Position(328, 200));
            var moved = studio.move(move, creation.entityRef());
            app.render();
            assertEquals(move.position(), studio.scene(PAGE).sprites().getFirst().position());
            var read = new Read(owner, moved.revision());
            assertEquals(creation.entityRef(), studio.selection(read, PAGE).get("primaryRef"));
            assertEquals(moved.revision(), studio.entity(read, creation.entityRef()).get("revision"));
            assertEquals(moved.revision(), studio.captureRevision(read, app.getSceneEditorContext()));
            assertEquals(start, studio.undo(owner, moved.revision(), moved.undoToken()).position());
            app.render();
            assertTrue(app.undoActiveDocument());
            app.render();
            assertEquals(0, studio.scene(PAGE).total());
            assertFalse(studio.scene(PAGE).dirty());
            assertTrue(app.redoActiveDocument());
            app.render();
            var context = app.getSceneEditorContext();
            int id = context.selectionService().getFirstSelectedEntityId();
            var ops = app.getCanvas().getEditorOps();
            ops.applyTransform(IntArray.with(id), null, null, null, null, .3f, 2f, 3f, 5f, 6f);
            var second = studio.move(new Edit(owner, layer, studio.scene(PAGE).revision(), move.position()),
                    creation.entityRef());
            var pose = context.world().getMapper(TransformComponent.class).get(id);
            assertArrayEquals(new float[]{328, 200, .3f, 2, 3, 5, 6}, new float[]{pose.x, pose.y, pose.rotationRad,
                    pose.scaleX, pose.scaleY, pose.originX, pose.originY}, 0);
            ops.applyTransform(IntArray.with(id), 329f, null, null, null, null, null, null, null, null);
            var manual = studio.scene(PAGE);
            assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () ->
                    studio.undo(owner, manual.revision(), second.undoToken())).getMessage());
            assertEquals(manual, studio.scene(PAGE));
            assertTrue(app.undoActiveDocument());
            var restored = studio.scene(PAGE);
            assertEquals(second.position(), restored.sprites().getFirst().position());
            assertEquals("UNDO_CONFLICT", assertThrows(Failure.class, () ->
                    studio.undo(owner, restored.revision(), second.undoToken())).getMessage());
        });
    }

    @Test
    public void anIdenticalRegistryRestoreInvalidatesStagedFrameOwnersBeforePublication() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("frames"));
            addImage(file.parent(), "frame", 16, 16);
            file.parent().child("orig/animations").mkdirs();
            var inbox = directory.child("inbox");
            inbox.mkdirs();
            var input = new ImageImportSource(inbox.file().toPath());
            open(app, file);
            app.render();
            var studio = app.automationSession();
            String scene = studio.scene(PAGE).sceneRef();
            String ref = studio.assets(scene, PAGE).images().getFirst().assetRef();
            var preview = studio.beginAnimation(scene, java.util.List.of(ref, ref));
            var spec = new AnimationImportService.Spec("Repeat", null, preview.ids(), 12, null, null);
            var approval = AnimationImportService.preview(input, preview.snapshot(), spec);
            var token = studio.approveAnimation(scene, preview, approval);
            var request = studio.consumeAnimation(scene, token);
            var registry = app.getSceneService().getAssetMetaDatabase();
            String snapshot = registry.toSnapshotJson();
            var saved = file.parent().child("assets.json");
            byte[] original = saved.readBytes();
            try (var staged = AnimationImportService.stage(input, request.snapshot(), request.approval())) {
                registry.replaceStateFrom(AssetMetaDatabase.fromSnapshotJson(snapshot));
                assertEquals("CATALOG_CHANGED", assertThrows(Failure.class,
                        () -> studio.publishAnimation(scene, request, staged)).getMessage());
            }
            assertEquals(snapshot, registry.toSnapshotJson());
            assertArrayEquals(original, saved.readBytes());
            assertEquals(0, file.parent().child("orig/animations").list().length);
        });
    }

    @Test
    public void missingSourcePreservesUnsavedSelectionAndRedoUntilTheFileReturns() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("logical"));
            addImage(file.parent(), "image", 16, 16);
            open(app, file);
            app.render();
            var studio = app.automationSession();
            var first = studio.scene(PAGE);
            String owner = first.sceneRef();
            String layer = first.activeLayer().layerRef();
            String ref = studio.assets(owner, PAGE).images().getFirst().assetRef();
            var created = studio.create(new Edit(owner, layer, first.revision(), new Position(50, 50)), ref);
            app.render();
            var moved = studio.move(new Edit(owner, layer, created.revision(), new Position(100, 100)), created.entityRef());
            studio.undo(owner, moved.revision(), moved.undoToken());
            app.render();
            var before = studio.scene(PAGE);
            studio.select(owner, before.revision(), java.util.List.of(created.entityRef()));
            var context = app.getSceneEditorContext();
            int selected = context.selectionService().getFirstSelectedEntityId();
            assertTrue(selected >= 0);
            var history = context.historyManager();
            int cursor = history.getCursor();
            assertTrue(history.isDirty());
            assertTrue(history.canRedo());
            var image = file.parent().child("orig/images/image.png");
            byte[] original = image.readBytes();
            assertTrue(image.delete());

            var sprite = new games.pixscape.studio.ui.asset.dnd.DragPayload();
            sprite.path = "image.png";
            app.getCanvas().handleImageFileDrop(sprite, 400, 300);
            dismissPlacementDialog(app, "Missing asset");
            var edit = new Edit(owner, layer, before.revision(), new Position(120, 120));
            assertEquals(ref, studio.placeableAssets(owner, null, PAGE).assets().getFirst().assetRef());
            assertEquals("MISSING_DEPENDENCY", assertThrows(Failure.class, () -> studio.place(edit, ref)).getMessage());
            dismissPlacementDialog(app, "Missing asset");

            assertEquals(before, studio.scene(PAGE));
            assertTrue(context.selectionService().isOnlySelected(selected));
            assertEquals(cursor, history.getCursor());
            assertTrue(history.isDirty());
            assertTrue(history.canRedo());
            image.writeBytes(original, false);
            assertTrue(app.redoActiveDocument());
            app.render();
            var current = studio.scene(PAGE);
            assertTrue(studio.place(new Edit(owner, layer, current.revision(), edit.position()), ref).changed());
        });
    }

    @Test
    public void modalMissingImageAndRecycledEntityAreRejected() throws Exception {
        withStudio(800, (app, directory) -> {
            var file = project(app, directory.child("validation"));
            addImage(file.parent(), "a", 16, 16);
            addImage(file.parent(), "b", 32, 32);
            open(app, file);
            app.render();
            var studio = app.automationSession();
            var scene = studio.scene(PAGE);
            String owner = scene.sceneRef();
            String layer = scene.activeLayer().layerRef();
            var images = studio.assets(owner, PAGE).images();
            var edit = new Edit(owner, layer, scene.revision(), new Position(10, 10));
            var dialog = new Window("Busy", com.kotcrab.vis.ui.VisUI.getSkin());
            dialog.setModal(true);
            app.getUiStage().addActor(dialog);
            assertEquals("BUSY", assertThrows(Failure.class, () -> studio.create(edit, images.getFirst().assetRef()))
                    .getMessage());
            assertEquals("BUSY", assertThrows(Failure.class, () ->
                    studio.select(owner, scene.revision(), java.util.List.of())).getMessage());
            assertEquals("BUSY", assertThrows(Failure.class, () -> studio.place(edit, images.getFirst().assetRef()))
                    .getMessage());
            dialog.remove();
            var text = new com.kotcrab.vis.ui.widget.VisTextField("Editing");
            app.getUiStage().addActor(text);
            app.getUiStage().setKeyboardFocus(text);
            assertEquals("BUSY", assertThrows(Failure.class, () ->
                    studio.select(owner, scene.revision(), java.util.List.of())).getMessage());
            assertEquals("BUSY", assertThrows(Failure.class, () ->
                    studio.setProperties(owner, "ref", scene.revision(), java.util.Map.of("visible", false))).getMessage());
            text.remove();
            var missing = file.parent().child("orig/images/a.png");
            byte[] original = missing.readBytes();
            assertTrue(missing.delete());
            assertEquals(images, studio.assets(owner, PAGE).images());
            assertEquals("MISSING_DEPENDENCY", assertThrows(Failure.class,
                    () -> studio.create(edit, images.getFirst().assetRef())).getMessage());
            dismissPlacementDialog(app, "Missing asset");
            assertEquals(scene, studio.scene(PAGE));
            var created = studio.create(edit, images.getLast().assetRef());
            app.render();
            var detail = (java.util.Map<?, ?>) studio.entity(new Read(owner, null), created.entityRef()).get("entity");
            assertEquals(images.getLast().assetRef(), detail.get("assetRef"));
            missing.writeBytes(original, false);
            assertEquals(images, studio.assets(owner, PAGE).images());
            assertFalse(studio.undo(owner, created.revision(), created.undoToken()).exists());
            app.render();
            app.getCanvas().getEditorOps().createStandaloneSprite("b.png", 30, 40);
            app.render();
            var manual = studio.scene(PAGE);
            assertNotEquals(created.entityRef(), manual.sprites().getFirst().entityRef());
            var attempt = new Edit(owner, layer, manual.revision(), edit.position());
            assertThrows(Failure.class, () -> studio.move(attempt, created.entityRef()));
            assertEquals(manual, studio.scene(PAGE));
            var read = new Read(owner, null);
            assertThrows(Failure.class, () -> studio.entity(read, created.entityRef()));
            String existing = manual.sprites().getFirst().entityRef();
            studio.entity(read, existing);
            assertThrows(Failure.class, () -> studio.move(attempt, existing));
            var replacement = project(app, directory.child("replacement"));
            open(app, replacement);
            app.render();
            assertThrows(Failure.class, () -> studio.captureRevision(read, app.getSceneEditorContext()));
            assertThrows(Failure.class, () -> studio.entity(read, existing));
            assertThrows(Failure.class, () -> studio.editableProperties(read, existing));
            assertThrows(Failure.class, () -> studio.select(owner, manual.revision(), java.util.List.of(existing)));
            assertThrows(Failure.class, () -> studio.setProperties(owner, existing, manual.revision(),
                    java.util.Map.of("visible", false)));
            assertNotEquals(owner, studio.scene(PAGE).sceneRef());
        });
    }
}
