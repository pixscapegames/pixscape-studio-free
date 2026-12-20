package games.pixscape.studio.ui.main;

import com.badlogic.gdx.Input;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.ui.ScrollPane;
import games.pixscape.runtime.component.*;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.history.commands.ItemMovePreparation;
import games.pixscape.studio.ui.tree.EntityNode;
import games.pixscape.studio.ui.tree.IdVisTree;
import org.junit.Test;

import java.util.List;

import static games.pixscape.studio.ui.main.ResourceAssetInspectorGlTest.*;
import static org.junit.Assert.*;

/**
 * Actual Studio/Stage gestures, separate from visual inspection of captured frames.
 */
public class ItemsPanelDragGlTest {
    @Test
    public void tileLayerCanBeDraggedBetweenMapsThenEditedAfterDeletingGround() throws Exception {
        withStudio(900, (studio, temporary) -> {
            open(studio, project(studio, temporary.child("tiled-transfer")));
            var context = studio.getSceneEditorContext();
            var world = context.world();
            var layers = context.layerService();
            var history = context.historyManager();
            int ground = layers.getLayerEntity(0);
            int middleOne = layers.getLayerEntity(layers.addLayerTop("middle-one"));
            int middleTwo = layers.getLayerEntity(layers.addLayerTop("middle-two"));
            int tilesLayer = layers.getLayerEntity(layers.addLayerTop("tiles"));
            var created = new java.util.concurrent.atomic.AtomicInteger(-1);
            history.execute(new games.pixscape.studio.history.commands.AddTiledMapCommand(layers, ground,
                    12, 8, games.pixscape.runtime.tiled.TiledProjection.ORTHO, 16, 16, 16, created::set));
            int source = created.get();
            int fromStable = world.getMapper(GameObjectMemberComponent.class).get(source).parentStableId;
            int from = context.identityRegistry().findByStableId(fromStable);
            history.execute(new games.pixscape.studio.history.commands.AddTiledMapCommand(layers, tilesLayer,
                    12, 8, games.pixscape.runtime.tiled.TiledProjection.ORTHO, 16, 16, 16, created::set));
            int toStable = world.getMapper(GameObjectMemberComponent.class).get(created.get()).parentStableId;
            int to = context.identityRegistry().findByStableId(toStable);
            settle(studio);
            tree(studio).findNode(from).setExpanded(true);
            tree(studio).findNode(to).setExpanded(true);
            settle(studio);
            assertTrue(tree(studio).findNode(from).getLabel().getText().toString().endsWith("(12x8)"));
            assertFalse(tree(studio).findNode(source).getLabel().getText().toString().contains("12x8"));

            int cursor = history.getCursor();
            Vector2 mapDestination = point(studio, tree(studio).findNode(middleOne), .5f);
            begin(studio, from, mapDestination);
            assertEquals(context.identityRegistry().getStableId(middleOne), plan(studio).destination().layerStableId());
            assertSame(tree(studio).findNode(middleOne), previewParent(studio));
            release(studio, mapDestination);
            assertEquals(middleOne, layers.getEffectiveLayerEntity(source));
            assertEquals(fromStable, parent(studio, source));
            history.undo();
            settle(studio);
            assertEquals(ground, layers.getEffectiveLayerEntity(source));
            assertEquals(cursor, history.getCursor());
            history.redo();
            settle(studio);
            assertEquals(middleOne, layers.getEffectiveLayerEntity(source));
            history.undo();
            settle(studio);
            assertEquals(ground, layers.getEffectiveLayerEntity(source));
            assertEquals(cursor, history.getCursor());
            Vector2 end = point(studio, tree(studio).findNode(to), .5f);
            world.getMapper(TiledMapComponent.class).get(to).width++;
            begin(studio, source, end);
            assertNull("Incompatible map must refuse the drop", plan(studio));
            release(studio, end);
            assertEquals(cursor, history.getCursor());
            assertEquals(fromStable, parent(studio, source));
            world.getMapper(TiledMapComponent.class).get(to).width--;
            end = point(studio, tree(studio).findNode(to), .5f);
            begin(studio, source, end);
            assertNotNull(plan(studio));
            studio.getUiStage().keyDown(Input.Keys.ESCAPE);
            release(studio, end);
            assertEquals(cursor, history.getCursor());
            assertEquals(fromStable, parent(studio, source));
            end = point(studio, tree(studio).findNode(to), .5f);
            begin(studio, source, point(studio, tree(studio).findNode(middleOne), .5f));
            settle(studio);
            assertNotNull("Crossing an incompatible scene layer must keep the drag active",
                    field(field(studio.getItemTreePanel(), "itemMoves"), "document"));
            drag(studio, point(studio, tree(studio).findNode(middleTwo), .5f));
            settle(studio);
            assertNotNull("Crossing a second scene layer must keep the drag active",
                    field(field(studio.getItemTreePanel(), "itemMoves"), "document"));
            drag(studio, end);
            assertNotNull("Map center-drop must prepare a tile-layer transfer", plan(studio));
            assertSame(tree(studio).findNode(to), previewParent(studio));
            release(studio, end);
            assertEquals(cursor + 1, history.getCursor());
            assertEquals(toStable, parent(studio, source));
            assertSame(tree(studio).findNode(to), tree(studio).findNode(source).getParent());
            for (int cycle = 0; cycle < 3; cycle++) {
                history.undo();
                settle(studio);
                assertEquals(fromStable, parent(studio, source));
                history.redo();
                settle(studio);
                assertEquals(toStable, parent(studio, source));
            }
            click(studio, source);
            assertEquals(tilesLayer, context.selectionService().getActivelayerId());
            assertEquals(source, context.selectionService().getTiledMapEditingTargetEntityId());
            history.execute(new games.pixscape.studio.history.commands.DeleteLayerCommand(layers, ground, null));
            settle(studio);
            assertEquals(-1, context.identityRegistry().findByStableId(fromStable));
            assertNotNull(tree(studio).findNode(source));
            click(studio, source);
            assertEquals(source, context.selectionService().getTiledMapEditingTargetEntityId());
            assertEquals(tilesLayer, context.selectionService().getActivelayerId());

            var saved = temporary.child("merged-scene.json");
            games.pixscape.studio.service.SceneService.saveScene(world, saved, false);
            var loaded = new com.artemis.World(new com.artemis.WorldConfiguration()
                    .setSystem(new com.artemis.managers.WorldSerializationManager()));
            try {
                var identities = new games.pixscape.runtime.service.IdentityRegistry();
                identities.bind(loaded, games.pixscape.studio.configuration.ProjectConfig.getInstance().getCurrentSceneMeta());
                games.pixscape.runtime.loading.SceneLoader.loadScene(loaded, saved, false,
                        games.pixscape.studio.configuration.ProjectConfig.getInstance().getCurrentSceneMeta());
                loaded.process();
                int restored = identities.findByStableId(context.identityRegistry().getStableId(source));
                assertTrue(restored >= 0);
                assertEquals(toStable, loaded.getMapper(GameObjectMemberComponent.class).get(restored).parentStableId);
                assertEquals(-1, identities.findByStableId(fromStable));
            } finally {
                loaded.dispose();
            }
        });
    }

    @Test
    public void repeatedSubtreeRestoreKeepsPublishedChildrenAndTreeRows() throws Exception {
        withStudio(900, (studio, temporary) -> {
            var projectFile = project(studio, temporary.child("subtree-restore"));
            addImage(projectFile.parent(), "hero", 80, 60);
            open(studio, projectFile);
            var context = studio.getSceneEditorContext();
            var world = context.world();
            var ops = studio.getCanvas().getEditorOps();
            int root = ops.createGameObject(0, 0);
            int child = ops.createStandaloneSprite("hero.png", 50, 20, "child");
            int sibling = ops.createStandaloneSprite("hero.png", -50, 20, "sibling");
            world.getMapper(LayerComponent.class).get(context.layerService().getLayerEntity(0)).spatialEnabled = true;
            settle(studio);
            for (int entity : new int[]{root, child}) {
                context.historyManager().execute(new games.pixscape.studio.history.commands.ToggleSpatialActorCommand(
                        world, context.historyManager().historyIds(), entity, true, true,
                        new games.pixscape.runtime.component.spatial.SpatialFootprintComponent()));
            }
            settle(studio);
            for (int entity : new int[]{child, sibling}) {
                context.historyManager().execute(new games.pixscape.studio.history.commands.AddEntityToGameObjectCommand(
                        world, context.historyManager().historyIds(), context.identityRegistry(), entity, root, 0));
                settle(studio);
            }
            int rootStable = context.identityRegistry().getStableId(root);
            int childStable = context.identityRegistry().getStableId(child);
            int siblingStable = context.identityRegistry().getStableId(sibling);
            ops.deleteEntities(com.badlogic.gdx.utils.IntArray.with(root));
            settle(studio);
            for (int cycle = 0; cycle < 4; cycle++) {
                context.historyManager().undo();
                settle(studio);
                int restoredRoot = context.identityRegistry().findByStableId(rootStable);
                int restoredChild = context.identityRegistry().findByStableId(childStable);
                int restoredSibling = context.identityRegistry().findByStableId(siblingStable);
                var topology = world.getSystem(games.pixscape.runtime.system.GameObjectHierarchySystem.class).topology();
                assertEquals("Published parent at cycle " + cycle, restoredRoot, topology.parentEntityId[restoredChild]);
                assertEquals(restoredRoot, topology.parentEntityId[restoredSibling]);
                assertNotNull("Child tree row at cycle " + cycle, tree(studio).findNode(restoredChild));
                assertNotNull("Sibling tree row at cycle " + cycle, tree(studio).findNode(restoredSibling));
                assertNotNull(tree(studio).findFootprintNode(restoredRoot));
                assertNotNull(tree(studio).findFootprintNode(restoredChild));
                assertNull(tree(studio).findFootprintNode(restoredSibling));
                context.historyManager().redo();
                settle(studio);
            }
        });
    }

    @Test
    public void spatialLabelsFollowInspectorHistoryHierarchyAndScenePersistence() throws Exception {
        withStudio(900, (studio, temporary) -> {
            var projectFile = project(studio, temporary.child("spatial-labels"));
            var config = games.pixscape.studio.configuration.ProjectConfig.ProjectIO.loadProject(projectFile);
            config.getCurrentSceneMeta().physicsEnabled = true;
            config.getCurrentSceneMeta().gravityY = 0;
            games.pixscape.studio.configuration.ProjectConfig.ProjectIO.saveProject(config, projectFile);
            addImage(projectFile.parent(), "hero", 80, 60);
            open(studio, projectFile);
            var context = studio.getSceneEditorContext();
            var world = context.world();
            var history = context.historyManager();
            var ops = studio.getCanvas().getEditorOps();
            int actorLayer = context.layerService().getFirstLayerEntity();
            history.execute(new games.pixscape.studio.history.commands.ToggleSpatialActorLayerCommand(
                    world, history.historyIds(), context.layerService(), actorLayer, true));
            int hero = ops.createStandaloneSprite("hero.png", -160, 30, "hero");
            int child = ops.createStandaloneSprite("hero.png", -60, 30, "child");
            int bodyOnly = ops.createStandaloneSprite("hero.png", 60, 30, "body only");
            for (int entity : new int[]{hero, bodyOnly}) {
                history.execute(new games.pixscape.studio.history.commands.AddPhysicsBodyCommand(world,
                        history.historyIds(), studio.getCanvas().getPhysicsService(), entity,
                        games.pixscape.runtime.component.physics.PhysicsBodyComponent.DYNAMIC, true));
            }
            settle(studio);
            assertEquals("hero", tree(studio).findNode(hero).getLabel().getText().toString());
            assertEquals("body only", tree(studio).findNode(bodyOnly).getLabel().getText().toString());
            click(studio, hero);
            settle(studio);
            var properties = field(field(studio, "propertiesPanel"), "entityProperties");
            var spatialPanel = (games.pixscape.studio.ui.property.entityproperties.SpatialActorPanel) field(properties, "spatialPanel");
            assertNull(spatialPanel.activationRejection());
            spatialPanel.addFootprint(); // Exercise the Inspector's real command listener.
            settle(studio);
            assertEquals("hero (spatial)", tree(studio).findNode(hero).getLabel().getText().toString());
            assertEquals("Dynamic body", tree(studio).findBodyNode(hero).getLabel().getText().toString());
            assertNotNull(tree(studio).findFootprintNode(hero));
            tree(studio).findNode(hero).setExpanded(true);
            settle(studio);
            Vector2 footprintPoint = point(studio, tree(studio).findFootprintNode(hero), .5f);
            down(studio, footprintPoint);
            release(studio, footprintPoint);
            settle(studio);
            assertEquals(hero, context.selectionService().getInspectedFootprintOwner());
            assertTrue("Component inspection must not select an entity for generic commands",
                    context.selectionService().getSelectionSnapshot().isEmpty());
            assertFalse(studio.getCanvas().getClipboardService().copySelection());
            assertFalse(studio.getCanvas().getClipboardService().cutSelection());
            int cursorBeforeDrag = history.getCursor();
            footprintPoint = point(studio, tree(studio).findFootprintNode(hero), .5f);
            down(studio, footprintPoint);
            drag(studio, new Vector2(footprintPoint.x + 30, footprintPoint.y));
            release(studio, new Vector2(footprintPoint.x + 30, footprintPoint.y));
            settle(studio);
            assertEquals(cursorBeforeDrag, history.getCursor());
            assertTrue(world.getEntityManager().isActive(hero));
            click(studio, hero);
            settle(studio);
            history.undo();
            settle(studio);
            assertEquals("hero", tree(studio).findNode(hero).getLabel().getText().toString());
            history.redo();
            settle(studio);
            assertEquals("hero (spatial)", tree(studio).findNode(hero).getLabel().getText().toString());
            ((games.pixscape.studio.ui.property.entityproperties.EntityProperties) properties).findActor("remove-spatial").fire(new com.badlogic.gdx.scenes.scene2d.utils.ChangeListener.ChangeEvent());
            var removalDialog = ((games.pixscape.studio.ui.property.entityproperties.EntityProperties) properties).getStage().getRoot()
                    .<games.pixscape.studio.ui.modal.StudioDialog>findActor("remove-spatial-dialog");
            removalDialog.getButtonsTable().getChildren().get(1).fire(new com.badlogic.gdx.scenes.scene2d.utils.ChangeListener.ChangeEvent());
            // Complete Scene2D's defined fade/removal lifecycle before finding another same-named dialog.
            studio.getUiStage().act(com.kotcrab.vis.ui.widget.VisDialog.FADE_TIME);
            studio.getUiStage().act(0);
            studio.getUiStage().act(0);
            assertNull(removalDialog.getStage());
            settle(studio);
            assertEquals("hero", tree(studio).findNode(hero).getLabel().getText().toString());
            history.undo();
            settle(studio);

            history.execute(new games.pixscape.studio.history.commands.AddEntityToGameObjectCommand(
                    world, history.historyIds(), context.identityRegistry(), child, hero, 0));
            settle(studio);
            assertTrue(world.getMapper(GameObjectComponent.class).has(hero));
            assertEquals("hero (spatial)", tree(studio).findNode(hero).getLabel().getText().toString());
            assertEquals("child (spatial)", tree(studio).findNode(child).getLabel().getText().toString());
            assertNull("Inherited footprints have no duplicate component row", tree(studio).findFootprintNode(child));
            var inheritedChildNode = tree(studio).findNode(child);
            ((games.pixscape.studio.ui.property.entityproperties.EntityProperties) properties).findActor("remove-spatial").fire(new com.badlogic.gdx.scenes.scene2d.utils.ChangeListener.ChangeEvent());
            removalDialog = ((games.pixscape.studio.ui.property.entityproperties.EntityProperties) properties).getStage().getRoot()
                    .<games.pixscape.studio.ui.modal.StudioDialog>findActor("remove-spatial-dialog");
            removalDialog.getButtonsTable().getChildren().get(1).fire(new com.badlogic.gdx.scenes.scene2d.utils.ChangeListener.ChangeEvent());
            // Complete Scene2D's defined fade/removal lifecycle before finding another same-named dialog.
            studio.getUiStage().act(com.kotcrab.vis.ui.widget.VisDialog.FADE_TIME);
            studio.getUiStage().act(0);
            studio.getUiStage().act(0);
            assertNull(removalDialog.getStage());
            settle(studio);
            assertSame("Footprint changes refresh labels without rebuilding the tree",
                    inheritedChildNode, tree(studio).findNode(child));
            assertEquals("child", inheritedChildNode.getLabel().getText().toString());
            history.undo();
            settle(studio);
            assertEquals("child (spatial)", inheritedChildNode.getLabel().getText().toString());
            history.redo();
            settle(studio);
            assertEquals("child", inheritedChildNode.getLabel().getText().toString());
            history.undo();
            settle(studio);
            tree(studio).findNode(hero).setExpanded(true);
            settle(studio);
            click(studio, child);
            settle(studio);
            properties = field(field(studio, "propertiesPanel"), "entityProperties");
            spatialPanel = (games.pixscape.studio.ui.property.entityproperties.SpatialActorPanel) field(properties, "spatialPanel");
            assertNotNull(spatialPanel.activationRejection());
            var inheritedToggle = spatialPanel.<com.kotcrab.vis.ui.widget.VisCheckBox>findActor("spatial-inherited-footprint");
            assertTrue(inheritedToggle.isChecked());
            inheritedToggle.setChecked(false);
            settle(studio);
            assertEquals("child (spatial)", tree(studio).findNode(child).getLabel().getText().toString());
            history.execute(new games.pixscape.studio.history.commands.ToggleSpatialActorLayerCommand(
                    world, history.historyIds(), context.layerService(), actorLayer, false));
            for (int cycle = 0; cycle < 3; cycle++) {
                settle(studio);
                assertNull(tree(studio).findFootprintNode(hero));
                assertNull(tree(studio).findFootprintNode(child));
                assertEquals("hero", tree(studio).findNode(hero).getLabel().getText().toString());
                assertEquals("child", tree(studio).findNode(child).getLabel().getText().toString());
                assertEquals("Dynamic body", tree(studio).findBodyNode(hero).getLabel().getText().toString());
                assertFalse(((Actor) field(properties, "spatialSection")).isVisible());
                history.undo();
                settle(studio);
                assertNotNull(tree(studio).findFootprintNode(hero));
                assertNotNull(tree(studio).findFootprintNode(child));
                assertEquals("hero (spatial)", tree(studio).findNode(hero).getLabel().getText().toString());
                assertEquals("child (spatial)", tree(studio).findNode(child).getLabel().getText().toString());
                assertTrue(((Actor) field(properties, "spatialSection")).isVisible());
                if (cycle < 2) {
                    history.redo();
                }
            }
            click(studio, hero);
            settle(studio);
            properties = field(field(studio, "propertiesPanel"), "entityProperties");
            var name = (games.pixscape.studio.ui.widget.SimpleTextField) field(properties, "entityName");
            assertEquals("hero", name.getText());
            var originalNode = tree(studio).findNode(hero);
            name.setText("renamed hero");
            name.commit();
            EventFlow.i().flush();
            studio.getItemTreePanel().updateIfDirty();
            assertSame("Renaming only updates the label", originalNode, tree(studio).findNode(hero));
            assertEquals("renamed hero (spatial)", originalNode.getLabel().getText().toString());
            assertEquals("renamed hero", world.getMapper(PixscapeIdentityComponent.class).get(hero).name);
            history.undo();
            settle(studio);
            assertEquals("hero (spatial)", tree(studio).findNode(hero).getLabel().getText().toString());
            history.redo();
            settle(studio);
            screenshot(studio, "items-spatial-labels");
            int heroStable = context.identityRegistry().getStableId(hero);
            int childStable = context.identityRegistry().getStableId(child);
            var sceneFile = projectFile.parent().child("scenes/" + context.sceneMeta().getFile());
            games.pixscape.studio.service.SceneService.saveScene(world, sceneFile, false);
            assertFalse("Decoration must never be serialized", sceneFile.readString().contains(" (spatial)"));
            games.pixscape.studio.configuration.ProjectConfig.ProjectIO.saveProject(
                    games.pixscape.studio.configuration.ProjectConfig.getInstance(), projectFile);
            open(studio, projectFile);
            settle(studio);
            var restored = studio.getSceneEditorContext();
            int restoredHero = restored.identityRegistry().findByStableId(heroStable);
            int restoredChild = restored.identityRegistry().findByStableId(childStable);
            assertEquals("renamed hero", restored.world().getMapper(PixscapeIdentityComponent.class).get(restoredHero).name);
            assertEquals("renamed hero (spatial)", tree(studio).findNode(restoredHero).getLabel().getText().toString());
            assertEquals("child (spatial)", tree(studio).findNode(restoredChild).getLabel().getText().toString());
            tree(studio).findNode(restoredHero).setExpanded(true);
            click(studio, restoredHero);
            settle(studio);
            screenshot(studio, "items-spatial-labels-reloaded");
        });
    }

    @Test
    public void multipleGhostsCrossAnInformativeRowBeforeChangingParent() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("continuous-preview")));
            var context = studio.getSceneEditorContext();
            int lantern = item(studio, "Lantern", 50);
            int rope = item(studio, "Rope", 40);
            int cart = item(studio, "Cart", 30);
            int gate = item(studio, "Gate", 20);
            int chest = item(studio, "Chest", 10);
            context.world().getMapper(games.pixscape.runtime.component.physics.PhysicsBodyComponent.class).create(gate);
            settle(studio);
            var tree = tree(studio);
            tree.findNode(gate).setExpanded(true);
            tree.getSelection().clear();
            tree.getSelection().addAll(com.badlogic.gdx.utils.Array.with(tree.findNode(lantern), tree.findNode(rope)));
            settle(studio);
            int cursor = context.historyManager().getCursor();
            begin(studio, lantern, point(studio, tree.findNode(cart), .5f));
            assertEquals(context.identityRegistry().getStableId(cart), plan(studio).destination().parentStableId());
            var projection = field(tree, "preview");
            var first = plan(studio);
            assertSame(tree.findNode(cart), previewParent(studio));
            assertEquals(List.of(context.identityRegistry().getStableId(rope),
                    context.identityRegistry().getStableId(lantern)), first.sources());
            assertEquals(false, field(tree, "muted"));
            screenshot(studio, "dnd-1-cart");
            int accent = parentAccent(studio);
            assertTrue("The parent stripe must be visible", accent > 80);
            Actor column = (Actor) field(studio.getItemTreePanel(), "visibilityColumn");
            Vector2 gutter = studio.getUiStage().stageToScreenCoordinates(column.localToStageCoordinates(new Vector2(8, 0)));
            Vector2 ghost = ghostPoint(studio, tree.findNode(rope), .5f);
            drag(studio, gutter.set(gutter.x, ghost.y));
            assertSame(projection, field(tree, "preview"));
            assertEquals(true, field(tree, "muted"));
            assertNull(plan(studio));
            drag(studio, ghost);
            assertSame(first, plan(studio));
            assertEquals(false, field(tree, "muted"));
            Vector2 forbidden = displayedPoint(studio, tree.findBodyNode(gate), .5f);
            drag(studio, forbidden);
            assertNull(plan(studio));
            assertSame(projection, field(tree, "preview"));
            assertSame(tree.findNode(cart), previewParent(studio));
            assertEquals(true, field(tree, "muted"));
            screenshot(studio, "dnd-2-refused");
            int mutedAccent = parentAccent(studio);
            assertTrue("A refusal must dim the stripe without removing it", mutedAccent > 0 && mutedAccent < accent);
            drag(studio, displayedPoint(studio, tree.findNode(cart), .5f));
            assertSame(first, plan(studio));
            assertSame(projection, field(tree, "preview"));
            assertSame(tree.findNode(cart), previewParent(studio));
            assertEquals(false, field(tree, "muted"));
            drag(studio, forbidden);
            assertNull(plan(studio));
            Vector2 destination = displayedPoint(studio, tree.findNode(chest), .5f);
            drag(studio, destination);
            assertEquals(context.identityRegistry().getStableId(chest), plan(studio).destination().parentStableId());
            assertSame(tree.findNode(chest), previewParent(studio));
            assertEquals(false, field(tree, "muted"));
            screenshot(studio, "dnd-3-chest");
            assertEquals(cursor, context.historyManager().getCursor());
            release(studio, destination);
            assertNull(previewParent(studio));
            assertEquals(cursor + 1, context.historyManager().getCursor());
            assertEquals(context.identityRegistry().getStableId(chest), parent(studio, lantern));
            assertEquals(parent(studio, lantern), parent(studio, rope));
            assertSame(tree.findNode(rope), tree.findNode(chest).getChildren().first());
            assertSame(tree.findNode(lantern), tree.findNode(chest).getChildren().peek());
            context.historyManager().undo();
            settle(studio);
            assertEquals(0, parent(studio, lantern));
            assertEquals(0, parent(studio, rope));
            context.historyManager().redo();
            settle(studio);
            assertEquals(context.identityRegistry().getStableId(chest), parent(studio, rope));
            assertSame(tree.findNode(rope), tree.findNode(chest).getChildren().first());
        });
    }

    @Test
    public void lockedLayerDisablesDropUntilTheRetainedGhostIsRevalidated() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("retained-slot")));
            var context = studio.getSceneEditorContext();
            var ids = context.identityRegistry();
            int source = item(studio, "Lantern", 50);
            int group = item(studio, "Wagon", 40);
            int target = item(studio, "Cabin", 30);
            context.world().getMapper(GameObjectMemberComponent.class).create(target).parentStableId = ids.getStableId(group);
            var layers = context.layerService();
            int locked = layers.getLayerEntity(layers.addLayerTop("Locked layer"));
            layers.setLayerLocked(locked, true);
            settle(studio);
            var tree = tree(studio);
            tree.findNode(group).setExpanded(true);
            settle(studio);
            int cursor = context.historyManager().getCursor();
            Vector2 inside = point(studio, tree.findNode(target), .5f);
            var viewport = viewport(studio);
            begin(studio, source, inside);
            assertEquals(ids.getStableId(target), plan(studio).destination().parentStableId());
            assertEquals(viewport, viewport(studio));
            Object projection = field(tree, "preview");
            Vector2 lockedPoint = displayedPoint(studio, tree.findNode(locked), .5f);
            drag(studio, lockedPoint);
            assertNull(plan(studio));
            assertSame(projection, field(tree, "preview"));
            assertEquals(true, field(tree, "muted"));
            settle(studio);
            assertEquals(viewport, viewport(studio));
            var refused = ItemMovePreparation.prepareDrop(studio.getEditorDocumentManager().activeDocument(),
                    List.of(ids.getStableId(source)), ids.getStableId(locked), 0, 0, false);
            assertFalse(refused.accepted());
            assertTrue(refused.refusal().toLowerCase(java.util.Locale.ROOT).contains("locked"));
            release(studio, lockedPoint);
            assertEquals(viewport, viewport(studio));
            assertEquals(cursor, context.historyManager().getCursor());
            assertEquals(0, parent(studio, source));
            assertNull(field(tree, "preview"));

            begin(studio, source, inside);
            var original = plan(studio);
            var rows = (List<?>) field(tree, "preview");
            Vector2 ghost = ghostPoint(studio, tree.findNode(source), .5f);
            drag(studio, lockedPoint);
            assertNull(plan(studio));
            drag(studio, ghost);
            assertSame(original, plan(studio));
            assertSame(rows, field(tree, "preview"));
            assertEquals(false, field(tree, "muted"));
            screenshot(studio, "dnd-4-restored");
            release(studio, ghost);
            assertEquals(cursor + 1, context.historyManager().getCursor());
            assertEquals(ids.getStableId(target), parent(studio, source));
        });
    }

    @Test
    public void neutralDropRequiresDirectProximityToTheGhost() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("neutral")));
            var context = studio.getSceneEditorContext();
            int source = item(studio, "Source", 30);
            int other = item(studio, "Other", 20);
            int target = item(studio, "Last", 10);
            settle(studio);
            var tree = tree(studio);
            int cursor = context.historyManager().getCursor();
            Vector2 inside = point(studio, tree.findNode(target), .5f);
            begin(studio, source, inside);
            var original = plan(studio);
            var rows = field(tree, "preview");
            Vector2 near = ghostPoint(studio, tree.findNode(source), 0).add(0, 1);
            drag(studio, near);
            assertSame(original, plan(studio));
            assertSame(rows, field(tree, "preview"));
            assertEquals(false, field(tree, "muted"));
            drag(studio, displayedPoint(studio, tree.findNode(other), .5f));
            assertEquals(context.identityRegistry().getStableId(other), plan(studio).destination().parentStableId());
            Vector2 far = near.cpy().add(0, 80);
            rows = field(tree, "preview");
            drag(studio, far);
            assertSame(rows, field(tree, "preview"));
            assertEquals(true, field(tree, "muted"));
            assertNull(plan(studio));
            release(studio, far);
            assertEquals(cursor, context.historyManager().getCursor());
            assertEquals(0, parent(studio, source));
            begin(studio, source, inside);
            drag(studio, near);
            release(studio, near);
            assertEquals(cursor + 1, context.historyManager().getCursor());
            assertEquals(context.identityRegistry().getStableId(target), parent(studio, source));
        });
    }

    @Test
    public void verticalJitterKeepsTheSlotButBothInsertionQuartersRemainReachable() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("boundaries")));
            var context = studio.getSceneEditorContext();
            int target = item(studio, "Target", 30);
            int source = item(studio, "Source", 20);
            settle(studio);
            var tree = tree(studio);
            int cursor = context.historyManager().getCursor();
            EntityNode node = tree.findNode(target);
            begin(studio, source, point(studio, node, .5f));
            var inside = plan(studio);
            assertEquals(context.identityRegistry().getStableId(target), inside.destination().parentStableId());
            Object rows = field(tree, "preview");
            for (float boundary : new float[]{.75f, .25f}) {
                for (int i = 0; i < 10; i++) {
                    Vector2 jitter = displayedPoint(studio, node, boundary).add(i, i % 2 == 0 ? 1 : -1);
                    drag(studio, jitter);
                    assertSame(inside, plan(studio));
                    assertSame(rows, field(tree, "preview"));
                }
            }
            drag(studio, displayedPoint(studio, node, .9f));
            var before = plan(studio);
            var layer = tree.findNode(context.layerService().getLayerEntity(0));
            assertSame(layer, previewParent(studio));
            assertEquals(0, before.destination().parentStableId());
            assertEquals(0, before.destination().insertionIndex());
            drag(studio, displayedPoint(studio, node, .71f));
            assertSame(before, plan(studio));
            drag(studio, displayedPoint(studio, node, .5f));
            assertEquals(inside.destination(), plan(studio).destination());
            assertSame(node, previewParent(studio));
            drag(studio, displayedPoint(studio, node, .1f));
            assertSame(layer, previewParent(studio));
            assertEquals(0, plan(studio).destination().parentStableId());
            assertEquals(1, plan(studio).destination().insertionIndex());
            studio.getUiStage().keyDown(Input.Keys.ESCAPE);
            assertNull(plan(studio));
            assertNull(field(tree, "preview"));
            assertNull(previewParent(studio));
            release(studio, point(studio, node, .1f));
            assertEquals(cursor, context.historyManager().getCursor());
        });
    }

    @Test
    public void projectingAfterAnExpandedGroupDoesNotRetargetItsChildOnOnePixelMotion() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("expanded-boundary")));
            var context = studio.getSceneEditorContext();
            int source = item(studio, "Source", 30);
            int group = item(studio, "Group", 20);
            int child = item(studio, "Child", 10);
            context.world().getMapper(GameObjectMemberComponent.class).create(child).parentStableId =
                    context.identityRegistry().getStableId(group);
            var indices = context.world().getMapper(EntityIndexComponent.class);
            indices.get(source).zIndex = 30;
            indices.get(group).zIndex = 20;
            settle(studio);
            var tree = tree(studio);
            tree.findNode(group).setExpanded(true);
            settle(studio);
            Vector2 edge = point(studio, tree.findNode(group), .12f);
            begin(studio, source, edge);
            var afterGroup = plan(studio);
            assertEquals(0, afterGroup.destination().parentStableId());
            assertEquals(1, afterGroup.destination().insertionIndex());
            Object rows = field(tree, "preview");
            drag(studio, edge.cpy().add(0, -1));
            assertSame(afterGroup, plan(studio));
            assertSame(rows, field(tree, "preview"));
            Vector2 inside = displayedPoint(studio, tree.findNode(child), .5f);
            drag(studio, inside);
            assertEquals(context.identityRegistry().getStableId(child), plan(studio).destination().parentStableId());
            studio.getUiStage().keyDown(Input.Keys.ESCAPE);
            release(studio, inside);
            assertEquals(0, parent(studio, source));
        });
    }

    @Test
    public void losingTheSceneOrReleasingOnAnUnseenSlotCannotCommit() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("switch-tabs")));
            var scene = studio.getEditorDocumentManager().activeDocument();
            var history = studio.getSceneEditorContext().historyManager();
            int source = item(studio, "Source", 30);
            int target = item(studio, "Parent", 20);
            int other = item(studio, "Other", 10);
            settle(studio);
            var tree = tree(studio);
            int cursor = history.getCursor();
            Vector2 inside = point(studio, tree.findNode(target), .5f);
            begin(studio, source, inside);
            assertNotNull(plan(studio));
            release(studio, displayedPoint(studio, tree.findNode(other), .5f));
            assertEquals(cursor, history.getCursor());
            assertEquals(0, parent(studio, source));

            begin(studio, source, inside);
            assertNotNull(plan(studio));
            drag(studio, inside.cpy().add(0, 170));
            assertNull(plan(studio));
            assertEquals(true, field(tree, "muted"));
            studio.openHudScreen("hud/Screen");
            settle(studio);
            assertNull(field(tree, "preview"));
            var moves = field(studio.getItemTreePanel(), "itemMoves");
            assertNull(field(moves, "displayed"));
            assertNull(field(moves, "candidate"));
            assertNull(field(moves, "document"));
            studio.getEditorDocumentManager().activate(scene.key());
            settle(studio);
            release(studio, inside);
            assertEquals(cursor, history.getCursor());
            assertEquals(0, parent(studio, source));

            Vector2 removed = point(studio, tree.findNode(other), .5f);
            begin(studio, source, removed);
            assertNotNull(plan(studio));
            history.undo();
            settle(studio);
            assertNull(tree.findNode(other));
            assertNull(plan(studio));
            assertNull(field(tree, "preview"));
            release(studio, removed);
            assertEquals(cursor - 1, history.getCursor());
            assertEquals(0, parent(studio, source));
        });
    }

    @Test
    public void expandedGroupDestinationSurvivesIntermediateHorizontalMotion() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("stable-target")));
            var context = studio.getSceneEditorContext();
            int a = item(studio, "A", 30), b = item(studio, "B", 20), c = item(studio, "C", 10);
            for (int i = 0; i < 10; i++) {
                int child = item(studio, "Child " + i, i);
                context.world().getMapper(GameObjectMemberComponent.class).create(child).parentStableId = context.identityRegistry().getStableId(a);
            }
            var indices = context.world().getMapper(EntityIndexComponent.class);
            indices.get(a).zIndex = 30;
            indices.get(b).zIndex = 20;
            indices.get(c).zIndex = 10;
            settle(studio);
            click(studio, a);
            int cursor = context.historyManager().getCursor();
            Vector2 end = point(studio, tree(studio).findNode(b), .08f);
            begin(studio, a, end);
            var prepared = plan(studio);
            assertNotNull(prepared);
            assertEquals(1, prepared.destination().insertionIndex());
            for (int i = 0; i < 12; i++) {
                end.x += 1;
                drag(studio, end);
                studio.getUiStage().act(.016f);
                assertSame("Horizontal motion " + i + " must retain the displayed destination", prepared, plan(studio));
                assertEquals(cursor, context.historyManager().getCursor());
                assertEquals(30, indices.get(a).zIndex);
            }
            screenshot(studio, "items-stable-expanded-ghost");
            end = displayedPoint(studio, tree(studio).findNode(c), .08f);
            drag(studio, end);
            assertEquals(2, plan(studio).destination().insertionIndex());
            // Empty projected space must stay empty: never fall back to the old descendant rows.
            Vector2 blank = studio.getUiStage().stageToScreenCoordinates(tree(studio).localToStageCoordinates(new Vector2(120, tree(studio).getHeight() - 5)));
            drag(studio, blank);
            assertNull(plan(studio));
            assertNotNull(field(tree(studio), "preview"));
            assertEquals(true, field(tree(studio), "muted"));
            for (int i = 0; i < 8; i++) {
                blank.x++;
                drag(studio, blank);
                assertNull(plan(studio));
            }
            end = displayedPoint(studio, tree(studio).findNode(b), .08f);
            drag(studio, end);
            assertEquals(1, plan(studio).destination().insertionIndex());
            release(studio, end);
            assertEquals(cursor + 1, context.historyManager().getCursor());
            assertTrue(indices.get(b).zIndex > indices.get(a).zIndex);
            assertTrue(indices.get(a).zIndex > indices.get(c).zIndex);
            context.historyManager().undo();
            settle(studio);
            assertEquals(30, indices.get(a).zIndex);
            context.historyManager().redo();
            settle(studio);
            assertTrue(indices.get(b).zIndex > indices.get(a).zIndex);
        });
    }

    @Test
    public void closedGroupsProjectTheFirstSlotThenExposeChildrenWithoutRetargeting() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("nested-hover")));
            var clock = new HoverClock(studio);
            var context = studio.getSceneEditorContext();
            int wagon = item(studio, "Wagon", 50);
            int cabin = child(studio, "Cabin", wagon);
            int shelf = child(studio, "Shelf", cabin);
            int lamp = item(studio, "Lantern", 20);
            int rope = item(studio, "Rope", 10);
            var indices = context.world().getMapper(EntityIndexComponent.class);
            indices.get(wagon).zIndex = 50;
            indices.get(lamp).zIndex = 20;
            indices.get(rope).zIndex = 10;
            settle(studio);
            var tree = tree(studio);
            var group = tree.findNode(wagon);
            var nested = tree.findNode(cabin);
            nested.setExpanded(false);
            group.setExpanded(false);
            tree.getSelection().clear();
            tree.getSelection().addAll(com.badlogic.gdx.utils.Array.with(tree.findNode(lamp), tree.findNode(rope)));
            settle(studio);
            int cursor = context.historyManager().getCursor();
            Vector2 start = point(studio, group, .5f);
            begin(studio, lamp, start);
            var move = plan(studio);
            assertEquals(2, move.sources().size());
            assertEquals(0, move.destination().insertionIndex());
            assertSame(group, previewParent(studio));
            assertFalse(tree.getSelection().contains(group));
            assertNull(nested.getActor().getStage());
            float parentY = displayedPoint(studio, group, .5f).y;
            float firstY = ghostPoint(studio, tree.findNode(lamp), .5f).y;
            assertTrue(firstY > parentY);
            assertTrue(ghostPoint(studio, tree.findNode(rope), .5f).y > firstY);
            clock.advance(300);
            drag(studio, start.cpy().add(7, 1));
            clock.advance(199);
            assertFalse(group.isExpanded());
            screenshot(studio, "hover-1-closed");
            clock.advance(1);
            assertTrue(group.isExpanded());
            assertFalse(nested.isExpanded());
            assertSame(move, plan(studio));
            assertSame(group, previewParent(studio));
            assertEquals(parentY, displayedPoint(studio, group, .5f).y, 1f);
            assertEquals(firstY, ghostPoint(studio, tree.findNode(lamp), .5f).y, 1f);
            assertNotNull(nested.getActor().getStage());
            screenshot(studio, "hover-2-open");
            drag(studio, displayedPoint(studio, nested, .5f));
            assertSame(nested, previewParent(studio));
            assertEquals(context.identityRegistry().getStableId(cabin), plan(studio).destination().parentStableId());
            assertFalse(nested.isExpanded());
            clock.advance(500);
            assertTrue(nested.isExpanded());
            assertTrue(group.isExpanded());
            assertNotNull(tree.findNode(shelf).getActor().getStage());
            assertSame(nested, previewParent(studio));
            assertEquals(cursor, context.historyManager().getCursor());
            screenshot(studio, "hover-3-nested");
            Vector2 after = displayedPoint(studio, tree.findNode(shelf), .1f);
            drag(studio, after);
            assertSame(nested, previewParent(studio));
            assertEquals(1, plan(studio).destination().insertionIndex());
            screenshot(studio, "hover-4-after");
            release(studio, after);
            assertNull(previewParent(studio));
            assertEquals(cursor + 1, context.historyManager().getCursor());
            assertEquals(context.identityRegistry().getStableId(cabin), parent(studio, lamp));
            assertEquals(parent(studio, lamp), parent(studio, rope));
            assertSame(tree.findNode(shelf), tree.findNode(cabin).getChildren().first());
            context.historyManager().undo();
            settle(studio);
            assertEquals(0, parent(studio, lamp));
            assertEquals(0, parent(studio, rope));
            context.historyManager().redo();
            settle(studio);
            assertEquals(context.identityRegistry().getStableId(cabin), parent(studio, rope));
        });
    }

    @Test
    public void expansionRequiresContinuousInsideHoverAndNeverRunsFromRetainedPreview() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("hover-reset")));
            var clock = new HoverClock(studio);
            var context = studio.getSceneEditorContext();
            int cart = item(studio, "Cart", 50);
            int chest = item(studio, "Chest", 40);
            child(studio, "Crate", cart);
            child(studio, "Tools", chest);
            int gate = item(studio, "Gate", 30);
            context.world().getMapper(games.pixscape.runtime.component.physics.PhysicsBodyComponent.class).create(gate);
            int source = item(studio, "Rope", 10);
            var indices = context.world().getMapper(EntityIndexComponent.class);
            indices.get(cart).zIndex = 50;
            indices.get(chest).zIndex = 40;
            indices.get(gate).zIndex = 30;
            indices.get(source).zIndex = 10;
            settle(studio);
            var tree = tree(studio);
            var a = tree.findNode(cart);
            var b = tree.findNode(chest);
            a.setExpanded(false);
            b.setExpanded(false);
            tree.findNode(gate).setExpanded(true);
            settle(studio);
            int cursor = context.historyManager().getCursor();
            begin(studio, source, point(studio, a, .9f));
            clock.advance(750);
            assertFalse(a.isExpanded());
            assertSame(tree.findNode(context.layerService().getLayerEntity(0)), previewParent(studio));
            drag(studio, displayedPoint(studio, a, .1f));
            clock.advance(750);
            assertFalse(a.isExpanded());
            drag(studio, displayedPoint(studio, a, .5f));
            clock.advance(400);
            drag(studio, displayedPoint(studio, b, .5f));
            clock.advance(400);
            assertFalse(a.isExpanded());
            assertFalse(b.isExpanded());
            assertSame(b, previewParent(studio));
            drag(studio, displayedPoint(studio, tree.findBodyNode(gate), .5f));
            clock.advance(800);
            assertNull(plan(studio));
            assertSame(b, previewParent(studio));
            assertEquals(true, field(tree, "muted"));
            assertFalse(b.isExpanded());
            screenshot(studio, "hover-5-refused");
            drag(studio, ghostPoint(studio, tree.findNode(source), .5f));
            clock.advance(700);
            assertNotNull(plan(studio));
            assertFalse(b.isExpanded());
            assertEquals(false, field(tree, "muted"));
            drag(studio, displayedPoint(studio, b, .5f));
            clock.advance(350);
            drag(studio, new Vector2(900, 400));
            assertNull(previewParent(studio));
            clock.advance(800);
            assertFalse(b.isExpanded());
            Vector2 end = point(studio, b, .5f);
            drag(studio, end);
            clock.advance(499);
            assertFalse(b.isExpanded());
            studio.getUiStage().keyDown(Input.Keys.ESCAPE);
            clock.advance(600);
            assertNull(previewParent(studio));
            assertFalse(b.isExpanded());
            release(studio, end);
            assertEquals(cursor, context.historyManager().getCursor());
            assertEquals(0, parent(studio, source));
        });
    }

    @Test
    public void pendingExpansionStopsOnTabSwitchAndRechecksAdmissionBeforeOpening() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("hover-lifecycle")));
            var clock = new HoverClock(studio);
            var context = studio.getSceneEditorContext();
            var scene = studio.getEditorDocumentManager().activeDocument();
            int group = item(studio, "Group", 40);
            int member = child(studio, "Member", group);
            int source = item(studio, "Source", 10);
            settle(studio);
            var tree = tree(studio);
            var node = tree.findNode(group);
            node.setExpanded(false);
            settle(studio);
            int cursor = context.historyManager().getCursor();
            Vector2 inside = point(studio, node, .5f);
            begin(studio, source, inside);
            clock.advance(450);
            var moves = field(studio.getItemTreePanel(), "itemMoves");
            assertNotNull(field(moves, "pendingExpansion"));
            studio.openHudScreen("hud/Screen");
            clock.advance(800);
            assertNull(field(moves, "pendingExpansion"));
            assertNull(previewParent(studio));
            assertFalse(node.isExpanded());
            studio.getEditorDocumentManager().activate(scene.key());
            settle(studio);
            release(studio, inside);
            assertEquals(cursor, context.historyManager().getCursor());

            node = tree.findNode(group);
            node.setExpanded(false);
            settle(studio);
            inside = point(studio, node, .5f);
            begin(studio, source, inside);
            clock.advance(490);
            // Deliberately omit the change notification: admission must still be checked.
            context.layerService().meta(0).locked = true;
            clock.advance(10);
            assertFalse(node.isExpanded());
            assertNull(plan(studio));
            assertSame(node, previewParent(studio));
            assertEquals(true, field(tree, "muted"));
            release(studio, inside);
            assertEquals(cursor, context.historyManager().getCursor());
            context.layerService().meta(0).locked = false;

            begin(studio, source, inside);
            clock.advance(200);
            var original = plan(studio);
            node.setExpanded(true);
            clock.advance(1);
            assertNull(field(moves, "pendingExpansion"));
            assertSame(original, plan(studio));
            assertNotNull(tree.findNode(member).getActor().getStage());
            drag(studio, displayedPoint(studio, tree.findNode(member), .5f));
            assertSame(tree.findNode(member), previewParent(studio));
            studio.getUiStage().cancelTouchFocus();
            clock.advance(1000);
            assertTrue(node.isExpanded());
            assertNull(previewParent(studio));
            assertEquals(cursor, context.historyManager().getCursor());
        });
    }

    @Test
    public void expandedMultipleSourcesCanChangeTargetExpandAndReenter() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("multiple-stability")));
            var clock = new HoverClock(studio);
            var context = studio.getSceneEditorContext();
            int a = item(studio, "A", 30), b = item(studio, "B", 20), c = item(studio, "C", 10), firstChild = -1;
            for (int i = 0; i < 11; i++) {
                int child = item(studio, "Child " + i, i);
                if (i == 0) firstChild = child;
                context.world().getMapper(GameObjectMemberComponent.class).create(child).parentStableId = context.identityRegistry().getStableId(i == 10 ? b : a);
            }
            var indices = context.world().getMapper(EntityIndexComponent.class);
            indices.get(a).zIndex = 30;
            indices.get(b).zIndex = 20;
            indices.get(c).zIndex = 10;
            settle(studio);
            var tree = tree(studio);
            tree.getSelection().clear();
            tree.getSelection().addAll(com.badlogic.gdx.utils.Array.with(tree.findNode(a), tree.findNode(firstChild), tree.findNode(c)));
            tree.findNode(b).setExpanded(false);
            tree.invalidateHierarchy();
            settle(studio);
            int cursor = context.historyManager().getCursor();
            Vector2 end = point(studio, tree.findNode(b), .5f);
            begin(studio, a, end);
            assertFalse(tree.findNode(b).isExpanded());
            assertSame(tree.findNode(b), previewParent(studio));
            var prepared = plan(studio);
            assertNotNull(prepared);
            assertEquals(2, prepared.sources().size());
            clock.advance(350);
            for (int i = 0; i < 12; i++) {
                end.x++;
                drag(studio, end);
                assertSame(prepared, plan(studio));
            }
            int ghosts = 0;
            for (Object row : (List<?>) field(tree, "preview")) if ((boolean) field(row, "ghost")) ghosts++;
            assertEquals(2, ghosts);
            clock.advance(149);
            assertFalse(tree.findNode(b).isExpanded());
            float parentY = displayedPoint(studio, tree.findNode(b), .5f).y;
            clock.advance(1);
            assertTrue(tree.findNode(b).isExpanded());
            assertSame(prepared, plan(studio));
            assertEquals(parentY, displayedPoint(studio, tree.findNode(b), .5f).y, 1f);
            screenshot(studio, "items-stable-multiple-open-ghost");
            Vector2 rootTarget = displayedPoint(studio, tree.findNode(context.layerService().getLayerEntity(0)), .5f);
            drag(studio, rootTarget);
            assertEquals(0, plan(studio).destination().parentStableId());
            assertTrue(tree.findNode(b).isExpanded());
            drag(studio, new Vector2(900, 400));
            assertNull(plan(studio));
            assertNull(field(tree, "preview"));
            end = point(studio, tree.findNode(b), .5f);
            drag(studio, end);
            assertEquals(context.identityRegistry().getStableId(b), plan(studio).destination().parentStableId());
            for (int i = 0; i < 8; i++) {
                end.x--;
                drag(studio, end);
                assertNotNull(plan(studio));
            }
            assertEquals(cursor, context.historyManager().getCursor());
            assertEquals(0, parent(studio, a));
            assertEquals(0, parent(studio, c));
            release(studio, end);
            assertEquals(cursor + 1, context.historyManager().getCursor());
            assertEquals(context.identityRegistry().getStableId(b), parent(studio, a));
            assertEquals(context.identityRegistry().getStableId(b), parent(studio, c));
            context.historyManager().undo();
            settle(studio);
            assertEquals(0, parent(studio, a));
            assertEquals(0, parent(studio, c));
            context.historyManager().redo();
            settle(studio);
            assertEquals(context.identityRegistry().getStableId(b), parent(studio, a));
        });
    }

    @Test
    public void modifiersNoopInformativeRowsAndCollapsedDestinations() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("clicks")));
            var clock = new HoverClock(studio);
            var context = studio.getSceneEditorContext();
            int a = item(studio, "First", 10), b = item(studio, "Second", 20), c = item(studio, "Third", 30);
            context.world().getMapper(games.pixscape.runtime.component.physics.PhysicsBodyComponent.class).create(c);
            settle(studio);
            var tree = tree(studio);
            click(studio, a);
            modifiedClick(studio, b, Input.Keys.CONTROL_LEFT);
            assertEquals(2, context.selectionService().getSelectionSnapshot().size);
            Vector2 click = point(studio, tree.findNode(a), .5f);
            down(studio, click);
            assertEquals(2, context.selectionService().getSelectionSnapshot().size);
            release(studio, click);
            assertEquals(1, context.selectionService().getSelectionSnapshot().size);
            modifiedClick(studio, c, Input.Keys.SHIFT_LEFT);
            assertEquals(3, context.selectionService().getSelectionSnapshot().size);
            click(studio, a);
            int cursor = context.historyManager().getCursor();
            Vector2 same = point(studio, tree.findNode(a), .95f);
            begin(studio, a, same);
            assertNotNull(plan(studio));
            assertTrue(plan(studio).isNoop());
            release(studio, same);
            assertEquals(cursor, context.historyManager().getCursor());
            assertNull(plan(studio));
            tree.findNode(c).setExpanded(true);
            tree.invalidateHierarchy();
            settle(studio);
            var body = tree.findBodyNode(c);
            assertNotNull(body);
            assertNotNull(body.getActor().getStage());
            Vector2 bodyPoint = point(studio, body, .5f);
            down(studio, bodyPoint);
            drag(studio, new Vector2(bodyPoint.x + 20, bodyPoint.y));
            assertNull(plan(studio));
            release(studio, new Vector2(bodyPoint.x + 20, bodyPoint.y));

            tree.findNode(c).setExpanded(false);
            tree.invalidateHierarchy();
            settle(studio);
            Vector2 inside = point(studio, tree.findNode(c), .5f);
            begin(studio, a, inside);
            clock.advance(120);
            assertFalse(tree.findNode(c).isExpanded());
            assertSame(tree.findNode(c), previewParent(studio));
            assertNotNull(plan(studio));
            screenshot(studio, "items-collapsed-ghost");
            release(studio, inside);
            clock.advance(1000);
            assertFalse(tree.findNode(c).isExpanded());
            assertNull(previewParent(studio));
            assertEquals(context.identityRegistry().getStableId(c), parent(studio, a));
            // A refresh keeps a deliberately collapsed unrelated group and scroll position.
            tree.findNode(c).setExpanded(false);
            studio.getItemTreePanel().markDirty();
            settle(studio);
            assertFalse(tree.findNode(c).isExpanded());
            context.historyManager().undo();
            settle(studio);
            assertEquals(0, parent(studio, a));
            // Lock compatibility belongs to preparation, not a UI filter that silently drops sources.
            context.layerService().setLayerLocked(context.layerService().getLayerEntity(0), true);
            settle(studio);
            Vector2 locked = point(studio, tree.findNode(b), .5f);
            begin(studio, a, locked);
            assertNull(plan(studio));
            assertNull(field(tree, "preview"));
            release(studio, locked);
            assertEquals(0, parent(studio, a));
        });
    }

    @Test
    public void openingALargeGroupKeepsThePointerAndDropAlignedWhenScrollingBecomesNecessary() throws Exception {
        withStudio(700, (studio, root) -> {
            open(studio, project(studio, root.child("hover-overflow")));
            var clock = new HoverClock(studio);
            var context = studio.getSceneEditorContext();
            int group = item(studio, "Library", 50);
            for (int i = 0; i < 32; i++) {
                child(studio, "Shelf " + i, group);
            }
            int source = item(studio, "Book", 1);
            context.world().getMapper(EntityIndexComponent.class).get(group).zIndex = 100;
            settle(studio);
            var tree = tree(studio);
            var library = tree.findNode(group);
            library.setExpanded(false);
            settle(studio);
            var scroll = (ScrollPane) field(studio.getItemTreePanel(), "scroller");
            assertFalse(scroll.isScrollY());
            Vector2 inside = point(studio, library, .5f);
            begin(studio, source, inside);
            var original = plan(studio);
            assertNotNull(original);
            float parentY = displayedPoint(studio, library, .5f).y;
            clock.advance(500);
            settle(studio);
            assertTrue(scroll.isScrollY());
            assertTrue(library.isExpanded());
            assertSame(original, plan(studio));
            assertSame(library, previewParent(studio));
            assertEquals(parentY, displayedPoint(studio, library, .5f).y, 1f);
            drag(studio, inside.cpy().add(3, 1));
            assertSame(original, plan(studio));
            screenshot(studio, "hover-6-overflow");
            release(studio, inside);
            assertEquals(context.identityRegistry().getStableId(group), parent(studio, source));
            assertSame(tree.findNode(source), tree.findNode(group).getChildren().first());
        });
    }

    @Test
    public void edgeScrollingAndContextLossCancelWithoutMutation() throws Exception {
        withStudio(700, (studio, root) -> {
            open(studio, project(studio, root.child("scroll")));
            var context = studio.getSceneEditorContext();
            var clock = new HoverClock(studio);
            int source = -1, middle = -1;
            for (int i = 0; i < 45; i++) {
                source = item(studio, "Item " + i, i);
                if (i == 10) {
                    middle = source;
                }
            }
            child(studio, "Hidden during scrolling", middle);
            for (int i = 0; i < 10; i++) {
                int child = item(studio, "Scrolled child " + i, i);
                context.world().getMapper(GameObjectMemberComponent.class).create(child).parentStableId = context.identityRegistry().getStableId(source);
            }
            context.world().getMapper(EntityIndexComponent.class).get(source).zIndex = 1000;
            settle(studio);
            var closed = tree(studio).findNode(middle);
            closed.setExpanded(false);
            var moves = field(studio.getItemTreePanel(), "itemMoves");
            ScrollPane scroll = (ScrollPane) field(studio.getItemTreePanel(), "scroller");
            scroll.setScrollY(0);
            scroll.updateVisualScroll();
            settle(studio);
            int cursor = context.historyManager().getCursor();
            Vector2 edge = studio.getUiStage().stageToScreenCoordinates(scroll.localToStageCoordinates(new Vector2(scroll.getWidth() * .5f, 12)));
            var viewport = viewport(studio);
            begin(studio, source, edge);
            assertEquals(viewport, viewport(studio));
            screenshot(studio, "items-scroll-start");
            var firstDrop = plan(studio);
            assertNotNull(firstDrop);
            boolean crossedGroup = false;
            for (int i = 0; i < 500; i++) {
                clock.advance(20, .02f);
                crossedGroup |= field(moves, "pendingExpansion") != null;
                assertNotNull(field(tree(studio), "preview"));
            }
            assertTrue("The stationary pointer must pass through a closed group", crossedGroup);
            assertFalse(closed.isExpanded());
            assertNotSame(firstDrop, plan(studio));
            assertTrue("scroll=" + scroll.getScrollY() + " max=" + scroll.getMaxY() + " active=" + field(field(studio.getItemTreePanel(), "itemMoves"), "document"), scroll.getScrollY() > 200);
            assertEquals(scroll.getMaxY(), scroll.getScrollY(), 1f);
            assertEquals(cursor, context.historyManager().getCursor());
            screenshot(studio, "items-scrolled-ghost");
            Vector2 upper = studio.getUiStage().stageToScreenCoordinates(scroll.localToStageCoordinates(new Vector2(scroll.getWidth() * .5f, scroll.getHeight() - 12)));
            drag(studio, upper);
            for (int i = 0; i < 500; i++) {
                clock.advance(20, .02f);
                assertNotNull(field(tree(studio), "preview"));
            }
            assertFalse(closed.isExpanded());
            assertEquals(0, scroll.getScrollY(), 1f);
            screenshot(studio, "items-scrolled-top-ghost");
            Vector2 outside = new Vector2(900, 400);
            drag(studio, outside);
            float stopped = scroll.getScrollY();
            for (int i = 0; i < 20; i++) studio.getUiStage().act(.02f);
            assertEquals(stopped, scroll.getScrollY(), 0f);
            release(studio, outside);
            assertEquals(viewport, viewport(studio));
            assertEquals(cursor, context.historyManager().getCursor());
            scroll.setScrollY(0);
            scroll.updateVisualScroll();
            settle(studio);
            begin(studio, source, edge);
            studio.getItemTreePanel().setVisible(false);
            studio.getUiStage().act(.02f);
            assertNull(plan(studio));
            release(studio, edge);
            studio.getItemTreePanel().setVisible(true);
            settle(studio);
            begin(studio, source, edge);
            open(studio, project(studio, root.child("replacement")));
            release(studio, edge);
            assertNull(plan(studio));
            assertFalse(studio.getSceneEditorContext().historyManager().canUndo());
        });
    }

    @Test
    public void canvasOrderMatchesDropAndUndo() throws Exception {
        withStudio(900, (studio, root) -> {
            var file = project(studio, root.child("canvas"));
            for (String name : new String[]{"red", "blue"}) {
                addImage(file.parent(), name, 120, 90);
                Pixmap pixels = new Pixmap(120, 90, Pixmap.Format.RGBA8888);
                try {
                    pixels.setColor(name.equals("red") ? 0xff4040ff : 0x4090ffff);
                    pixels.fill();
                    PixmapIO.writePNG(file.parent().child("orig/images/" + name + ".png"), pixels);
                } finally {
                    pixels.dispose();
                }
            }
            open(studio, file);
            int red = studio.getCanvas().getEditorOps().createStandaloneSprite("red.png", -180, 20);
            int blue = studio.getCanvas().getEditorOps().createStandaloneSprite("blue.png", -130, 45);
            settle(studio);
            click(studio, blue);
            var content = (com.kotcrab.vis.ui.widget.VisTable) field(studio.getItemTreePanel(), "worldContent");
            var scroll = (ScrollPane) field(studio.getItemTreePanel(), "scroller");
            assertEquals("Only the tree and its visibility gutter", 2, content.getChildren().size);
            assertEquals("The tree reaches the bottom without an empty toolbar/status strip", content.getPadBottom(), scroll.getY(), .01f);
            var context = studio.getSceneEditorContext();
            int cursor = context.historyManager().getCursor();
            screenshot(studio, "items-canvas-before");
            var viewport = viewport(studio);
            float layerY = point(studio, tree(studio).getRootNodes().first(), .5f).y;
            Vector2 end = point(studio, tree(studio).findNode(red), .08f);
            begin(studio, blue, end);
            assertEquals(viewport, viewport(studio));
            screenshot(studio, "items-canvas-ghost");
            assertEquals(viewport, viewport(studio));
            assertEquals(layerY, displayedPoint(studio, tree(studio).getRootNodes().first(), .5f).y, 0f);
            release(studio, end);
            assertEquals(viewport, viewport(studio));
            assertEquals(layerY, point(studio, tree(studio).getRootNodes().first(), .5f).y, 0f);
            assertEquals(content.getPadBottom(), scroll.getY(), .01f);
            assertEquals(cursor + 1, context.historyManager().getCursor());
            var indices = context.world().getMapper(EntityIndexComponent.class);
            assertTrue(indices.get(red).zIndex > indices.get(blue).zIndex);
            assertEquals(blue, context.selectionService().getFirstSelectedEntityId());
            assertEquals(blue, field(field(studio, "propertiesPanel"), "boundEntity"));
            screenshot(studio, "items-canvas-after");
            context.historyManager().undo();
            settle(studio);
            assertTrue(indices.get(blue).zIndex > indices.get(red).zIndex);
            screenshot(studio, "items-canvas-undo");
        });
    }

    @Test
    public void groundDropAndClipboardPromptOnlyAtCommitInTheActiveDocument() throws Exception {
        withStudio(900, (studio, temporary) -> {
            var file = project(studio, temporary.child("lighting-conversion"));
            addImage(file.parent(), "grass", 80, 60);
            open(studio, file);
            var context = studio.getSceneEditorContext();
            var history = context.historyManager();
            var world = context.world();
            var canvas = studio.getCanvas();
            var stage = studio.getUiStage();
            history.execute(new games.pixscape.studio.history.commands.ToggleSpatialActorLayerCommand(
                    world, history.historyIds(), context.layerService(), context.layerService().getFirstLayerEntity(), true));
            int owner = item(studio, "Spatial group", 30);
            int child = canvas.getEditorOps().createStandaloneSprite("grass.png", -60, 30, "Grass");
            settle(studio);
            history.execute(new games.pixscape.studio.history.commands.ToggleSpatialActorCommand(world,
                    history.historyIds(), owner, true, true,
                    new games.pixscape.runtime.component.spatial.SpatialFootprintComponent()));
            history.execute(new games.pixscape.studio.history.commands.EditLightingSurfaceCommand(world,
                    history.historyIds(), child, SurfaceLightingComponent.Surface.GROUND));
            settle(studio);
            var surfaces = world.getMapper(SurfaceLightingComponent.class);
            click(studio, child);
            var clipboard = canvas.getClipboardService();
            assertTrue(clipboard.copySelection());
            int cursor = history.getCursor();
            for (String action : List.of("Cancel", "Convert and move")) {
                var end = point(studio, tree(studio).findNode(owner), .5f);
                begin(studio, child, end);
                assertNotNull(plan(studio));
                assertNull(stage.getRoot().findActor("lighting-conversion"));
                release(studio, end);
                finishDialogActions(studio);
                assertEquals(0, parent(studio, child));
                assertEquals(SurfaceLightingComponent.Surface.GROUND, surfaces.get(child).surface);
                assertEquals(cursor, history.getCursor());
                clickConversion(studio, action);
            }
            assertEquals(cursor + 1, history.getCursor());
            assertEquals(context.identityRegistry().getStableId(owner), parent(studio, child));
            assertEquals(SurfaceLightingComponent.Surface.SPRITE, surfaces.get(child).surface);
            assertTrue(studio.undoActiveDocument());
            settle(studio);
            assertEquals(SurfaceLightingComponent.Surface.GROUND, surfaces.get(child).surface);
            click(studio, owner);
            assertTrue(clipboard.canPasteIntoSelection());
            clipboard.pasteIntoSelection(stage);
            finishDialogActions(studio);
            assertEquals(cursor, history.getCursor());
            assertTrue(history.canRedo());
            clickConversion(studio, "Convert and paste");
            int pasted = context.selectionService().getFirstSelectedEntityId();
            assertEquals(cursor + 1, history.getCursor());
            assertEquals(context.identityRegistry().getStableId(owner), parent(studio, pasted));
            assertEquals(SurfaceLightingComponent.Surface.SPRITE, surfaces.get(pasted).surface);
            assertTrue(clipboard.paste());
            settle(studio);
            int ordinary = context.selectionService().getFirstSelectedEntityId();
            assertEquals(0, parent(studio, ordinary));
            assertEquals(SurfaceLightingComponent.Surface.GROUND, surfaces.get(ordinary).surface);
            assertEquals(SurfaceLightingComponent.Surface.GROUND, surfaces.get(child).surface);

            int savedCursor = history.getCursor();
            context.selectionService().selectOnly(owner);
            clipboard.pasteIntoSelection(stage);
            finishDialogActions(studio);
            context.selectionService().selectOnly(child);
            clickConversion(studio, "Convert and paste");
            assertEquals(savedCursor, history.getCursor());
            assertEquals(SurfaceLightingComponent.Surface.GROUND, surfaces.get(child).surface);
            for (Actor actor : new com.badlogic.gdx.utils.Array<>(stage.getActors())) {
                if (actor instanceof com.kotcrab.vis.ui.widget.VisDialog modal) modal.hide();
            }
            finishDialogActions(studio);

            context.selectionService().selectOnly(owner);
            clipboard.pasteIntoSelection(stage);
            finishDialogActions(studio);
            assertNotNull(stage.getRoot().findActor("lighting-conversion"));
            open(studio, project(studio, temporary.child("replacement")));
            assertNotSame(context, studio.getSceneEditorContext());
            if (stage.getRoot().findActor("lighting-conversion") != null) {
                clickConversion(studio, "Convert and paste");
            }
            assertFalse(studio.getSceneEditorContext().historyManager().canUndo());
        });
    }

    private static void clickConversion(StudioApplicationAdapter studio, String text) {
        Actor dialog = studio.getUiStage().getRoot().findActor("lighting-conversion");
        assertNotNull(text, dialog);
        Actor action = findButton(dialog, text);
        assertNotNull(text, action);
        var point = action.localToScreenCoordinates(new Vector2(action.getWidth() / 2, action.getHeight() / 2));
        down(studio, point);
        release(studio, point);
        finishDialogActions(studio);
        assertNull(studio.getUiStage().getRoot().findActor("lighting-conversion"));
    }

    @Test
    public void multipleReorderThenAttachDetachAndTransferCommitOnlyOnRelease() throws Exception {
        withStudio(900, (studio, root) -> {
            var file = project(studio, root.child("items"));
            open(studio, file);
            var context = studio.getSceneEditorContext();
            int a = item(studio, "A", 30), b = item(studio, "B", 20), c = item(studio, "C", 10);
            var indices = context.world().getMapper(EntityIndexComponent.class);
            indices.get(a).zIndex = 30;
            indices.get(b).zIndex = 20;
            indices.get(c).zIndex = 10;
            context.layerService().addLayerTop("Empty layer");
            settle(studio);
            var tree = tree(studio);
            tree.getSelection().clear();
            tree.getSelection().addAll(com.badlogic.gdx.utils.Array.with(tree.findNode(a), tree.findNode(b)));
            settle(studio);
            int cursor = context.historyManager().getCursor();
            var selected = context.selectionService().getSelectionSnapshot();
            Vector2 end = point(studio, tree.findNode(c), .08f);
            begin(studio, a, end);
            var prepared = plan(studio);
            assertNotNull(prepared);
            assertEquals(1, prepared.destination().insertionIndex());
            assertEquals(2, prepared.sources().size());
            assertEquals(cursor, context.historyManager().getCursor());
            assertEquals(selected, context.selectionService().getSelectionSnapshot());
            assertEquals(30, context.world().getMapper(EntityIndexComponent.class).get(a).zIndex);
            for (int i = 0; i < 10; i++) studio.getUiStage().act(.016f);
            assertSame(prepared, plan(studio));
            screenshot(studio, "items-multiple-ghost");
            release(studio, end);
            assertEquals(cursor + 1, context.historyManager().getCursor());
            assertEquals(selected, context.selectionService().getSelectionSnapshot());
            assertTrue(context.world().getMapper(EntityIndexComponent.class).get(c).zIndex > context.world().getMapper(EntityIndexComponent.class).get(a).zIndex);
            context.historyManager().undo();
            settle(studio);
            assertEquals(30, context.world().getMapper(EntityIndexComponent.class).get(a).zIndex);
            context.historyManager().redo();
            settle(studio);

            tree.findNode(c).setExpanded(false);
            end = point(studio, tree.findNode(c), .5f);
            begin(studio, a, end);
            assertEquals(context.identityRegistry().getStableId(c), plan(studio).destination().parentStableId());
            assertFalse(tree.findNode(c).isExpanded());
            screenshot(studio, "items-inside-ghost");
            release(studio, end);
            assertEquals(context.identityRegistry().getStableId(c), parent(studio, a));
            assertEquals(context.identityRegistry().getStableId(c), parent(studio, b));
            assertEquals(a, ((EntityNode) tree.findNode(c).getChildren().first()).getEntityId());

            tree.findNode(c).setExpanded(true);
            settle(studio);
            click(studio, b);
            end = point(studio, tree.findNode(a), .95f);
            begin(studio, b, end);
            assertEquals(context.identityRegistry().getStableId(c), plan(studio).destination().parentStableId());
            assertSame(tree.findNode(c), previewParent(studio));
            screenshot(studio, "items-sibling-ghost");
            release(studio, end);
            assertEquals(b, ((EntityNode) tree.findNode(c).getChildren().first()).getEntityId());
            context.historyManager().undo();
            settle(studio);
            assertEquals(a, ((EntityNode) tree.findNode(c).getChildren().first()).getEntityId());
            context.historyManager().redo();
            settle(studio);
            // The lower quarter of an expanded group means after the entire group, not inside it.
            click(studio, a);
            end = point(studio, tree.findNode(c), .08f);
            begin(studio, a, end);
            assertEquals(0, plan(studio).destination().parentStableId());
            screenshot(studio, "items-after-group-ghost");
            release(studio, end);
            assertEquals(0, parent(studio, a));
            assertEquals(context.identityRegistry().getStableId(c), parent(studio, b));
            context.historyManager().undo();
            settle(studio);
            tree.getSelection().clear();
            tree.getSelection().addAll(com.badlogic.gdx.utils.Array.with(tree.findNode(a), tree.findNode(b)));
            settle(studio);

            int empty = context.layerService().getLayerEntity(1);
            end = point(studio, tree.findNode(empty), .5f);
            begin(studio, a, end);
            screenshot(studio, "items-empty-layer-ghost");
            release(studio, end);
            assertEquals(0, parent(studio, a));
            assertEquals(1, context.world().getMapper(EntityIndexComponent.class).get(a).layerIndex);
            assertEquals(0, parent(studio, b));
            context.historyManager().undo();
            settle(studio);
            assertEquals(context.identityRegistry().getStableId(c), parent(studio, a));
            context.historyManager().redo();
            settle(studio);
            studio.getSceneService().saveProjectAndCurrentScene();
            int stable = context.identityRegistry().getStableId(a);
            open(studio, file);
            settle(studio);
            int restored = studio.getSceneEditorContext().identityRegistry().findByStableId(stable);
            assertEquals(1, studio.getSceneEditorContext().layerService().getEffectiveLayerIndex(restored));
            screenshot(studio, "items-reloaded");
        });
    }

    @Test
    public void normalizedGhostsRefusalsStaleDropAndCancellation() throws Exception {
        withStudio(900, (studio, root) -> {
            open(studio, project(studio, root.child("cancel")));
            var context = studio.getSceneEditorContext();
            int p = item(studio, "Parent", 30), child = item(studio, "Child", 20), q = item(studio, "Target", 10);
            context.world().getMapper(GameObjectMemberComponent.class).create(child).parentStableId = context.identityRegistry().getStableId(p);
            settle(studio);
            var tree = tree(studio);
            tree.getSelection().clear();
            tree.getSelection().addAll(com.badlogic.gdx.utils.Array.with(tree.findNode(p), tree.findNode(child)));
            settle(studio);
            int cursor = context.historyManager().getCursor();
            Vector2 end = point(studio, tree.findNode(q), .5f);
            begin(studio, p, end);
            assertEquals(List.of(context.identityRegistry().getStableId(p)), plan(studio).sources());
            var rows = (List<?>) field(tree, "preview");
            int ghosts = 0;
            for (Object row : rows) if ((boolean) field(row, "ghost")) ghosts++;
            assertEquals(1, ghosts);
            screenshot(studio, "items-normalized-ghost");
            studio.getUiStage().keyDown(Input.Keys.ESCAPE);
            release(studio, end);
            assertEquals(cursor, context.historyManager().getCursor());
            assertEquals(0, parent(studio, p));

            begin(studio, p, point(studio, tree.findNode(child), .5f));
            assertNull(plan(studio));
            assertNull(field(tree, "preview"));
            screenshot(studio, "items-refused");
            release(studio, point(studio, tree.findNode(child), .5f));
            assertEquals(cursor, context.historyManager().getCursor());
            begin(studio, p, end);
            context.world().getMapper(TransformComponent.class).get(q).x += 10; // No event/publication: final revalidation must refuse.
            release(studio, end);
            assertEquals(cursor, context.historyManager().getCursor());
            begin(studio, p, end);
            release(studio, new Vector2(900, 400));
            assertEquals(cursor, context.historyManager().getCursor());
            begin(studio, p, end);
            drag(studio, new Vector2(900, 400));
            drag(studio, end);
            assertNotNull("Re-entering the same position must restore the destination", plan(studio));
            studio.getUiStage().keyDown(Input.Keys.ESCAPE);
            release(studio, end);
            begin(studio, p, end);
            studio.getUiStage().cancelTouchFocus();
            settle(studio);
            assertNull(plan(studio));
            assertEquals(cursor, context.historyManager().getCursor());
            begin(studio, p, end);
            studio.getItemTreePanel().bindSceneContext(context);
            release(studio, end);
            assertNull(plan(studio));
            assertEquals(cursor, context.historyManager().getCursor());
            // Ordinary release is still selection, and sub-threshold motion is still a click.
            Vector2 click = point(studio, tree.findNode(q), .5f);
            down(studio, click);
            drag(studio, new Vector2(click.x + 2, click.y));
            release(studio, click);
            assertEquals(q, context.selectionService().getFirstSelectedEntityId());
        });
    }

    @Test
    public void drawableBodyParentAndIndependentHitchSurviveRealStudioWorkflows() throws Exception {
        withStudio(900, (studio, temporary) -> {
            var projectFile = project(studio, temporary.child("composition"));
            var config = games.pixscape.studio.configuration.ProjectConfig.ProjectIO.loadProject(projectFile);
            config.getCurrentSceneMeta().physicsEnabled = true;
            config.getCurrentSceneMeta().gravityY = 0f;
            games.pixscape.studio.configuration.ProjectConfig.ProjectIO.saveProject(config, projectFile);
            var db = games.pixscape.studio.asset.AssetMetaDatabase.load(projectFile.parent().child("assets.json"));
            String[] images = {"car.png", "badge.png", "trailer.png"};
            for (int i = 0; i < images.length; i++) {
                db.registerIfAbsent(games.pixscape.studio.asset.AssetType.IMAGE, "images/" + images[i],
                        "orig/images/" + images[i], games.pixscape.studio.asset.AssetMeta.AssetScope.USER);
                Pixmap image = new Pixmap(i == 1 ? 36 : 150, i == 1 ? 36 : 76, Pixmap.Format.RGBA8888);
                image.setColor(i == 0 ? .15f : .95f, i == 1 ? .8f : .35f, i == 0 ? .9f : .12f, 1f);
                image.fill();
                image.setColor(.92f, .95f, 1f, 1f);
                image.drawRectangle(3, 3, image.getWidth() - 6, image.getHeight() - 6);
                PixmapIO.writePNG(projectFile.parent().child("orig/images/" + images[i]), image);
                image.dispose();
            }
            db.save(projectFile.parent().child("assets.json"));
            open(studio, projectFile);
            var canvas = studio.getCanvas();
            var context = studio.getSceneEditorContext();
            var world = context.world();
            var history = context.historyManager();
            var ids = context.identityRegistry();
            var ops = canvas.getEditorOps();
            int car = ops.createStandaloneSprite("car.png", -140f, 30f, "Car / visual + body + children");
            int badge = ops.createStandaloneSprite("badge.png", -110f, 55f, "Child visual");
            int trailer = ops.createStandaloneSprite("trailer.png", 110f, 30f, "Independent trailer");
            assertTrue(car >= 0 && badge >= 0 && trailer >= 0);
            settle(studio);
            // Real Items drag onto the middle of a drawable row promotes that very row.
            click(studio, badge);
            int cursor = history.getCursor();
            Vector2 target = point(studio, tree(studio).findNode(car), .5f);
            begin(studio, badge, target);
            assertNotNull(plan(studio));
            release(studio, target);
            assertEquals(cursor + 1, history.getCursor());
            assertTrue(world.getMapper(GameObjectComponent.class).has(car));
            assertEquals(ids.getStableId(car), parent(studio, badge));
            assertTrue(studio.undoActiveDocument());
            settle(studio);
            assertFalse(world.getMapper(GameObjectComponent.class).has(car));
            assertTrue(studio.redoActiveDocument());
            settle(studio);
            for (int body : new int[]{car, trailer}) {
                history.execute(new games.pixscape.studio.history.commands.AddPhysicsBodyCommand(world,
                        history.historyIds(), canvas.getPhysicsService(), body,
                        games.pixscape.runtime.component.physics.PhysicsBodyComponent.DYNAMIC, true));
            }
            settle(studio);
            int hitch = ops.createJoint(games.pixscape.runtime.component.physics.PhysicsJointComponent.TYPE_DISTANCE,
                    car, trailer, 0f, 30f);
            settle(studio);
            assertTrue(hitch >= 0);
            assertEquals(0, parent(studio, trailer));
            var bodies = world.getMapper(games.pixscape.runtime.component.physics.PhysicsRuntimeBodyComponent.class);
            assertNotNull(bodies.get(car).body);
            click(studio, car);
            settle(studio);
            canvas.focusCameraAt(130f, 20f);
            screenshot(studio, "composition-witness");
            var picker = world.getSystem(games.pixscape.studio.system.PickingSystem.class);
            var hit = picker.getClass().getDeclaredMethod("findTopmostObbHit", float.class, float.class);
            hit.setAccessible(true);
            assertEquals(car, ((Integer) hit.invoke(picker, -190f, 20f)).intValue());
            // Exercise the live placement dialog and its normal Stage button listener.
            var menu = field(canvas, "contextMenu");
            var show = menu.getClass().getDeclaredMethod("showCompositionPlacementDialog", com.badlogic.gdx.utils.IntArray.class);
            show.setAccessible(true);
            Vector2 before = new Vector2(bodies.get(car).body.getPosition());
            show.invoke(menu, com.badlogic.gdx.utils.IntArray.with(car, trailer));
            for (int i = 0; i < 4; i++) {
                studio.getUiStage().act(.6f);
            }
            settle(studio);
            com.kotcrab.vis.ui.widget.VisDialog dialog = null;
            for (Actor actor : studio.getUiStage().getActors()) {
                if (actor instanceof com.kotcrab.vis.ui.widget.VisDialog candidate
                        && candidate.getTitleLabel().getText().toString().equals("Place composition")) {
                    dialog = candidate;
                }
            }
            assertNotNull(dialog);
            ((com.kotcrab.vis.ui.widget.VisTextField) field(dialog, "dx")).setText("40");
            ((com.kotcrab.vis.ui.widget.VisTextField) field(dialog, "angle")).setText("12");
            screenshot(studio, "composition-placement-dialog");
            Actor place = findButton(dialog, "Place");
            Vector2 button = studio.getUiStage().stageToScreenCoordinates(place.localToStageCoordinates(
                    new Vector2(place.getWidth() / 2, place.getHeight() / 2)));
            down(studio, button);
            release(studio, button);
            finishDialogActions(studio);
            screenshot(studio, "composition-after-placement");
            assertEquals("Place Composition", history.peekUndoLabel());
            assertNotEquals(before, bodies.get(car).body.getPosition());
            studio.undoActiveDocument();
            settle(studio);
            assertEquals(before, bodies.get(car).body.getPosition());
            studio.redoActiveDocument();
            settle(studio);
            // Incomplete physical transfer is rejected; explicit visual copy keeps the source joint intact.
            context.selectionService().selectOnly(car);
            context.selectionService().selectAdd(trailer);
            assertTrue(canvas.getClipboardService().copySelection());
            Object previousClipboard = field(field(canvas.getClipboardService(), "content"), "graph");
            context.selectionService().selectOnly(car);
            assertFalse(canvas.getClipboardService().copySelection());
            assertSame(previousClipboard, field(field(canvas.getClipboardService(), "content"), "graph"));
            finishDialogActions(studio);
            screenshot(studio, "composition-copy-diagnostic");
            for (Actor actor : new com.badlogic.gdx.utils.Array<>(studio.getUiStage().getActors())) {
                if (actor instanceof com.kotcrab.vis.ui.widget.VisDialog modal) {
                    modal.hide();
                }
            }
            finishDialogActions(studio);
            var exported = projectFile.parent().child("gameobjects/car.gameobject");
            assertThrows(IllegalArgumentException.class, () -> canvas.getGameObjectAssetService().saveExistingGameObjectAsAsset(exported,
                    projectFile.parent().child("gameobjects/car.png"), "gameobjects/car.gameobject"));
            assertFalse(exported.exists());
            assertTrue(canvas.getClipboardService().copyVisualSelection());
            assertTrue(canvas.getClipboardService().paste());
            settle(studio);
            int duplicate = context.selectionService().getFirstSelectedEntityId();
            assertNotEquals(car, duplicate);
            assertTrue(world.getMapper(GameObjectComponent.class).has(duplicate));
            assertFalse(world.getMapper(games.pixscape.runtime.component.physics.PhysicsBodyComponent.class).has(duplicate));
            assertTrue(studio.undoActiveDocument());
            settle(studio);
            // Body deletion removes the hitch but keeps its opposite object; undo restores both resources.
            int carStable = ids.getStableId(car), trailerStable = ids.getStableId(trailer);
            long hitchHistory = history.historyIds().historyIdOfEntity(hitch);
            ops.deleteEntities(com.badlogic.gdx.utils.IntArray.with(car));
            settle(studio);
            assertTrue(world.getEntityManager().isActive(trailer));
            assertEquals(-1, history.historyIds().entityOfHistoryId(hitchHistory));
            studio.undoActiveDocument();
            settle(studio);
            car = ids.findByStableId(carStable);
            trailer = ids.findByStableId(trailerStable);
            hitch = history.historyIds().entityOfHistoryId(hitchHistory);
            assertNotNull(bodies.get(car).body);
            assertNotNull(world.getMapper(games.pixscape.runtime.component.physics.PhysicsRuntimeJointComponent.class).get(hitch).joint);
            // The placement command resolves restored Body identities and existing History joint identities.
            assertTrue(studio.undoActiveDocument());
            settle(studio);
            assertEquals(before, bodies.get(car).body.getPosition());
            assertTrue(studio.redoActiveDocument());
            settle(studio);
            var sceneFile = projectFile.parent().child("scenes/" + context.sceneMeta().getFile());
            games.pixscape.studio.service.SceneService.saveScene(world, sceneFile, false);
            games.pixscape.studio.configuration.ProjectConfig.ProjectIO.saveProject(
                    games.pixscape.studio.configuration.ProjectConfig.getInstance(), projectFile);
            open(studio, projectFile);
            settle(studio);
            var restored = studio.getSceneEditorContext();
            int reloadedCar = restored.identityRegistry().findByStableId(carStable);
            int reloadedHitch = restored.world().getAspectSubscriptionManager().get(com.artemis.Aspect.all(
                    games.pixscape.runtime.component.physics.PhysicsJointComponent.class)).getEntities().get(0);
            assertTrue(restored.world().getMapper(GameObjectComponent.class).has(reloadedCar));
            assertTrue(restored.world().getMapper(TextureRegionComponent.class).has(reloadedCar));
            assertNotNull(restored.world().getMapper(games.pixscape.runtime.component.physics.PhysicsRuntimeJointComponent.class)
                    .get(reloadedHitch).joint);
            studio.getCanvas().focusCameraAt(100f, 20f);
            click(studio, reloadedCar);
            settle(studio);
            assertEquals(reloadedCar, restored.selectionService().getFirstSelectedEntityId());
            screenshot(studio, "composition-reloaded");
            String destination = System.getenv("PIXSCAPE_COMPOSITION_WITNESS_DIR");
            if (destination != null) {
                projectFile.parent().copyTo(new com.badlogic.gdx.files.FileHandle(destination));
            }
        });
    }

    private static void finishDialogActions(StudioApplicationAdapter studio) {
        for (int i = 0; i < 4; i++) {
            studio.getUiStage().act(.6f);
        }
        settle(studio);
    }

    private static Actor findButton(Actor actor, String text) {
        if (actor instanceof com.badlogic.gdx.scenes.scene2d.ui.TextButton button
                && button.getText().toString().equals(text)) {
            return actor;
        }
        if (actor instanceof com.badlogic.gdx.scenes.scene2d.Group group) {
            for (Actor child : group.getChildren()) {
                Actor found = findButton(child, text);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static int item(StudioApplicationAdapter studio, String name, int z) {
        int entity = studio.getCanvas().getEditorOps().createGameObject(0, 0);
        var world = studio.getSceneEditorContext().world();
        world.getMapper(PixscapeIdentityComponent.class).get(entity).name = name;
        world.getMapper(EntityIndexComponent.class).get(entity).zIndex = z;
        return entity;
    }

    private static int child(StudioApplicationAdapter studio, String name, int parent) {
        int entity = item(studio, name, 0);
        var context = studio.getSceneEditorContext();
        context.world().getMapper(GameObjectMemberComponent.class).create(entity).parentStableId =
                context.identityRegistry().getStableId(parent);
        return entity;
    }

    private static int parent(StudioApplicationAdapter studio, int entity) {
        var m = studio.getSceneEditorContext().world().getMapper(GameObjectMemberComponent.class).getSafe(entity, null);
        return m == null ? 0 : m.parentStableId;
    }

    private static IdVisTree tree(StudioApplicationAdapter studio) throws Exception {
        return (IdVisTree) field(studio.getItemTreePanel(), "tree");
    }

    private record TreeViewport(float bottom, float height, float visibleHeight, float treeY) {
    }

    private static TreeViewport viewport(StudioApplicationAdapter studio) throws Exception {
        var scroll = (ScrollPane) field(studio.getItemTreePanel(), "scroller");
        return new TreeViewport(scroll.localToStageCoordinates(new Vector2()).y, scroll.getHeight(),
                scroll.getScrollHeight(), tree(studio).localToStageCoordinates(new Vector2()).y);
    }

    private static int parentAccent(StudioApplicationAdapter studio) throws Exception {
        var tree = tree(studio);
        float y = displayedPoint(studio, previewParent(studio), .5f).y;
        var scroll = (ScrollPane) field(studio.getItemTreePanel(), "scroller");
        float x = studio.getUiStage().stageToScreenCoordinates(scroll.localToStageCoordinates(new Vector2(2, 0))).x;
        int px = Math.round(x * Gdx.graphics.getBackBufferWidth() / Gdx.graphics.getWidth());
        int py = Math.round(y * Gdx.graphics.getBackBufferHeight() / Gdx.graphics.getHeight());
        byte[] pixel = com.badlogic.gdx.utils.ScreenUtils.getFrameBufferPixels(
                px, Gdx.graphics.getBackBufferHeight() - 1 - py, 1, 1, false);
        return (pixel[1] & 255) - (pixel[0] & 255);
    }

    private static EntityNode previewParent(StudioApplicationAdapter studio) throws Exception {
        Object row = field(tree(studio), "previewParent");
        return row == null ? null : (EntityNode) field(row, "node");
    }

    private static final class HoverClock implements java.util.function.LongSupplier {
        private final StudioApplicationAdapter studio;
        private long nanos;

        HoverClock(StudioApplicationAdapter studio) throws Exception {
            this.studio = studio;
            Object controller = field(studio.getItemTreePanel(), "itemMoves");
            var clock = controller.getClass().getDeclaredField("nanoTime");
            clock.setAccessible(true);
            clock.set(controller, this);
        }

        @Override
        public long getAsLong() {
            return nanos;
        }

        void advance(long millis) {
            advance(millis, 0f);
        }

        void advance(long millis, float delta) {
            nanos += java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis);
            studio.getUiStage().act(delta);
        }
    }

    private static ItemMovePreparation.Prepared plan(StudioApplicationAdapter studio) throws Exception {
        return (ItemMovePreparation.Prepared) field(field(studio.getItemTreePanel(), "itemMoves"), "prepared");
    }

    private static Vector2 point(StudioApplicationAdapter studio, EntityNode node, float y) {
        Actor actor = node.getActor();
        return studio.getUiStage().stageToScreenCoordinates(actor.localToStageCoordinates(new Vector2(Math.max(5, actor.getWidth() / 2), actor.getHeight() * y)));
    }

    private static Vector2 displayedPoint(StudioApplicationAdapter studio, EntityNode node, float y) throws Exception {
        var tree = tree(studio);
        List<?> rows = (List<?>) field(tree, "preview");
        if (rows != null) for (Object row : rows)
            if (field(row, "node") == node && !(boolean) field(row, "ghost")) {
                float top = (float) field(row, "top"), height = (float) field(row, "height");
                return studio.getUiStage().stageToScreenCoordinates(tree.localToStageCoordinates(new Vector2(node.getActor().getX() + 10, top - height * (1 - y))));
            }
        return point(studio, node, y);
    }

    private static Vector2 ghostPoint(StudioApplicationAdapter studio, EntityNode node, float fraction) throws Exception {
        var tree = tree(studio);
        for (Object row : (List<?>) field(tree, "preview")) {
            if (field(row, "node") == node && (boolean) field(row, "ghost")) {
                float y = (float) field(row, "top") - (float) field(row, "height") * (1 - fraction);
                return studio.getUiStage().stageToScreenCoordinates(tree.localToStageCoordinates(new Vector2(110, y)));
            }
        }
        throw new AssertionError("Missing ghost for " + node.getLabel().getText());
    }

    private static void settle(StudioApplicationAdapter studio) {
        EventFlow.i().flush();
        studio.render();
        studio.render();
    }

    private static void click(StudioApplicationAdapter studio, int entity) throws Exception {
        Vector2 p = point(studio, tree(studio).findNode(entity), .5f);
        down(studio, p);
        release(studio, p);
    }

    private static void modifiedClick(StudioApplicationAdapter studio, int entity, int key) throws Exception {
        Input original = Gdx.input;
        Gdx.input = (Input) java.lang.reflect.Proxy.newProxyInstance(Input.class.getClassLoader(), new Class<?>[]{Input.class}, (proxy, method, args) ->
                method.getName().equals("isKeyPressed") && (int) args[0] == key ? true : method.invoke(original, args));
        try {
            click(studio, entity);
        } finally {
            Gdx.input = original;
        }
    }

    private static void down(StudioApplicationAdapter studio, Vector2 p) {
        assertTrue(studio.getUiStage().touchDown(Math.round(p.x), Math.round(p.y), 0, Input.Buttons.LEFT));
    }

    private static void drag(StudioApplicationAdapter studio, Vector2 p) {
        studio.getUiStage().touchDragged(Math.round(p.x), Math.round(p.y), 0);
    }

    private static void begin(StudioApplicationAdapter studio, int entity, Vector2 p) throws Exception {
        down(studio, point(studio, tree(studio).findNode(entity), .5f));
        drag(studio, p);
    }

    private static void release(StudioApplicationAdapter studio, Vector2 p) {
        studio.getUiStage().touchUp(Math.round(p.x), Math.round(p.y), 0, Input.Buttons.LEFT);
        settle(studio);
    }
}
