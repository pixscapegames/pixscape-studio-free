package games.pixscape.studio.ui.contextmenu;

import com.artemis.ComponentMapper;
import com.artemis.World;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.math.Vector2;
import com.badlogic.gdx.scenes.scene2d.Actor;
import com.badlogic.gdx.scenes.scene2d.InputEvent;
import com.badlogic.gdx.scenes.scene2d.InputListener;
import com.badlogic.gdx.scenes.scene2d.Stage;
import com.badlogic.gdx.scenes.scene2d.utils.ClickListener;
import com.badlogic.gdx.utils.IntArray;
import com.kotcrab.vis.ui.widget.*;
import games.pixscape.runtime.component.TiledLayerComponent;
import games.pixscape.runtime.component.physics.PhysicsBodyComponent;
import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.runtime.component.physics.PhysicsShapesComponent;
import games.pixscape.runtime.component.spatial.SpatialBlocksComponent;
import games.pixscape.runtime.physics.PhysicsGeometryData;
import games.pixscape.runtime.physics.PhysicsShapeData;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.event.EventFlow;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.ops.EditorOps;
import games.pixscape.studio.service.*;
import games.pixscape.studio.service.gameobject.GameObjectAssetService;
import games.pixscape.studio.service.physics.PhysicsSelectionService;
import games.pixscape.studio.service.spatial.SpatialBlockPlacementTarget;
import games.pixscape.studio.service.spatial.SpatialBlockSelectionService;
import games.pixscape.studio.service.spatial.SpatialTileSelectionService;
import games.pixscape.studio.ui.layer.AddTiledMapDialog;
import games.pixscape.studio.ui.main.WorldCanvas;
import games.pixscape.studio.ui.modal.Dialogs;
import games.pixscape.studio.ui.modal.StudioDialog;

public final class StudioContextMenu extends InputListener {
    private static final boolean DEBUG_WHEEL_CREATE = Boolean.getBoolean("pixscape.debug.wheelJointCreate");

    private final Stage stage;
    private games.pixscape.studio.service.tiled.TiledObjectEditor objectEditor;
    private SelectionService selectionService;
    private PhysicsSelectionService physicsSelectionService;
    private SpatialBlockSelectionService spatialBlockSelectionService;
    private SpatialTileSelectionService spatialTileSelectionService;
    private LayerService layerService;
    private ClipboardService clipboardService;
    private World world;
    private final CoordSpaces coordSpaces;
    private final StudioEditingModeService editingModeService;

    private ComponentMapper<PhysicsBodyComponent> mBody;
    private ComponentMapper<PhysicsJointComponent> mJointBase;

    private final PopupMenu menu = new PopupMenu();
    private final Vector2 lastRightClickWorld = new Vector2();
    private final Vector2 tmpStage = new Vector2();
    private SpatialBlockPlacementTarget lastRightClickSpatialTarget = SpatialBlockPlacementTarget.invalid();
    private EditorOps ops;
    private games.pixscape.studio.history.HistoryManager history;

    private GameObjectAssetService gameObjectAssetService;

    private final int MY_TAG = EventFlow.tag(this);

    public StudioContextMenu(WorldCanvas canvas, Stage stage) {
        this.stage = stage;
        this.coordSpaces = canvas.getCoordSpaces();
        this.editingModeService = canvas.getStudioEditingModeService();
        bindSceneContext(canvas);
    }

    public void bindSceneContext(WorldCanvas canvas) {
        this.world = canvas.getEcsWorld();
        this.objectEditor = canvas.getTiledObjectEditor();
        this.selectionService = canvas.getSelectionService();
        this.physicsSelectionService = canvas.getPhysicsSelectionService();
        this.spatialBlockSelectionService = canvas.getSpatialBlockSelectionService();
        this.spatialTileSelectionService = canvas.getSpatialTileSelectionService();
        this.layerService = canvas.getLayerService();
        this.clipboardService = canvas.getClipboardService();
        this.ops = canvas.getEditorOps();
        this.history = canvas.getHistoryManager();

        this.mBody = world.getMapper(PhysicsBodyComponent.class);
        this.mJointBase = world.getMapper(PhysicsJointComponent.class);

        this.gameObjectAssetService = canvas.getGameObjectAssetService();
    }

    @Override
    public boolean touchDown(InputEvent event, float x, float y, int pointer, int button) {
        if (button != Input.Buttons.RIGHT) return false;
        if (!editingModeService.allowsWorldEditingActions()) return false;

        // Only open the global context menu when right-clicking on the stage background.
        // If a UI widget is the target, let that widget handle the event.
        if (event.getTarget() != null && event.getTarget() != stage.getRoot()) {
            return false;
        }

        storeClickWorld(event);
        storeSpatialPlacementTargetSnapshot();
        buildMenu();

        if (!hasEnabledMenuItems(menu)) {
            return false;
        }

        menu.showMenu(stage, event.getStageX(), event.getStageY());
        return true;
    }

    private static boolean hasEnabledMenuItems(PopupMenu menu) {
        if (menu == null) return false;

        for (Actor child : menu.getChildren()) {
            if (child instanceof MenuItem item && !item.isDisabled()) {
                return true;
            }
        }
        return false;
    }

    private void showObjectVertexMenu() {
        if (objectEditor == null) {
            return;
        }
        int entity = selectionService.getFirstSelectedEntityId();
        int vertex = objectEditor.vertexAt(lastRightClickWorld.x, lastRightClickWorld.y, coordSpaces.worldUnitsPerPixel());
        int edge = objectEditor.edgeAt(lastRightClickWorld.x, lastRightClickWorld.y, coordSpaces.worldUnitsPerPixel());
        float x = lastRightClickWorld.x, y = lastRightClickWorld.y;
        if (vertex >= 0) {
            MenuItem remove = new MenuItem("Remove vertex");
            remove.setDisabled(world.getMapper(games.pixscape.runtime.component.PolygonComponent.class)
                    .get(entity).vertices.length <= 6);
            remove.addListener(new ClickListener() {
                @Override public void clicked(InputEvent event, float itemX, float itemY) {
                    if (!remove.isDisabled()) {
                        objectEditor.removeVertex(entity, vertex);
                    }
                }
            });
            menu.addItem(remove);
        } else if (edge >= 0) {
            MenuItem insert = new MenuItem("Add vertex");
            insert.addListener(new ClickListener() {
                @Override public void clicked(InputEvent event, float itemX, float itemY) {
                    objectEditor.insertVertex(entity, edge, x, y);
                }
            });
            menu.addItem(insert);
        }
    }

    private void buildMenu() {
        menu.clear();
        if (showCornerProfileMenu()) return;
        if (showSpatialBlocksMenu()) {
            return;
        }
        showObjectVertexMenu();
        showEditMenu();
        showShapeMenu();
        showAddTiledMapMenu();
        showAddLightMenu();
        showJointsMenu();
    }

    private boolean showSpatialBlocksMenu() {
        if (spatialBlockSelectionService == null || !spatialBlockSelectionService.isEditingActive()) {
            return false;
        }

        int layerEntityId = spatialBlockSelectionService.getEditingMapEntityId();
        if (layerEntityId < 0) return false;

        var corner = world.getSystem(games.pixscape.studio.system.PickingSystem.class)
                .inspectCornerAt(lastRightClickWorld.x, lastRightClickWorld.y);
        addCornerItem(corner.actionLabel(), corner.reason(), () -> {
            if (corner.open()) spatialBlockSelectionService.setCornerProfile(corner);
        });

        if (spatialTileSelectionService != null && spatialTileSelectionService.hasSelection()) {
            MenuItem createFromTiles = new MenuItem("Create volume from selected tiles");
            String validationMessage = spatialTileSelectionValidationMessage(layerEntityId);
            if (validationMessage != null) {
                createFromTiles.setDisabled(true);
                Tooltip tip = new Tooltip.Builder(validationMessage)
                        .target(createFromTiles)
                        .build();
                tip.setAppearDelayTime(0f);
            }
            createFromTiles.addListener(new ClickListener() {
                @Override
                public void clicked(InputEvent event, float x, float y) {
                    if (createFromTiles.isDisabled()) {
                        event.handle();
                        return;
                    }
                    ops.createSpatialBlockFromSelectedTiles();
                    event.handle();
                }
            });
            menu.addItem(createFromTiles);

            MenuItem clearTileSelection = new MenuItem("Clear Spatial Tile Selection");
            clearTileSelection.addListener(new ClickListener() {
                @Override
                public void clicked(InputEvent event, float x, float y) {
                    ops.clearSpatialTileSelection();
                    event.handle();
                }
            });
            menu.addItem(clearTileSelection);
            menu.addSeparator();
        }

        MenuItem addBlock = new MenuItem("Add volume");
        addBlock.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                SpatialBlockPlacementTarget target = lastRightClickSpatialTarget;
                if (target != null && target.valid() && target.tiledLayerEntity() == layerEntityId) {
                    ops.addSpatialBlock(layerEntityId, target);
                } else {
                    ops.addSpatialBlock(layerEntityId, lastRightClickWorld.x, lastRightClickWorld.y);
                }
                event.handle();
            }
        });
        menu.addItem(addBlock);

        appendSpatialLinkItems(menu, world, history, spatialBlockSelectionService, stage, layerEntityId);
        MenuItem deleteBlock = new MenuItem("Delete selected volume");
        deleteBlock.setDisabled(!spatialBlockSelectionService.hasSelectedBlock());
        deleteBlock.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                ops.deleteSelectedSpatialBlock();
                event.handle();
            }
        });
        menu.addItem(deleteBlock);

        return true;
    }

    private boolean showCornerProfileMenu() {
        if (spatialBlockSelectionService == null) return false;
        games.pixscape.studio.service.spatial.CornerProfileEditSession edit = spatialBlockSelectionService.cornerProfile();
        edit.synchronize();
        if (!edit.active()) return false;
        // A context click cancels the detached gesture before offering topology changes.
        edit.cancelGesture();
        float tolerance = coordSpaces.pixelsToWorld(8);
        int vertex = edit.pickVertex(lastRightClickWorld.x, lastRightClickWorld.y, tolerance);
        int segment = edit.pickSegment(lastRightClickWorld.x, lastRightClickWorld.y, tolerance);
        if (vertex >= 0)
            addCornerItem("Remove vertex", vertex == 0 || vertex == edit.vertexCount() - 1 ? "Endpoint locked to wall join" :
                    edit.vertexCount() <= 4 ? "Minimum: 3 segments" : null, () -> edit.remove(vertex));
        else if (segment >= 0)
            addCornerItem("Add vertex", edit.vertexCount() >= 9 ? "Maximum: 8 segments" : null, () -> edit.add(segment));
        addCornerItem("Reset profile", null, edit::reset);
        addCornerItem("Remove corner profile (all occurrences of this asset in this map)", null, edit::removeProfile);
        addCornerItem("Exit corner profile", null, () -> world.getSystem(games.pixscape.studio.system.PickingSystem.class).exitCornerProfile());
        return true;
    }

    private void addCornerItem(String title, String reason, Runnable action) {
        MenuItem item = new MenuItem(title);
        item.setDisabled(reason != null);
        if (reason != null) {
            // Disabled items may not receive hover; keep the explanation visible in the menu.
            MenuItem explanation = new MenuItem(reason);
            explanation.setDisabled(true);
            menu.addItem(item);
            menu.addItem(explanation);
            return;
        }
        item.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                action.run();
                event.handle();
            }
        });
        menu.addItem(item);
    }

    public static void appendSpatialLinkItems(PopupMenu menu, World world,
                                              games.pixscape.studio.history.HistoryManager history,
                                              SpatialBlockSelectionService selection, Stage stage, int layerEntityId) {
        IntArray ids = selection.selectedBlockIds();
        SpatialBlocksComponent component = world.getMapper(SpatialBlocksComponent.class).getSafe(layerEntityId, null);
        if (ids.size == 1 && component != null) {
            MenuItem join = new MenuItem("Connect to wall");
            join.addListener(new ClickListener() {
                @Override
                public void clicked(InputEvent event, float x, float y) {
                    new games.pixscape.studio.ui.modal.SpatialVerticalJoinDialog(world, history, selection, layerEntityId, ids.first()).show(stage);
                    event.handle();
                }
            });
            menu.addItem(join);
        }
        if (ids.size == 2 && component != null) {
            addSpatialLinkAction(menu, world, history, stage, layerEntityId, ids.get(0), ids.get(1), false);
            MenuItem match = new MenuItem("Match thickness");
            new Tooltip.Builder("Copy thickness from the first selected volume to the second. Connected walls follow the existing thickness rules.")
                    .target(match).build();
            match.addListener(new ClickListener() {
                @Override
                public void clicked(InputEvent event, float x, float y) {
                    String reason = games.pixscape.studio.service.spatial.SpatialVolumeLinkAction.matchThickness(
                            world, history, layerEntityId, ids.get(0), ids.get(1));
                    if (reason != null) {
                        Dialogs.showOKDialog(stage, "Match thickness", reason);
                    }
                    event.handle();
                }
            });
            menu.addItem(match);
        } else if (ids.size == 1) {
            MenuItem hint = new MenuItem("Ctrl-click another volume to link");
            hint.setDisabled(true);
            menu.addItem(hint);
        }
        if (component != null && ids.size > 0) {
            games.pixscape.runtime.spatial.SpatialBlockLink candidate = null;
            int count = 0;
            for (games.pixscape.runtime.spatial.SpatialBlockLink edge : component.links) {
                if (!ids.contains(edge.firstBlockId) && !ids.contains(edge.secondBlockId)) {
                    continue;
                }
                if (ids.size == 2 && !(ids.contains(edge.firstBlockId) && ids.contains(edge.secondBlockId))) {
                    continue;
                }
                candidate = edge;
                count++;
            }
            if (count == 1) {
                addSpatialLinkAction(menu, world, history, stage, layerEntityId, candidate.firstBlockId, candidate.secondBlockId, true);
            } else if (count > 1) {
                // Keep pair-wise scope: never silently turn several indistinguishable entries into "unlink all".
                MenuItem unlink = new MenuItem("Unlink volume");
                unlink.setDisabled(true);
                menu.addItem(unlink);
                MenuItem hint = new MenuItem("Select the two linked volumes to unlink");
                hint.setDisabled(true);
                menu.addItem(hint);
            }
        }
    }

    private static void addSpatialLinkAction(PopupMenu menu, World world,
                                              games.pixscape.studio.history.HistoryManager history,
                                              Stage stage, int map, int first, int second, boolean unlink) {
        String title = unlink ? "Unlink volume" : "Link volume";
        MenuItem item = new MenuItem(title);
        if (!unlink) {
            new Tooltip.Builder("The first selected volume is the fixed reference. Connected volumes follow the existing linking rules.")
                    .target(item).build();
        }
        item.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                String reason = games.pixscape.studio.service.spatial.SpatialVolumeLinkAction.apply(
                        world, history, map, first, second, unlink);
                if (reason != null) {
                    Dialogs.showOKDialog(stage, title, reason);
                }
                event.handle();
            }
        });
        menu.addItem(item);
    }

    private String spatialTileSelectionValidationMessage(int layerEntityId) {
        if (world == null || spatialTileSelectionService == null) return null;
        TiledLayerComponent tiled = world.getMapper(TiledLayerComponent.class).getSafe(layerEntityId, null);
        SpatialBlocksComponent walls = world.getMapper(SpatialBlocksComponent.class).getSafe(layerEntityId, null);
        return tiled != null
                ? spatialTileSelectionService.validationMessage(
                tiled.data, walls, tiled.defaultTileAltitude, tiled.defaultTileHeight)
                : spatialTileSelectionService.validationMessage(null);
    }

    private void showShapeMenu() {
        if (physicsSelectionService == null || ops == null) return;

        int bodyEid = physicsSelectionService.getFocusedBodyEid();

        // Useful fallback for the static body owned by the active Tiled map.
        if (bodyEid < 0) {
            int activeMapId = selectionService.getTiledMapEditingTargetEntityId();
            if (activeMapId >= 0 && mBody.has(activeMapId)) {
                bodyEid = activeMapId;
            }
        }

        if (bodyEid < 0) return;

        PhysicsShapesComponent fixtures =
                world.getMapper(PhysicsShapesComponent.class).getSafe(bodyEid, null);

        int physicsShapeId = physicsSelectionService.getSelectedPhysicsShapeId();
        PhysicsShapeData selectedFixture = null;

        if (physicsShapeId > 0 && fixtures != null && fixtures.shapes != null) {
            for (int i = 0, n = fixtures.shapes.size; i < n; i++) {
                PhysicsShapeData f = fixtures.shapes.get(i);
                if (f == null) continue;
                if (f.physicsShapeId == physicsShapeId) {
                    selectedFixture = f;
                    break;
                }
            }
        }

        MenuItem addBoxShape = new MenuItem("Add box shape");
        int finalBodyEid = bodyEid;
        addBoxShape.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                physicsSelectionService.focusBody(finalBodyEid);
                physicsSelectionService.clearSelectionOnly();
                ops.addBoxFixture(finalBodyEid, lastRightClickWorld.x, lastRightClickWorld.y);
                event.handle();
            }
        });
        menu.addItem(addBoxShape);

        MenuItem addCircleShape = new MenuItem("Add circle shape");
        addCircleShape.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                physicsSelectionService.focusBody(finalBodyEid);
                physicsSelectionService.clearSelectionOnly();
                ops.addCircleFixture(finalBodyEid, lastRightClickWorld.x, lastRightClickWorld.y);
                event.handle();
            }
        });
        menu.addItem(addCircleShape);

        MenuItem addPolygonShape = new MenuItem("Add polygon shape");
        addPolygonShape.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                physicsSelectionService.focusBody(finalBodyEid);
                physicsSelectionService.clearSelectionOnly();
                ops.beginAddPolygonFixture(finalBodyEid, lastRightClickWorld.x, lastRightClickWorld.y);
                event.handle();
            }
        });
        menu.addItem(addPolygonShape);

        if (selectedFixture != null
                && selectedFixture.geometry != null
                && selectedFixture.geometry.shapeType == PhysicsGeometryData.SHAPE_POLYGON) {
            menu.addSeparator();

            MenuItem editPolygon = new MenuItem("Edit polygon");
            editPolygon.addListener(new ClickListener() {
                @Override
                public void clicked(InputEvent event, float x, float y) {
                    physicsSelectionService.focusBody(finalBodyEid);
                    ops.beginEditPolygonFixture(finalBodyEid, physicsShapeId);
                    event.handle();
                }
            });
            menu.addItem(editPolygon);
        }

        if (selectedFixture != null && selectedFixture.geometry != null) {
            if (selectedFixture.geometry.shapeType != PhysicsGeometryData.SHAPE_POLYGON) {
                menu.addSeparator();
            }

            MenuItem deleteShape = new MenuItem("Delete shape");
            deleteShape.addListener(new ClickListener() {
                @Override
                public void clicked(InputEvent event, float x, float y) {
                    physicsSelectionService.focusBody(finalBodyEid);
                    ops.deleteFixture(finalBodyEid, physicsShapeId);
                    event.handle();
                }
            });
            menu.addItem(deleteShape);
        }
    }

    private void showAddLightMenu() {
        var submit = world.getSystem(games.pixscape.studio.system.StudioRenderSubmitSystem.class);
        if (submit != null && !submit.isLightingEnabled()) return;
        IntArray selection = selectionService.getSelectionSnapshot();
        boolean hasJointSelected = selection.size == 1 && mJointBase.has(selection.get(0));
        boolean hasActiveLayer = layerService != null
                && layerService.isLayerEntity(selectionService.getActivelayerId());

        if (!hasJointSelected && hasActiveLayer) {
            PopupMenu addLightSub = new PopupMenu();
            MenuItem addPoint = new MenuItem("Point Light");
            addPoint.addListener(new ClickListener() {
                @Override
                public void clicked(InputEvent event, float x, float y) {
                    int eid = ops.createPointLight(lastRightClickWorld.x, lastRightClickWorld.y);
                    selectionService.selectOnly(eid);
                }
            });
            addLightSub.addItem(addPoint);

            MenuItem addCone = new MenuItem("Cone Light");
            addCone.addListener(new ClickListener() {
                @Override
                public void clicked(InputEvent event, float x, float y) {
                    int eid = ops.createConeLight(lastRightClickWorld.x, lastRightClickWorld.y);
                    selectionService.selectOnly(eid);
                }
            });
            addLightSub.addItem(addCone);

            PopupMenu addSub = new PopupMenu();
            MenuItem addLight = new MenuItem("Light");
            addLight.setSubMenu(addLightSub);
            addSub.addItem(addLight);

            MenuItem addRoot = new MenuItem("Add");
            addRoot.setSubMenu(addSub);
            menu.addItem(addRoot);
        }

    }

    private void showAddTiledMapMenu() {
        int layerEntityId = selectionService.getActivelayerId();
        if (!layerService.isLayerEntity(layerEntityId)) return;
        MenuItem addMap = new MenuItem("Add Tiled Map");
        addMap.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                AddTiledMapDialog dialog = new AddTiledMapDialog(request ->
                        ops.addTiledMap(layerEntityId, request.mapWidth(), request.mapHeight(),
                                request.projection(), request.tileWidth(), request.tileHeight(),
                                request.chunkSize()));
                dialog.show(stage);
                event.handle();
            }
        });
        menu.addItem(addMap);
    }

    private void showJointsMenu() {
        IntArray selection = selectionService.getSelectionSnapshot();

        // Delete joint (single selection)
        if (selection.size == 1) {
            int e = selection.get(0);
            if (e >= 0 && mJointBase.has(e)) {
                MenuItem del = new MenuItem("Delete joint");
                del.addListener(new ClickListener() {
                    @Override
                    public void clicked(InputEvent event, float x, float y) {
                        ops.deleteJoint(e);
                        selectionService.clearSelection();
                    }
                });
                menu.addItem(del);
            }
            return;
        }

        // Add joint (2 selected bodies)
        if (selection.size == 2) {
            int a = selection.get(0);
            int b = selection.get(1);

            if (isGearSourceJoint(a) && isGearSourceJoint(b)) {
                MenuItem addGear = new MenuItem("Add gear joint");
                addGear.addListener(new ClickListener() {
                    @Override
                    public void clicked(InputEvent event, float x, float y) {
                        int jEid = ops.createGearJoint(a, b);
                        if (jEid >= 0) selectionService.selectOnly(jEid);
                    }
                });
                menu.addItem(addGear);
                return;
            }

            if (a >= 0 && b >= 0 && mBody.has(a) && mBody.has(b)) {
                PopupMenu addJointSub = new PopupMenu();

                MenuItem distance = new MenuItem("Distance");
                distance.addListener(new ClickListener() {
                    @Override
                    public void clicked(InputEvent event, float x, float y) {
                        int jEid = ops.createJoint(PhysicsJointComponent.TYPE_DISTANCE, a, b, lastRightClickWorld.x, lastRightClickWorld.y);
                        if (jEid >= 0) selectionService.selectOnly(jEid);
                    }
                });
                addJointSub.addItem(distance);

                MenuItem revolute = new MenuItem("Revolute");
                revolute.addListener(new ClickListener() {
                    @Override
                    public void clicked(InputEvent event, float x, float y) {
                        int jEid = ops.createJoint(PhysicsJointComponent.TYPE_REVOLUTE, a, b, lastRightClickWorld.x, lastRightClickWorld.y);
                        if (jEid >= 0) selectionService.selectOnly(jEid);
                    }
                });
                addJointSub.addItem(revolute);

                MenuItem prismatic = new MenuItem("Prismatic");
                prismatic.addListener(new ClickListener() {
                    @Override
                    public void clicked(InputEvent event, float x, float y) {
                        int jEid = ops.createJoint(PhysicsJointComponent.TYPE_PRISMATIC, a, b, lastRightClickWorld.x, lastRightClickWorld.y);
                        if (jEid >= 0) selectionService.selectOnly(jEid);
                    }
                });
                addJointSub.addItem(prismatic);

                MenuItem wheel = new MenuItem("Wheel (support → wheel)");
                wheel.addListener(new ClickListener() {
                    @Override
                    public void clicked(InputEvent event, float x, float y) {
                        WheelEndpoints endpoints = resolveWheelEndpoints(a, b);
                        if (DEBUG_WHEEL_CREATE) {
                            Gdx.app.log(
                                    "WheelJointCreate",
                                    "selectionPair=(" + a + "," + b + ")"
                                            + " resolved=(" + (endpoints == null ? "null" : endpoints.bodyA + "," + endpoints.bodyB) + ")"
                                            + " clickWorld=(" + lastRightClickWorld.x + "," + lastRightClickWorld.y + ")"
                            );
                        }
                        if (endpoints == null) {
                            Gdx.app.error("SceneManager", "Cannot create wheel joint: invalid selected physics bodies.");
                            return;
                        }
                        int jEid = ops.createJoint(
                                PhysicsJointComponent.TYPE_WHEEL,
                                endpoints.bodyA,
                                endpoints.bodyB,
                                lastRightClickWorld.x,
                                lastRightClickWorld.y
                        );
                        if (jEid >= 0) selectionService.selectOnly(jEid);
                    }
                });
                addJointSub.addItem(wheel);

                MenuItem friction = new MenuItem("Friction");
                friction.addListener(new ClickListener() {
                    @Override
                    public void clicked(InputEvent event, float x, float y) {
                        int jEid = ops.createJoint(PhysicsJointComponent.TYPE_FRICTION, a, b, lastRightClickWorld.x, lastRightClickWorld.y);
                        if (jEid >= 0) selectionService.selectOnly(jEid);
                    }
                });
                addJointSub.addItem(friction);

                MenuItem motor = new MenuItem("Motor");
                motor.addListener(new ClickListener() {
                    @Override
                    public void clicked(InputEvent event, float x, float y) {
                        int jEid = ops.createJoint(PhysicsJointComponent.TYPE_MOTOR, a, b, lastRightClickWorld.x, lastRightClickWorld.y);
                        if (jEid >= 0) selectionService.selectOnly(jEid);
                    }
                });
                addJointSub.addItem(motor);

                MenuItem weld = new MenuItem("Weld");
                weld.addListener(new ClickListener() {
                    @Override
                    public void clicked(InputEvent event, float x, float y) {
                        int jEid = ops.createJoint(PhysicsJointComponent.TYPE_WELD, a, b, lastRightClickWorld.x, lastRightClickWorld.y);
                        if (jEid >= 0) selectionService.selectOnly(jEid);
                    }
                });
                addJointSub.addItem(weld);

                MenuItem pulley = new MenuItem("Pulley");
                pulley.addListener(new ClickListener() {
                    @Override
                    public void clicked(InputEvent event, float x, float y) {
                        int jEid = ops.createJoint(
                                PhysicsJointComponent.TYPE_PULLEY,
                                a,
                                b,
                                lastRightClickWorld.x,
                                lastRightClickWorld.y
                        );
                        if (jEid >= 0) selectionService.selectOnly(jEid);
                    }
                });
                addJointSub.addItem(pulley);

                MenuItem addJoint = new MenuItem("Add joint");
                addJoint.setSubMenu(addJointSub);
                menu.addItem(addJoint);
            }
        }
    }

    private boolean isGearSourceJoint(int entityId) {
        if (entityId < 0 || !mJointBase.has(entityId)) return false;
        PhysicsJointComponent base = mJointBase.getSafe(entityId, null);
        if (base == null) return false;
        return base.type == PhysicsJointComponent.TYPE_REVOLUTE
                || base.type == PhysicsJointComponent.TYPE_PRISMATIC;
    }

    private void showEditMenu() {
        IntArray selection = selectionService.getSelectionSnapshot();
        int selectedMap = selectionService.getTiledMapEditingTargetEntityId();
        boolean hasSelection = selection.size > 0;
        boolean hasDeletableTarget = hasSelection || selectedMap >= 0;

        // The popup may outlive a canvas reattachment.
        ClipboardService clipboard = clipboardService;
        var current = clipboard.actionGuard();
        boolean canPaste = clipboard.hasContent();

        MenuItem copy = new MenuItem("Copy");
        copy.setDisabled(!hasSelection);
        copy.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                if (current.getAsBoolean()) {
                    clipboard.copySelection();
                }
                event.handle();
            }
        });
        menu.addItem(copy);

        MenuItem copyVisual = new MenuItem("Copy visual only");
        copyVisual.setDisabled(!hasSelection);
        copyVisual.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                if (current.getAsBoolean()) {
                    clipboard.copyVisualSelection();
                }
                event.handle();
            }
        });
        menu.addItem(copyVisual);

        MenuItem cut = new MenuItem("Cut");
        cut.setDisabled(!hasSelection);
        cut.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                if (current.getAsBoolean()) {
                    clipboard.cutSelection();
                }
                event.handle();
            }
        });
        menu.addItem(cut);

        MenuItem paste = new MenuItem("Paste");
        paste.setDisabled(!canPaste);
        paste.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                if (current.getAsBoolean()) {
                    clipboard.paste();
                }
                event.handle();
            }
        });
        menu.addItem(paste);
        if (canPaste && clipboard.canPasteIntoSelection()) {
            MenuItem into = new MenuItem("Paste into Game Object");
            into.addListener(new ClickListener() {
                @Override
                public void clicked(InputEvent event, float x, float y) {
                    if (current.getAsBoolean()) {
                        clipboard.pasteIntoSelection(stage);
                    }
                    event.handle();
                }
            });
            menu.addItem(into);
        }

        GameObjectAssetService.SelectionClassification gameObjectSelection =
                gameObjectAssetService.classifySelection(selection);
        MenuItem createGameObject = new MenuItem(gameObjectSelection.actionLabel());
        createGameObject.setDisabled(!gameObjectSelection.isAvailable());
        if (!gameObjectSelection.isAvailable() && gameObjectSelection.rejection() != null) {
            Tooltip tip = new Tooltip.Builder(gameObjectSelection.rejection())
                    .target(createGameObject)
                    .build();
            tip.setAppearDelayTime(0f);
        }
        createGameObject.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                if (createGameObject.isDisabled()) {
                    event.handle();
                    return;
                }
                showGameObjectAssetDialog(gameObjectSelection.mode());
                event.handle();
            }
        });
        menu.addItem(createGameObject);
        MenuItem place = new MenuItem("Place composition…");
        place.setDisabled(!hasSelection);
        place.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                showCompositionPlacementDialog(new IntArray(selection));
                event.handle();
            }
        });
        menu.addItem(place);

        MenuItem delete = new MenuItem(selectedMap >= 0 ? "Delete Tiled Map" : "Delete");
        delete.setDisabled(!hasDeletableTarget);
        delete.addListener(new ClickListener() {
            @Override
            public void clicked(InputEvent event, float x, float y) {
                if (selectedMap >= 0) ops.deleteTiledMap(selectedMap);
                else {
                    ops.deleteEntities(selectionService.getSelectionSnapshot());
                    selectionService.clearSelection();
                }
                event.handle();
            }
        });
        menu.addItem(delete);

        if (hasSelection || canPaste) {
            menu.addSeparator();
        }
    }

    private void showCompositionPlacementDialog(IntArray roots) {
        World placementWorld = world;
        var placementHistory = history;
        var identities = games.pixscape.runtime.service.IdentityRegistry.boundTo(world);
        int[] stableIds = new int[roots.size];
        for (int i = 0; i < roots.size; i++) {
            stableIds[i] = identities.getStableId(roots.get(i));
        }
        new StudioDialog("Place composition") {
            private final VisTextField dx = new VisTextField("0");
            private final VisTextField dy = new VisTextField("0");
            private final VisTextField angle = new VisTextField("0");
            private final VisTextField px = new VisTextField(Float.toString(lastRightClickWorld.x));
            private final VisTextField py = new VisTextField(Float.toString(lastRightClickWorld.y));
            private final VisCheckBox reset = new VisCheckBox("Reset linear and angular velocities");
            {
                getContentTable().defaults().pad(6).left();
                getContentTable().add(new VisLabel("Move X / Y")).row();
                getContentTable().add(dx).width(140);
                getContentTable().add(dy).width(140).row();
                getContentTable().add(new VisLabel("Rotation (degrees)")).left();
                getContentTable().add(angle).width(140).row();
                getContentTable().add(new VisLabel("World pivot X / Y")).row();
                getContentTable().add(px).width(140);
                getContentTable().add(py).width(140).row();
                getContentTable().add(reset).colspan(2).row();
                button("Cancel", false);
                button("Place", true);
            }

            @Override
            protected void result(Object result) {
                if (Boolean.TRUE.equals(result)) {
                    try {
                        if (world != placementWorld || history != placementHistory) {
                            throw new IllegalStateException("The document changed; reopen placement in the current document.");
                        }
                        for (int i = 0; i < roots.size; i++) {
                            if (identities.findByStableId(stableIds[i]) != roots.get(i)) {
                                throw new IllegalStateException("The selection changed; reopen composition placement.");
                            }
                        }
                        placementHistory.execute(new games.pixscape.studio.history.commands.PlaceCompositionCommand(
                                placementWorld, roots, Float.parseFloat(px.getText()), Float.parseFloat(py.getText()),
                                Float.parseFloat(dx.getText()), Float.parseFloat(dy.getText()),
                                Float.parseFloat(angle.getText()) * com.badlogic.gdx.math.MathUtils.degreesToRadians,
                                reset.isChecked(), placementHistory.historyIds()));
                    } catch (IllegalArgumentException | IllegalStateException ex) {
                        Dialogs.showOKDialog(stage, "Cannot place composition", ex.getMessage());
                    }
                }
            }
        }.show(stage);
    }

    private void showGameObjectAssetDialog(GameObjectAssetService.SelectionMode mode) {
        boolean saveExisting = mode == GameObjectAssetService.SelectionMode.SAVE_EXISTING_GAME_OBJECT;
        String title = saveExisting ? "Save as Game Object Asset" : "Convert Selection to Game Object";
        String fieldHint = saveExisting ? "Asset name" : "Game Object name";
        String submit = saveExisting ? "Save" : "Convert";
        VisDialog dialog = new StudioDialog(title) {
            private final VisTextField nameField = new VisTextField();

            {
                nameField.setMessageText(fieldHint);

                getContentTable().defaults().pad(6).left();
                getContentTable().add(new VisLabel("Name")).left();
                getContentTable().add(nameField).width(220).row();

                getButtonsTable().defaults().pad(8).minWidth(100);
                button("Cancel", false);
                button(submit, true);
            }

            @Override
            protected void result(Object object) {
                if (!Boolean.TRUE.equals(object)) {
                    hide();
                    return;
                }

                publishGameObjectAsset(mode, nameField.getText());
                hide();
            }
        };

        dialog.setModal(true);
        dialog.show(stage);
    }

    private void publishGameObjectAsset(GameObjectAssetService.SelectionMode requestedMode, String rawName) {
        boolean saveExisting = requestedMode == GameObjectAssetService.SelectionMode.SAVE_EXISTING_GAME_OBJECT;
        String title = saveExisting ? "Save as Game Object Asset" : "Convert Selection to Game Object";
        String noun = saveExisting ? "Asset name" : "Game Object name";
        String name = sanitizeGameObjectName(rawName);

        if (name.isEmpty()) {
            Dialogs.showOKDialog(stage, title, noun + " is required.");
            return;
        }

        GameObjectAssetService.SelectionClassification classification =
                gameObjectAssetService.classifySelection(selectionService.getSelectionSnapshot());
        if (classification.mode() != requestedMode) {
            String message = classification.rejection() != null
                    ? classification.rejection() : "Selection changed; reopen the action from the current selection.";
            Dialogs.showOKDialog(stage, title, message);
            return;
        }

        FileHandle gameObjectFile = StudioFs.requireGameObjectFile(ProjectConfig.getInstance(), name);
        FileHandle previewFile = StudioFs.requireGameObjectPreviewFile(ProjectConfig.getInstance(), name);

        try {
            if (saveExisting) {
                gameObjectAssetService.saveExistingGameObjectAsAsset(
                        gameObjectFile, previewFile, "gameobjects/" + gameObjectFile.name());
            } else {
                gameObjectAssetService.convertSelectionToGameObject(
                        gameObjectFile, previewFile, "gameobjects/" + gameObjectFile.name());
            }
            EventFlow.i().publish(new EventFlow.GameObjectsChanged(MY_TAG));
            String success = saveExisting ? "Game Object asset saved:\n" : "Game Object created:\n";
            Gdx.app.log("GameObject", success + gameObjectFile.path());
            Dialogs.showOKDialog(stage, title, success + gameObjectFile.path());
        } catch (RuntimeException ex) {
            Gdx.app.error("GameObject", "Failed to publish Game Object asset", ex);
            Dialogs.showOKDialog(stage, title + " failed", ex.getMessage());
        }
    }

    private static String sanitizeGameObjectName(String raw) {
        if (raw == null) return "";

        String value = raw.trim().toLowerCase();

        StringBuilder out = new StringBuilder();
        boolean lastDash = false;

        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);

            boolean ok =
                    (c >= 'a' && c <= 'z')
                            || (c >= '0' && c <= '9')
                            || c == '_'
                            || c == '-';

            if (ok) {
                out.append(c);
                lastDash = false;
            } else if (!lastDash) {
                out.append('-');
                lastDash = true;
            }
        }

        while (out.length() > 0 && out.charAt(out.length() - 1) == '-') {
            out.deleteCharAt(out.length() - 1);
        }

        return out.toString();
    }

    private void storeClickWorld(InputEvent event) {
        if (coordSpaces == null || stage == null) {
            lastRightClickWorld.set(0f, 0f);
            return;
        }
        tmpStage.set(event.getStageX(), event.getStageY());
        stage.stageToScreenCoordinates(tmpStage);
        coordSpaces.screenToWorld(tmpStage.x, tmpStage.y, lastRightClickWorld);
    }

    private void storeSpatialPlacementTargetSnapshot() {
        if (spatialBlockSelectionService == null || !spatialBlockSelectionService.isEditingActive()) {
            lastRightClickSpatialTarget = SpatialBlockPlacementTarget.invalid();
            return;
        }

        SpatialBlockPlacementTarget target = spatialBlockSelectionService.getPlacementTarget();
        lastRightClickSpatialTarget = target != null ? target : SpatialBlockPlacementTarget.invalid();
    }

    /**
     * Wheel joints are order-sensitive.
     * <p>
     * Selection convention for Wheel:
     * - first selected body = BodyA = support/chassis
     * - second selected body = BodyB = wheel/rotating body
     * <p>
     * The right-click position only defines the pivot.
     */
    private WheelEndpoints resolveWheelEndpoints(int selA, int selB) {
        if (!isValidPhysicsBody(selA) || !isValidPhysicsBody(selB) || selA == selB) {
            return null;
        }
        return new WheelEndpoints(selA, selB);
    }

    private boolean isValidPhysicsBody(int eid) {
        return eid >= 0 && mBody.has(eid);
    }

    private record WheelEndpoints(int bodyA, int bodyB) {
    }
}
