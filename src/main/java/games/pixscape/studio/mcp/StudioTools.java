package games.pixscape.studio.mcp;

import games.pixscape.runtime.component.physics.PhysicsJointComponent;
import games.pixscape.studio.automation.SceneProperties;
import games.pixscape.studio.automation.GameObjectReads;
import games.pixscape.studio.automation.HudReads;
import games.pixscape.studio.service.hud.HudScreenCatalog;
import games.pixscape.studio.service.hud.HudScreenPublication;
import games.pixscape.studio.service.asset.ModelResources;
import games.pixscape.studio.service.gameobject.GameObjectCatalog;
import games.pixscape.studio.service.gameobject.GameObjectIndex;
import games.pixscape.studio.service.gameobject.GameObjectInspection;
import games.pixscape.studio.service.gameobject.GameObjectModel;
import games.pixscape.studio.automation.StudioAutomation;
import games.pixscape.studio.service.CanvasView;
import games.pixscape.studio.automation.StudioAutomation.Edit;
import games.pixscape.studio.automation.StudioAutomation.Failure;
import games.pixscape.studio.automation.StudioAutomation.Page;
import games.pixscape.studio.automation.StudioAutomation.Position;
import games.pixscape.studio.automation.StudioAutomation.PublicationRequest;
import games.pixscape.studio.automation.StudioAutomation.Read;
import games.pixscape.studio.automation.StudioAutomation.Filter;
import games.pixscape.studio.service.AlignService;
import games.pixscape.studio.service.asset.AnimationImportService;
import games.pixscape.studio.service.asset.AnimationImportService.Clip;
import games.pixscape.studio.service.asset.AnimationImportService.Sheet;
import games.pixscape.studio.service.asset.AnimationImportService.Spec;
import games.pixscape.studio.service.asset.GameObjectPublication;
import games.pixscape.studio.service.asset.ImageImportService;
import games.pixscape.studio.service.asset.ImageImportSource;
import games.pixscape.studio.service.asset.ParticleImportService;
import games.pixscape.studio.service.ClipboardService;
import games.pixscape.studio.service.property.EntityPropertyService;
import games.pixscape.studio.service.property.LayerPropertyService;
import games.pixscape.studio.service.property.SceneBatch;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

final class StudioTools {
    private static final int DEFAULT_ARRAY_LIMIT = 100;
    private static final Map<String, Object> STRING = Map.of("type", "string");
    private static final Map<String, Object> REF = Map.of("type", "string", "minLength", 1, "maxLength", 64);
    private static final Map<String, Object> INTEGER = Map.of("type", "integer", "minimum", 0, "maximum", Long.MAX_VALUE);
    private static final ToolAnnotations READ = ToolAnnotations.builder().readOnlyHint(true).openWorldHint(false).build();
    private static final Map<String, Object> NUMBER = Map.of("type", "number");
    private static final Map<String, Object> BOOL = Map.of("type", "boolean");
    private static final Map<String, Object> POSITION = object(Map.of("x", NUMBER, "y", NUMBER));
    private static final Map<String, Object> CHANGE = object(Map.of(
            "entityRef", REF, "before", nullable(POSITION), "position", POSITION, "changed", BOOL,
            "revision", INTEGER, "undoToken", nullable(REF)), "before", "undoToken");

    // One bounded decode/staging job per endpoint. Studio never waits for a worker.
    private final java.util.concurrent.atomic.AtomicBoolean importing = new java.util.concurrent.atomic.AtomicBoolean();
    final GameObjectIndex models = new GameObjectIndex();
    private final McpAccess access;
    private final StudioQueue queue;
    final ViewportCapture capture = new ViewportCapture(Duration.ofSeconds(5));
    private final Supplier<StudioAutomation> factory;
    // Accessed only from Studio. Eviction revokes all handles, never transfers them to another session.
    private final LinkedHashMap<String, StudioAutomation> sessions = new LinkedHashMap<>(16, 0.75f, true);

    StudioTools(StudioQueue queue, Supplier<StudioAutomation> factory, McpAccess access) {
        this.access = access;
        this.queue = queue;
        this.factory = factory;
    }

    void register(McpServer.StreamableSyncSpecification server, ImageImportSource input) {
        if (input != null) {
            registerImports(server, input);
            registerPublication(server, input);
            registerHudCreation(server, input);
            registerAnimations(server, input);
            registerParticles(server, input);
        }
        registerHud(server);
        registerSceneHud(server);
        registerHudOpening(server);
        registerHudWrite(server, false);
        registerHudWrite(server, true);
        var pagination = Map.of("offset", Map.of("type", "integer", "minimum", 0, "maximum", Integer.MAX_VALUE),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 100, "default", 50));
        var layer = object(Map.of("layerRef", REF, "type", STRING, "locked", BOOL));
        var sprite = object(Map.of("entityRef", REF, "position", POSITION));
        var asset = object(Map.of("assetRef", REF, "name", STRING));
        var scene = object(merge(Map.of("name", STRING, "sceneRef", REF, "revision", INTEGER, "activeLayer", nullable(layer),
                "sprites", array(sprite), "offset", INTEGER, "limit", INTEGER, "total", INTEGER,
                "cursor", INTEGER, "dirty", BOOL), Map.of("entityTotal", INTEGER, "layerTotal", INTEGER,
                        "editingMode", STRING, "viewportAvailable", BOOL)), "activeLayer");
        registerInspection(server, pagination, layer);
        registerGameObjects(server, pagination);
        registerViewport(server);
        registerLayers(server);
        registerLayerDeletion(server);
        registerScenePhysics(server);
        registerBodyEdit(server);
        registerShapeEdit(server);
        registerJointEdit(server);
        registerSpatial(server);
        registerTiledDepth(server);
        registerVolume(server);
        registerStructure(server);
        registerBatch(server);
        register(server, Tool.builder("get_scene", object(pagination, "offset", "limit"))
                .annotations(READ)
                .description("Read the active scene and root sprite world pivots. Default 50, maximum 100.")
                .outputSchema(scene).build(), (studio, args) -> studio.scene(page(args)));
        register(server, Tool.builder("list_assets", object(Map.of("sceneRef", REF,
                        "offset", pagination.get("offset"), "limit", pagination.get("limit")), "offset", "limit"))
                .annotations(READ)
                .description("List registered standalone PNG and JPEG images without checking source files. Default 50, maximum 100.")
                .outputSchema(object(Map.of("images", array(asset), "offset", INTEGER, "limit", INTEGER, "total", INTEGER)))
                .build(), (studio, args) -> studio.assets((String) args.get("sceneRef"), page(args)));
        var type = Map.of("type", "string", "enum", List.of("IMAGE", "ANIMATION", "PARTICLE"));
        var placeable = object(Map.of("assetRef", REF, "assetType", type, "name", STRING));
        register(server, Tool.builder("list_placeable_assets", object(Map.of("sceneRef", REF, "assetType", type,
                        "offset", pagination.get("offset"), "limit", pagination.get("limit")), "assetType", "offset", "limit"))
                .annotations(READ)
                .description("List registered images, animations and particle effects without checking source files. Placement validates the selected source. Default 50, maximum 100.")
                .outputSchema(object(Map.of("assets", array(placeable), "offset", INTEGER, "limit", INTEGER, "total", INTEGER)))
                .build(), (studio, args) -> studio.placeableAssets((String) args.get("sceneRef"),
                        (String) args.get("assetType"), page(args)));
        registerDrop(server);
        registerMoveItems(server);
        register(server, Tool.builder("create_entity_from_asset", editSchema("assetRef"))
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(false)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Drop one existing image, animation or particle effect at absolute world x,y on the active classic layer. Never retry an uncertain result.")
                .outputSchema(CHANGE).build(), (studio, args) -> studio.place(edit(args), (String) args.get("assetRef")));
        register(server, Tool.builder("create_sprite", editSchema("assetRef"))
                .description("Create a sprite centered at absolute world x,y on the active layer.")
                .outputSchema(CHANGE).build(), (studio, args) -> studio.create(edit(args), (String) args.get("assetRef")));
        register(server, Tool.builder("move_entity", editSchema("entityRef"))
                .description("Move a sprite created by this session to absolute world pivot x,y.")
                .outputSchema(CHANGE).build(), (studio, args) -> studio.move(edit(args), (String) args.get("entityRef")));
        register(server, Tool.builder("undo", object(Map.of("sceneRef", REF, "expectedRevision", INTEGER, "undoToken", REF)))
                .description("Undo only this session's verified latest edit. UNDO_CONFLICT preserves other work. "
                        + "Returns entityRef, layerRef or sceneRef, exists and revision. Scene undo keeps the document open. Discard a removed handle. Never retry an uncertain edit.")
                .outputSchema(Map.of("type", "object", "oneOf", List.of(
                        object(Map.of("entityRef", REF, "exists", BOOL, "position", nullable(POSITION),
                                "revision", INTEGER), "position"),
                        object(Map.of("layerRef", REF, "exists", BOOL, "revision", INTEGER)),
                        object(Map.of("sceneRef", REF, "exists", Map.of("type", "boolean", "const", true),
                                "revision", INTEGER))))).build(), (studio, args) -> studio.undo(
                                (String) args.get("sceneRef"), revision(args), (String) args.get("undoToken")));
    }

    private static final Map<String, Object> LAYER_NAME = Map.of("type", "string", "maxLength", 256);
    private static final Map<String, Object> DESCRIPTION = Map.of("type", "string", "maxLength", 2048);
    private static final Map<String, Object> FACTOR = Map.of("type", "number",
            "minimum", LayerPropertyService.MIN_FACTOR, "maximum", LayerPropertyService.MAX_FACTOR);

    private static Map<String, Object> layerProperties(boolean partial) {
        var axis = partial ? FACTOR : NUMBER;
        var parallax = Map.of("enabled", BOOL, "factorX", axis, "factorY", axis);
        var properties = Map.of("name", LAYER_NAME, "description", DESCRIPTION, "visible", BOOL, "locked", BOOL,
                "parallax", partial ? patch(parallax) : object(parallax));
        return partial ? patch(properties) : object(properties);
    }

    private static Map<String, Object> patch(Map<String, ?> fields) {
        return merge(object(fields, fields.keySet().toArray(String[]::new)), Map.of("minProperties", 1));
    }

    @SuppressWarnings("unchecked")
    private void registerVolume(McpServer.StreamableSyncSpecification server) {
        var action = Map.of("type", "string", "enum", List.of("update", "create", "delete"));
        var axis = Map.of("type", "string", "enum", List.of("horizontal", "vertical"));
        var rect = object(Map.of("x", INTEGER, "y", INTEGER, "width", INTEGER, "height", INTEGER));
        var values = new LinkedHashMap<String, Object>();
        fields(values, NUMBER, "x y width depth altitude height");
        fields(values, BOOL, "actorOccluder lightOccluder shadowCaster shadeUnlitFaces particleOccluder");
        values.put("name", Map.of("type", "string", "maxLength", 256));
        var patch = merge(object(values, values.keySet().toArray(String[]::new)), Map.of("minProperties", 1));
        var refs = merge(array(REF), Map.of("uniqueItems", true));
        var args = new LinkedHashMap<String, Object>();
        fields(args, REF, "sceneRef entityRef volumeRef previewRef");
        args.put("action", action);
        args.put("patch", patch);
        args.put("rect", rect);
        args.put("axis", axis);
        args.put("expectedRevision", INTEGER);
        args.put("previewOnly", merge(BOOL, Map.of("default", true)));
        fields(args, refs, "expectedAffectedRefs expectedAffectedVolumeRefs");
        var input = object(args, "volumeRef", "patch", "rect", "axis", "previewOnly", "previewRef", "expectedAffectedRefs", "expectedAffectedVolumeRefs");
        var wall = object(merge(values, Map.of("name", STRING)), "name");
        var effect = object(Map.of("volumeRef", REF, "before", wall, "after", wall, "structureChanged", BOOL,
                "membersBefore", array(REF), "membersAfter", array(REF), "removed", BOOL), "removed", "after");
        var output = new LinkedHashMap<String, Object>();
        fields(output, REF, "sceneRef entityRef mapRef layerRef volumeRef previewRef undoToken");
        fields(output, BOOL, "previewOnly changed wouldChange linksChanged lightingGeometryChanged "
                + "linkedPhysicsRecompiled publicationPending");
        fields(output, NUMBER, "defaultHeightBefore defaultHeightAfter");
        fields(output, array(REF), "affectedRefs affectedVolumeRefs dependencyRefs dependencyVolumeRefs");
        output.put("action", action);
        output.put("patch", patch);
        output.put("rect", rect);
        output.put("occupiedRect", rect);
        output.put("candidate", wall);
        output.put("axis", axis);
        output.put("createdVolumeRef", REF);
        output.put("joinsVolumeRefs", array(REF));
        fields(output, NUMBER, "thickness alignment");
        output.put("revision", INTEGER);
        output.put("effects", array(effect));
        output.put("components", array(array(REF)));
        output.put("removedLinks", array(object(Map.of("first", REF, "second", REF,
                "firstFace", INTEGER, "secondFace", INTEGER))));
        register(server, Tool.builder("edit_spatial_volume", input)
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(true)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Preview an edit on one enabled TILE layer. Discover volumeRef with inspect_tiled_spatial. "
                        + "Delete takes only volumeRef. It removes incident links and can split a structure. "
                        + "LINKED_COLLISION protects volumes with physics. Review removedLinks and remaining components. "
                        + "Create takes only rect (integer x, y, width, height in cells, exclusive upper bounds) "
                        + "and optional axis. Empty margins are trimmed. The occupied area must be a filled rectangle. "
                        + "Thickness and alignment use cells along the transverse axis. Joining can merge structures. "
                        + "Update requires volumeRef and a nonempty patch. Blank name clears it. x/y/width/depth "
                        + "use continuous cells. Altitude and vertical height use pixels. Thickness, altitude and height "
                        + "can propagate to neighbors. Height also updates the layer default. Particle occlusion is metadata. "
                        + "Review normalized effects and physics before consenting. Publication revalidates the candidate. "
                        + "To apply, repeat with previewOnly=false, the latest single-use Spatial previewRef (2 minutes) "
                        + "and both affected lists as expectedAffectedRefs and expectedAffectedVolumeRefs, even if empty. "
                        + "Relist volumes after any change. Never retry an uncertain edit.")
                .outputSchema(object(output, "previewRef", "undoToken", "volumeRef", "patch", "rect", "axis",
                        "occupiedRect", "candidate", "createdVolumeRef", "thickness", "alignment", "joinsVolumeRefs",
                        "components", "removedLinks")).build(),
                (studio, data) -> studio.editSpatialVolume((String) data.get("sceneRef"),
                        (String) data.get("entityRef"), revision(data), (String) data.get("action"),
                        (String) data.get("volumeRef"), (Map<String, ?>) data.get("patch"),
                        (Map<?, ?>) data.get("rect"), (String) data.get("axis"),
                        !Boolean.FALSE.equals(data.get("previewOnly")), (String) data.get("previewRef"),
                        (List<?>) data.get("expectedAffectedRefs"), (List<?>) data.get("expectedAffectedVolumeRefs")));
    }

    private void registerTiledDepth(McpServer.StreamableSyncSpecification server) {
        var action = Map.of("type", "string", "enum", List.of("enable", "disable", "set_defaults"));
        var input = object(Map.of("sceneRef", REF, "entityRef", REF, "action", action,
                "expectedRevision", INTEGER, "defaultTileAltitude", NUMBER,
                "defaultTileHeight", merge(NUMBER, Map.of("minimum", 0)),
                "previewOnly", merge(BOOL, Map.of("default", true)), "previewRef", REF,
                "expectedAffectedRefs", merge(array(REF), Map.of("uniqueItems", true))),
                "defaultTileAltitude", "defaultTileHeight", "previewOnly", "previewRef", "expectedAffectedRefs");
        var settings = object(Map.of("spatialEnabled", BOOL, "defaultTileAltitude", NUMBER, "defaultTileHeight", NUMBER));
        var result = new LinkedHashMap<String, Object>();
        fields(result, REF, "sceneRef entityRef mapRef layerRef previewRef undoToken");
        fields(result, BOOL, "previewOnly changed wouldChange drawnPlaneChanges inheritedValuesChange "
                + "linkedPhysicsRecompiled linkedPhysicsReprojected nativeValidationPending");
        result.put("revision", INTEGER);
        result.put("action", action);
        result.put("before", settings);
        result.put("after", settings);
        result.put("heightFallback", STRING);
        result.put("affectedRefs", array(REF));
        result.put("dependencyRefs", array(REF));
        result.put("preserved", array(STRING));
        register(server, Tool.builder("configure_tiled_depth", input)
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(true)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Preview Spatial Depth for one unlocked TILE entityRef. One participating map per scene "
                        + "(SPATIAL_DEPTH_IN_USE). Enable and disable take no values. Both use tile_height for a zero "
                        + "stored height on transition. Volumes stay absolute. set_defaults requires enabled depth and "
                        + "one or both finite values in pixels. Omitted values stay unchanged. Negative heights are "
                        + "rejected, not clamped as in the Inspector. Linked physics needs native validation on apply. "
                        + "Preview is not consent. If authorized and wouldChange, repeat with previewOnly=false, the "
                        + "latest single-use Spatial previewRef (2 minutes) and affectedRefs as expectedAffectedRefs. "
                        + "Exclude layerRef and dependencyRefs. IMPACT_LIMIT above 100 objects or the data budget. "
                        + "Reinspect after mismatch. Never retry an uncertain edit.")
                .outputSchema(object(result, "previewRef", "undoToken")).build(),
                (studio, args) -> studio.configureTiledDepth((String) args.get("sceneRef"),
                        (String) args.get("entityRef"), revision(args), (String) args.get("action"),
                        depthValue(args.get("defaultTileAltitude")), depthValue(args.get("defaultTileHeight")),
                        !Boolean.FALSE.equals(args.get("previewOnly")), (String) args.get("previewRef"),
                        (List<?>) args.get("expectedAffectedRefs")));
    }

    private static Float depthValue(Object value) {
        if (value == null) {
            return null;
        }
        var number = (Number) value;
        float result = number.floatValue();
        if (!Float.isFinite(result) || result == 0f && number.doubleValue() != 0d) {
            throw new StudioAutomation.Failure("INVALID_DEFAULTS");
        }
        return result;
    }

    private void registerSpatial(McpServer.StreamableSyncSpecification server) {
        var action = Map.of("type", "string", "enum", List.of("enable", "make_own", "inherit", "disable"));
        var input = object(Map.of("sceneRef", REF, "entityRef", REF, "action", action,
                "expectedRevision", INTEGER, "previewOnly", merge(BOOL, Map.of("default", true)),
                "previewRef", REF, "expectedAffectedRefs", merge(array(REF), Map.of("uniqueItems", true))),
                "previewOnly", "previewRef", "expectedAffectedRefs");
        var circle = object(Map.of("mode", STRING, "ownerRef", REF, "offsetX", NUMBER, "offsetY", NUMBER,
                "radius", NUMBER, "altitude", NUMBER, "worldX", NUMBER, "worldY", NUMBER),
                "ownerRef", "offsetX", "offsetY", "radius", "altitude", "worldX", "worldY");
        var pivot = object(Map.of("x", NUMBER, "y", NUMBER, "projectedX", NUMBER, "projectedY", NUMBER));
        var removed = object(Map.of("offsetX", NUMBER, "offsetY", NUMBER, "radius", NUMBER, "altitude", NUMBER));
        var effect = object(Map.of("entityRef", REF, "ownerBefore", REF, "ownerAfter", REF, "groundToSprite", BOOL,
                "initializeVisual", BOOL, "discardOverride", BOOL, "pivotBefore", pivot, "pivotAfter", pivot,
                "hidden", BOOL, "removedFootprint", removed),
                "ownerBefore", "ownerAfter", "pivotBefore", "pivotAfter", "removedFootprint");
        var result = merge(Map.of("sceneRef", REF, "entityRef", REF, "layerRef", REF, "revision", INTEGER,
                "previewOnly", BOOL, "changed", BOOL, "wouldChange", BOOL, "action", action, "source", STRING),
                Map.of("before", circle, "after", circle, "effects", array(effect), "affectedRefs", array(REF),
                        "dependencyRefs", array(REF), "previewRef", REF, "undoToken", REF));
        var counts = Map.of("affectedCount", INTEGER, "hiddenAffectedCount", INTEGER,
                "removedFootprintCount", INTEGER, "warning", STRING);
        var role = Map.of("type", "string", "enum", List.of("enable", "disable"));
        var layerInput = object(Map.of("sceneRef", REF, "layerRef", REF, "action", role,
                "expectedRevision", INTEGER, "previewOnly", merge(BOOL, Map.of("default", true)),
                "previewRef", REF, "expectedAffectedRefs", merge(array(REF), Map.of("uniqueItems", true))),
                "previewOnly", "previewRef", "expectedAffectedRefs");
        var layerOutput = merge(Map.of("sceneRef", REF, "layerRef", REF, "revision", INTEGER,
                "previewOnly", BOOL, "changed", BOOL, "wouldChange", BOOL, "action", role),
                Map.of("spatialEnabledBefore", BOOL, "spatialEnabledAfter", BOOL,
                        "reactivationRestoresFootprints", BOOL, "undoRestoresRemovedFootprints", BOOL,
                        "effects", array(effect), "affectedRefs", array(REF), "dependencyRefs", array(REF),
                        "previewRef", REF, "undoToken", REF));
        register(server, Tool.builder("configure_spatial_layer", layerInput)
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(true)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Preview a change to the single ordinary Spatial actor layer. No automatic transfer. "
                        + "Disable removes all footprints on that layer, including hidden and nested owners. "
                        + "Enable assigns only the role. Only Undo restores removed footprints. Present the losses "
                        + "unless clearly authorized. A preview is not consent. If wouldChange, repeat with "
                        + "previewOnly=false, the latest single-use Spatial previewRef (2 minutes) and all affectedRefs "
                        + "as expectedAffectedRefs, explicitly [] for a role-only change. Exclude layerRef and "
                        + "dependencyRefs. IMPACT_LIMIT means the whole layer exceeds 100 objects or the data budget. "
                        + "Never split automatically or retry an uncertain edit.")
                .outputSchema(object(merge(layerOutput, counts), "previewRef", "undoToken", "warning")).build(),
                (studio, args) -> studio.configureSpatialLayer((String) args.get("sceneRef"),
                        (String) args.get("layerRef"), revision(args), (String) args.get("action"),
                        !Boolean.FALSE.equals(args.get("previewOnly")), (String) args.get("previewRef"),
                        (List<?>) args.get("expectedAffectedRefs")));
        register(server, Tool.builder("configure_spatial_actor", input)
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(true)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Preview a footprint transition on an unlocked Spatial layer. Enable an unowned actor, "
                        + "use make_own for inherited circles or inherit to discard the local override. "
                        + "Disable only a spatial root to remove ALL its stored footprints including nested overrides. "
                        + "Review each removedFootprint and affected heir. Missing ownerAfter means no owner. "
                        + "Present Ground to Sprite conversions, discarded values and projected pivot moves to the "
                        + "user for approval unless already clearly authorized. A preview is not consent. "
                        + "If wouldChange, repeat with previewOnly=false, the latest single-use previewRef (2 minutes) "
                        + "and all affectedRefs as expectedAffectedRefs. Exclude dependencyRefs. Maximum 100 objects. "
                        + "Inspect again after a mismatch. Never retry an uncertain edit. Success returns one undoToken.")
                .outputSchema(object(merge(result, counts), "previewRef", "undoToken", "warning")).build(),
                (studio, args) -> studio.configureSpatialActor((String) args.get("sceneRef"),
                        (String) args.get("entityRef"), revision(args), (String) args.get("action"),
                        !Boolean.FALSE.equals(args.get("previewOnly")), (String) args.get("previewRef"),
                        (List<?>) args.get("expectedAffectedRefs")));
    }

    private void registerLayerDeletion(McpServer.StreamableSyncSpecification server) {
        var confirmation = merge(array(REF), Map.of("uniqueItems", true));
        var input = object(Map.of("sceneRef", REF, "layerRef", REF, "expectedRevision", INTEGER,
                "previewOnly", merge(BOOL, Map.of("default", true)), "expectedAffectedRefs", confirmation),
                "previewOnly", "expectedAffectedRefs");
        var affected = object(Map.of("entityRef", REF, "name", LAYER_NAME, "role", Map.of(
                        "type", "string", "enum", List.of("root", "descendant", "dependency")),
                "layerRef", REF, "parentRef", REF, "selected", BOOL,
                "linkedRefs", Map.of("type", "array", "items", REF, "maxItems", 4)),
                "layerRef", "parentRef", "linkedRefs");
        var result = merge(Map.of("sceneRef", REF, "layerRef", REF, "revision", INTEGER,
                        "previewOnly", BOOL, "changed", BOOL, "exists", BOOL, "index", INTEGER,
                        "name", LAYER_NAME, "active", BOOL, "visible", BOOL),
                Map.of("affectedCount", INTEGER, "affected", array(affected), "spatialEnabled", BOOL,
                        "hasActiveLayerAfter", BOOL, "activeLayerRefAfter", REF, "undoToken", REF));
        register(server, Tool.builder("delete_layer", input)
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(true)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Inspect one scene layer by default. Omit expectedAffectedRefs for inspection. "
                        + "Only after reviewing the preview, set previewOnly=false and confirm ALL distinct affected "
                        + "entityRef values from that session (explicit [] for empty). Never include the layerRef. "
                        + "Maximum 100 objects including dependent joints. linkedRefs gives endpoints then gear sources. "
                        + "active and index describe the target before removal. Selected affected items leave selection. "
                        + "activeLayerRefAfter is the predicted or resulting active layer, omitted if none. "
                        + "PREVIEW_REQUIRED, IMPACT_MISMATCH, IMPACT_LIMIT, UNREPRESENTABLE_IMPACT, LAYER_LOCKED, "
                        + "OBJECT_REFERENCE_IN_USE or STALE_REVISION refuse deletion. A successful deletion returns "
                        + "one undoToken. Discard removed handles and relist after undo. Never retry an uncertain edit.")
                .outputSchema(object(result, "activeLayerRefAfter", "undoToken")).build(),
                (studio, args) -> studio.deleteLayer((String) args.get("sceneRef"), (String) args.get("layerRef"),
                        revision(args), !Boolean.FALSE.equals(args.get("previewOnly")),
                        (List<?>) args.get("expectedAffectedRefs")));
    }

    private void registerLayers(McpServer.StreamableSyncSpecification server) {
        var write = Map.of("sceneRef", REF, "expectedRevision", INTEGER);
        var target = merge(write, Map.of("layerRef", REF));
        var anchors = Map.of("above", REF, "below", REF);
        var result = Map.of("sceneRef", REF, "layerRef", REF, "revision", INTEGER, "changed", BOOL,
                "active", BOOL, "visible", BOOL, "locked", BOOL, "index", INTEGER);
        var mutation = merge(result, Map.of("undoToken", REF));
        String contract = " Returns layerRef, logical index (0 is bottom), state and revision. "
                + "Document changes alone return undoToken. BUSY, INVALID_REFERENCE or STALE_REVISION: "
                + "inspect the scene again. Never retry an uncertain edit.";
        register(server, Tool.builder("create_layer", merge(object(merge(write, merge(anchors, Map.of("name", LAYER_NAME))),
                        "above", "below"), Map.of("not", Map.of("required", List.of("above", "below")))))
                .description("Create and activate an empty classic layer. Supply at most one anchor layerRef. "
                        + "Default: above the active layer, otherwise at the top. Use a nonempty name with letters, "
                        + "digits, spaces, hyphens or underscores. INVALID_NAME rejects invalid names. "
                        + "Refresh list_layers after activation." + contract)
                .outputSchema(object(mutation)).build(), (studio, args) -> studio.createLayer(
                        (String) args.get("sceneRef"), revision(args), (String) args.get("name"),
                        (String) args.get("above"), (String) args.get("below")));
        register(server, Tool.builder("set_active_layer", object(target))
                .description("Activate a scene layer. Changing the active layer clears selection and expires the "
                        + "previous active handle. Reread list_layers. No document revision or undo token." + contract)
                .outputSchema(object(result)).build(), (studio, args) -> studio.setActiveLayer(
                        (String) args.get("sceneRef"), revision(args), (String) args.get("layerRef")));
        register(server, Tool.builder("set_layer_properties", object(merge(target, Map.of("properties", layerProperties(true)))))
                .description("Edit a layer atomically without activating it. Supply at least one property. "
                        + "Use parallax.enabled=true with optional factorX and factorY (0..10). "
                        + "On a locked layer only locked=false alone is allowed. Check list_layers with includeProperties. "
                        + "LAYER_LOCKED, INVALID_NAME, PARALLAX_DISABLED or INVALID_FACTOR reject the entire patch." + contract)
                .outputSchema(object(mutation, "undoToken")).build(), (studio, args) -> studio.setLayerProperties(
                        (String) args.get("sceneRef"), revision(args), (String) args.get("layerRef"),
                        StudioAutomation.layerPatch((Map<?, ?>) args.get("properties"))));
        register(server, Tool.builder("reorder_layer", merge(object(merge(target, anchors), "above", "below"),
                        Map.of("oneOf", List.of(Map.of("required", List.of("above")), Map.of("required", List.of("below"))))))
                .description("Place an unlocked scene layer immediately above or below one other layerRef in panel order. "
                        + "Preserves activation and selection. Returns previousIndex and final index. "
                        + "Self anchors fail with INVALID_ANCHOR, locked sources with LAYER_LOCKED." + contract)
                .outputSchema(object(merge(mutation, Map.of("previousIndex", INTEGER)), "undoToken")).build(),
                (studio, args) -> studio.reorderLayer((String) args.get("sceneRef"), revision(args),
                        (String) args.get("layerRef"), (String) args.get("above"), (String) args.get("below")));
    }

    private void registerBatch(McpServer.StreamableSyncSpecification server) {
        var fields = new LinkedHashMap<String, Object>();
        for (var key : EntityPropertyService.PROJECTABLE) {
            fields.put(key.id(), key == EntityPropertyService.NAME
                    ? Map.of("type", "string", "maxLength", SceneBatch.MAX_NAME)
                    : Map.of("type", SceneProperties.type(key)));
        }
        var values = merge(object(fields, fields.keySet().toArray(String[]::new)), Map.of("minProperties", 1));
        var alias = Map.<String, Object>of("type", "string", "pattern", "^[$][A-Za-z][A-Za-z0-9_]{0,30}$");
        var duplicate = object(Map.of("operation", Map.of("const", "duplicate_entity", "type", "string"),
                "entityRef", REF, "offsetX", NUMBER, "offsetY", NUMBER, "resultRef", alias),
                "offsetX", "offsetY", "resultRef");
        var copyList = Map.of("minItems", 1, "maxItems", SceneBatch.MAX_COPIES, "uniqueItems", true);
        var duplicateMany = object(Map.of("operation", Map.of("const", "duplicate_entities", "type", "string"),
                "entityRefs", merge(array(REF), copyList), "offsetX", NUMBER, "offsetY", NUMBER,
                "resultRefs", merge(array(alias), copyList)), "offsetX", "offsetY", "resultRefs");
        var edit = object(Map.of("operation", Map.of("const", "set_properties", "type", "string"),
                "entityRef", REF, "properties", values));
        var mode = Map.of("type", "string", "enum", java.util.Arrays.stream(AlignService.Operation.values())
                .map(Enum::name).toList());
        var gap = Map.of("type", "number", "minimum", 0, "maximum", Float.MAX_VALUE,
                "description", "SPACE only. Omit for automatic gaps. Zero packs edges together.");
        var placement = Map.of("mode", mode, "referenceRef", REF, "gap", gap, "entityRefs",
                merge(array(REF), Map.of("minItems", 2, "maxItems", SceneBatch.MAX_PLACEMENT_TARGETS, "uniqueItems", true)));
        var align = object(merge(placement, Map.of("operation", Map.of("const", "align_entities", "type", "string"))),
                "referenceRef", "gap");
        var movement = object(Map.of("entityRef", REF, "dx", NUMBER, "dy", NUMBER));
        var details = Map.of("mode", mode, "referenceRef", REF, "independentCount", INTEGER, "movedCount", INTEGER,
                "axis", STRING, "units", STRING, "spacingSource", STRING, "centerStep", NUMBER, "gap", NUMBER,
                "movements", merge(array(movement), Map.of("maxItems", SceneBatch.MAX_PLACEMENT_TARGETS)));
        var placementInput = object(merge(placement, Map.of("sceneRef", REF, "expectedRevision", INTEGER)),
                "referenceRef", "gap");
        var placementOutput = object(merge(details, Map.of("sceneRef", REF, "revision", INTEGER,
                "changed", BOOL, "undoToken", REF)), "referenceRef", "undoToken", "axis", "units", "spacingSource",
                "centerStep", "gap");
        String distribution = "DISTRIBUTE equalizes center steps and SPACE equalizes edge gaps (3+ targets, fixed ends). "
                + "Only SPACE accepts a nonnegative gap in world units (2+ targets, first edge fixed). "
                + "PACK, DISTRIBUTE and SPACE sort by geometry and reject referenceRef. ";
        register(server, Tool.builder("align_entities", placementInput).outputSchema(placementOutput)
                .description("Align world bounds of images, animations and Game Objects, including independent members. "
                        + "A reference must be listed and defaults to the first target for alignment. "
                        + distribution + "PACK joins edges. Horizontal moves on X, vertical on Y. Selection stays intact.")
                .build(), (studio, args) -> studio.align((String) args.get("sceneRef"), revision(args),
                        (List<?>) args.get("entityRefs"), (String) args.get("mode"), (String) args.get("referenceRef"),
                        StudioAutomation.gap(args)));
        var pivot = Map.of("oneOf", List.of(
                object(Map.of("kind", Map.of("type", "string", "enum", List.of("INDIVIDUAL", "BOUNDS_CENTER")))),
                object(Map.of("kind", Map.of("type", "string", "const", "WORLD_POINT"), "x", NUMBER, "y", NUMBER))));
        var transformModes = Map.of("type", "string", "enum", List.of("TRANSLATE", "ROTATE", "SCALE"));
        var transformFields = Map.of("mode", transformModes, "entityRefs", placement.get("entityRefs"),
                "dx", NUMBER, "dy", NUMBER, "angleDeg", NUMBER, "factor", Map.of("type", "number", "exclusiveMinimum", 0),
                "pivot", pivot);
        String[] optional = {"dx", "dy", "angleDeg", "factor", "pivot"};
        var transformInput = object(merge(transformFields, Map.of("sceneRef", REF, "expectedRevision", INTEGER)), optional);
        var transform = object(merge(transformFields, Map.of("operation",
                Map.of("const", "transform_entities", "type", "string"))), optional);
        var pose = object(Map.of("pivotX", NUMBER, "pivotY", NUMBER, "localX", NUMBER, "localY", NUMBER,
                "rotationDeg", NUMBER, "scaleX", NUMBER, "scaleY", NUMBER));
        var target = object(Map.of("entityRef", REF, "before", pose, "after", pose, "repeatDisabled", BOOL));
        var transformed = Map.of("mode", transformModes, "pivotKind", STRING, "worldPivot", POSITION,
                "independentCount", INTEGER, "changedCount", INTEGER,
                "transforms", merge(array(target), Map.of("maxItems", SceneBatch.MAX_PLACEMENT_TARGETS)));
        var transformOutput = object(merge(transformed, Map.of("sceneRef", REF, "revision", INTEGER,
                "changed", BOOL, "undoToken", REF)), "pivotKind", "worldPivot", "undoToken");
        String transformHelp = "TRANSLATE uses world dx, dy without pivot. ROTATE uses relative clockwise angleDeg. "
                + "SCALE uses a positive uniform factor. Rotation and scale require pivot.kind BOUNDS_CENTER, "
                + "INDIVIDUAL or WORLD_POINT with x,y. Output pivots are world coordinates, angles and scales are local. ";
        register(server, Tool.builder("transform_entities", transformInput).outputSchema(transformOutput)
                .description("Transform 2-64 sprites, animations, Game Objects or independent members in one undo. "
                        + transformHelp + "Selection stays intact. A rotation may disable Repeat.")
                .build(), (studio, args) -> studio.transform((String) args.get("sceneRef"), revision(args), args));
        var anchors = Map.of("above", REF, "below", REF);
        var createLayer = merge(object(merge(anchors, Map.of("operation", Map.of("const", "create_layer", "type", "string"),
                "name", LAYER_NAME, "resultRef", alias)), "above", "below", "resultRef"),
                Map.of("not", Map.of("required", List.of("above", "below"))));
        var editLayer = object(Map.of("operation", Map.of("const", "set_layer_properties", "type", "string"),
                "layerRef", REF, "properties", layerProperties(true)));
        var reorder = merge(object(merge(anchors, Map.of("operation", Map.of("const", "reorder_layer", "type", "string"),
                "layerRef", REF)), "above", "below"), Map.of("oneOf", List.of(Map.of("required", List.of("above")),
                Map.of("required", List.of("below")))));
        var transfer = object(Map.of("operation", Map.of("type", "string", "const", "move_to_layer"),
                "entityRef", REF, "targetLayerRef", REF));
        var operations = Map.of("type", "array", "minItems", 1, "maxItems", SceneBatch.MAX_OPERATIONS,
                "items", Map.of("oneOf", List.of(duplicate, duplicateMany, edit, align, transform, createLayer, editLayer, reorder, transfer)));
        var input = object(Map.of("sceneRef", REF, "expectedRevision", INTEGER, "operations", operations,
                "label", Map.of("type", "string", "minLength", 1, "maxLength", SceneBatch.MAX_LABEL),
                "dryRun", merge(BOOL, Map.of("default", false))), "label", "dryRun");
        var rowDetails = merge(details, transformed);
        rowDetails.put("entityRefs", merge(array(REF), copyList));
        rowDetails.put("rootCount", INTEGER);
        rowDetails.putAll(Map.of("layerRef", REF, "layerIndex", INTEGER, "previousIndex", INTEGER, "resultRef", alias));
        rowDetails.putAll(Map.of("previousLayerRef", REF, "previousOrder", INTEGER, "order", INTEGER,
                "previousZ", Map.of("type", "integer"), "zIndex", Map.of("type", "integer"),
                "resultRefs", merge(array(alias), copyList)));
        rowDetails.put("mode", Map.of("anyOf", List.of(mode, transformModes)));
        var row = object(merge(Map.of("index", INTEGER, "operation", STRING, "changed", BOOL, "entityRef", REF), rowDetails),
                "entityRef", "entityRefs", "rootCount", "mode", "referenceRef", "independentCount", "movedCount", "movements",
                "axis", "units", "spacingSource", "centerStep", "gap", "pivotKind", "worldPivot", "changedCount", "transforms",
                "layerRef", "layerIndex", "previousIndex", "resultRef", "resultRefs", "previousLayerRef",
                "previousOrder", "order", "previousZ", "zIndex");
        var cost = object(Map.of("operations", INTEGER, "copies", INTEGER, "entities", INTEGER, "dataUnits", INTEGER,
                "targetVisits", INTEGER, "createdLayers", INTEGER), "createdLayers");
        var output = object(merge(Map.of("mode", STRING, "sceneRef", REF, "revision", INTEGER, "changed", BOOL,
                "operations", merge(array(row), Map.of("maxItems", SceneBatch.MAX_OPERATIONS)),
                "cost", cost, "studioNanos", INTEGER, "prediction", STRING, "undoToken", REF,
                "aliases", Map.of("type", "object", "additionalProperties", REF)), Map.of(
                "layerAliases", Map.of("type", "object", "additionalProperties", REF))),
                "prediction", "aliases", "layerAliases", "undoToken");
        register(server, Tool.builder("apply_batch", input)
                .description("Apply up to 128 operations in order. create_layer activates a classic layer above the "
                        + "projected active one by default. Use above or below to anchor it, exactly one for reorder_layer. "
                        + "set_layer_properties follows standalone rules. Unlock with locked=false alone. "
                        + "Use a unique resultRef for a new layer, then its alias as layerRef or anchor. "
                        + "Entity aliases and layerAliases share names but not types. Max 128 projected layers. "
                        + "move_to_layer sends a standalone sprite or animation to the front of targetLayerRef, "
                        + "preserving world pose and same-layer rank. Both layers must be writable. "
                        + "Layer batches allow 2048 indexed non-layer objects and 2048 cumulative sibling visits. "
                        + "Indices are step-local, layerIndex 0 is bottom. createdLayers excludes entity copies. "
                        + "Undo reports the first changed layer for layer edits. Refresh layer handles after activation. "
                        + "Use duplicate_entities for standalone sprites and animations on their own layers. "
                        + "Optional resultRefs must give one unique alias per input in order. Max 32 copies, offsets +16,-16. Edit "
                        + "standalone sprites or animations in Inspector units. One group per set_properties. "
                        + "Use align_entities on projected bounds. " + distribution
                        + "Use transform_entities for relative group operations. " + transformHelp
                        + "Earlier aliases like $tree1 are valid in entityRef, entityRefs and referenceRef. "
                        + "Maximum 256 target visits. "
                        + "dryRun predicts changed without reserving IDs. A real change gives one undo token. Never retry uncertain writes.")
                .outputSchema(output).build(), (studio, args) -> studio.batch((String) args.get("sceneRef"),
                        revision(args), (String) args.getOrDefault("label", "Batch edit"),
                        Boolean.TRUE.equals(args.get("dryRun")), (List<?>) args.get("operations")));
    }

    private void registerStructure(McpServer.StreamableSyncSpecification server) {
        var input = Map.of("sceneRef", REF, "entityRef", REF, "expectedRevision", INTEGER);
        var output = Map.of("sceneRef", REF, "entityRef", REF, "revision", INTEGER, "changed", BOOL,
                "undoToken", REF, "layerRef", REF, "position", POSITION);
        var offsets = Map.of("offsetX", merge(NUMBER, Map.of("default", ClipboardService.PASTE_STEP_X)),
                "offsetY", merge(NUMBER, Map.of("default", ClipboardService.PASTE_STEP_Y)));
        register(server, Tool.builder("duplicate_entity", object(merge(input, offsets), "offsetX", "offsetY"))
                .description("Duplicate one scene root with its hierarchy on its source layer. World offsets default "
                        + "to +16, -16 and may be zero. entityRef in the result is the new root. Selection stays unchanged.")
                .outputSchema(object(merge(output, Map.of("originalRef", REF, "createdCount", INTEGER))))
                .build(), (studio, args) -> studio.duplicate((String) args.get("sceneRef"), (String) args.get("entityRef"),
                        revision(args), new Position(((Number) args.getOrDefault("offsetX", ClipboardService.PASTE_STEP_X)).floatValue(),
                                ((Number) args.getOrDefault("offsetY", ClipboardService.PASTE_STEP_Y)).floatValue())));
        var roots = merge(array(REF), Map.of("minItems", 1, "maxItems", SceneBatch.MAX_TARGET_VISITS, "uniqueItems", true));
        var selection = object(merge(Map.of("sceneRef", REF, "expectedRevision", INTEGER, "entityRefs", roots), offsets),
                "offsetX", "offsetY");
        var copy = object(Map.of("originalRef", REF, "entityRef", REF, "layerRef", REF, "position", POSITION));
        register(server, Tool.builder("duplicate_entities", selection)
                .description("Duplicate up to 32 roots together on their own layers, remapping internal links. "
                        + "Offsets default to +16,-16 world units. Covered children are included once. "
                        + "Copies follow retained input order, entityRef is the first copy. Selection stays unchanged.")
                .outputSchema(object(Map.of("sceneRef", REF, "revision", INTEGER, "changed", BOOL,
                        "undoToken", REF, "entityRef", REF, "rootCount", INTEGER, "createdCount", INTEGER,
                        "copies", array(copy))))
                .build(), (studio, args) -> studio.duplicateEntities((String) args.get("sceneRef"),
                        (List<?>) args.get("entityRefs"), revision(args),
                        new Position(((Number) args.getOrDefault("offsetX", ClipboardService.PASTE_STEP_X)).floatValue(),
                                ((Number) args.getOrDefault("offsetY", ClipboardService.PASTE_STEP_Y)).floatValue())));
        var signed = Map.of("type", "integer");
        register(server, Tool.builder("move_to_layer", object(merge(input, Map.of("targetLayerRef", REF))))
                .description("Move one scene root and its descendants to the top of an existing layer. Order is "
                        + "zero-based from the top. Logical world pose stays fixed. Same layer does nothing.")
                .outputSchema(object(merge(output, Map.of("previousLayerRef", REF, "previousPosition", POSITION,
                        "previousOrder", INTEGER, "order", INTEGER, "previousZ", signed, "zIndex", signed)), "undoToken"))
                .build(), (studio, args) -> studio.moveToLayer((String) args.get("sceneRef"), (String) args.get("entityRef"),
                        revision(args), (String) args.get("targetLayerRef")));
        var confirmation = merge(array(REF), Map.of("minItems", 1, "uniqueItems", true));
        var affected = object(Map.of("entityRef", REF, "role", Map.of("type", "string",
                "enum", List.of("root", "descendant", "dependency"))));
        register(server, Tool.builder("delete_entity", object(merge(input, Map.of("previewOnly", BOOL,
                        "expectedAffectedRefs", confirmation)), "previewOnly", "expectedAffectedRefs"))
                .description("Delete one scene root only, never its asset. Use previewOnly=true for a read-only impact. "
                        + "For cascades, preview first and confirm every affected entityRef including the root in "
                        + "expectedAffectedRefs at that revision. Maximum 100 including joints. Undo restores the same references.")
                .outputSchema(object(merge(output, Map.of("previewOnly", BOOL, "affectedCount", INTEGER,
                        "affected", array(affected))), "undoToken"))
                .build(), (studio, args) -> studio.delete((String) args.get("sceneRef"), (String) args.get("entityRef"),
                        revision(args), Boolean.TRUE.equals(args.get("previewOnly")), (List<?>) args.get("expectedAffectedRefs")));
    }

    private void registerTiledInspection(McpServer.StreamableSyncSpecification server, Map<String, ?> paged) {
        var coordinate = Map.of("type", "integer", "minimum", 0, "maximum", Integer.MAX_VALUE);
        var length = Map.of("type", "integer", "minimum", 1, "maximum", Integer.MAX_VALUE);
        var rect = object(Map.of("x", coordinate, "y", coordinate, "width", length, "height", length));
        var view = Map.of("type", "string", "enum", List.of("summary", "cells", "volumes"), "default", "summary");
        var input = object(merge(paged, Map.of("entityRef", REF, "view", view, "rect", rect, "volumeRef", REF)),
                "expectedRevision", "offset", "limit", "view", "rect", "volumeRef");
        var signed = Map.<String, Object>of("type", "integer");
        var cell = object(Map.of("x", INTEGER, "y", INTEGER, "occupied", BOOL, "override", BOOL,
                "altitude", NUMBER, "height", NUMBER, "spatialFlags", signed, "transformFlags", INTEGER,
                "vertices", array(POSITION)));
        var wall = new LinkedHashMap<String, Object>();
        fields(wall, REF, "volumeRef structureRef");
        fields(wall, INTEGER, "memberCount linkCount anchorCount");
        fields(wall, NUMBER, "x y width depth altitude height");
        fields(wall, BOOL, "anchorsAuthored actorOccluder lightOccluder shadowCaster shadeUnlitFaces "
                + "silhouetteShadowCaster particleOccluder collisionLinked");
        wall.put("name", STRING);
        var detail = object(Map.of("kind", STRING, "x", signed, "y", signed, "volumeRef", REF,
                "face", INTEGER, "otherFace", INTEGER), "x", "y", "volumeRef", "face", "otherFace");
        var common = new LinkedHashMap<String, Object>();
        fields(common, REF, "sceneRef entityRef mapRef layerRef");
        fields(common, INTEGER, "revision volumeCount");
        fields(common, signed, "contentRevision contentStateRevision volumeRevision");
        fields(common, NUMBER, "defaultTileAltitude defaultTileHeight");
        common.put("spatialEnabled", BOOL);
        common.put("origin", POSITION);
        common.put("view", view);
        common.put("projection", STRING);
        var extra = new LinkedHashMap<String, Object>();
        fields(extra, INTEGER, "mapWidth mapHeight widthCells heightCells tileWidth tileHeight chunkSize "
                + "offset limit total nextOffset");
        fields(extra, BOOL, "visible locked collisionEnabled activationAllowed");
        extra.put("activationRejection", STRING);
        extra.put("conflictingMapRef", REF);
        extra.put("cells", array(cell));
        extra.put("volumes", array(object(wall, "name")));
        extra.put("details", array(detail));
        register(server, Tool.builder("inspect_tiled_spatial", input).annotations(READ)
                .description("Read a TILE child entityRef from list_entities/get_entity. Map roots and other kinds "
                        + "are invalid. Summary takes no paging, rect or volumeRef. Activation describes scene rules, "
                        + "not client permissions. Origin and vertices are world pixels on defaultTileAltitude, "
                        + "before display offsets. Cells require only rect, nonnegative grid x/y, exclusive end, "
                        + "up to 65536 cells in bounds, y then x including empty cells. override=false inherits "
                        + "defaults. Volumes in collection order use continuous grid units and absolute pixel altitudes "
                        + "and heights. Flags describe authored settings, not proof of particle occlusion. "
                        + "With volumeRef, page details in stored anchor, explicit link, then structure member order "
                        + "(including self). Face bits are -X/+X/-Y/+Y = 1/2/4/8, zero for overlap. "
                        + "Start at offset 0, limit 1..100. On RESTART_PAGINATION, stale revision, or expired refs "
                        + "reread from the beginning. Session retains 64 queries and 8 volume collections "
                        + "(65536 volumes plus links each). BUSY means pending publication. Invalid transforms "
                        + "or unavailable projections yield no coordinates.")
                .outputSchema(object(merge(common, extra), extra.keySet().toArray(String[]::new))).build(),
                (studio, args) -> {
                    String mode = (String) args.getOrDefault("view", "summary");
                    if (mode.equals("summary") && (args.containsKey("offset") || args.containsKey("limit"))) {
                        throw new Failure("INVALID_QUERY");
                    }
                    return studio.inspectTiledSpatial(read(args), (String) args.get("entityRef"), mode,
                            (Map<?, ?>) args.get("rect"), (String) args.get("volumeRef"), page(args));
                });
    }

    private void registerJointEdit(McpServer.StreamableSyncSpecification server) {
        var common = Map.of("sceneRef", REF, "expectedRevision", INTEGER,
                "previewOnly", merge(BOOL, Map.of("default", true)), "previewRef", REF);
        var add = merge(common, Map.of("action", Map.of("const", "add"), "bodyARef", REF, "bodyBRef", REF));
        var distance = Map.of("const", "DISTANCE");
        var revolute = Map.of("const", "REVOLUTE");
        var addDistance = object(merge(add, Map.of("type", distance)), "previewOnly", "previewRef");
        var pivotTypes = List.of("REVOLUTE", "PRISMATIC", "WHEEL", "WELD");
        var addPivot = object(merge(add, Map.of("type", Map.of("enum", pivotTypes), "pivotWorld", POSITION)),
                "previewOnly", "previewRef");
        var local = Map.of("collideConnected", BOOL, "anchorA", POSITION, "anchorB", POSITION);
        var nonnegative = Map.of("type", "number", "minimum", 0);
        var spring = merge(local, Map.of("lengthM", Map.of("type", "number", "minimum", .001),
                "frequencyHz", nonnegative, "dampingRatio", Map.of("type", "number", "minimum", 0, "maximum", 1)));
        var motor = Map.of("enableLimit", BOOL, "lowerAngleRad", NUMBER, "upperAngleRad", NUMBER,
                "enableMotor", BOOL, "motorSpeedRad", NUMBER, "maxMotorTorque", nonnegative);
        var hinge = merge(local, motor);
        var slider = Map.of("axis", POSITION, "enableLimit", BOOL, "lowerTranslationM", NUMBER,
                "upperTranslationM", NUMBER, "enableMotor", BOOL, "motorSpeedMps", NUMBER, "maxMotorForce", nonnegative);
        var wheel = Map.of("axis", POSITION, "frequencyHz", nonnegative, "dampingRatio", nonnegative,
                "enableMotor", BOOL, "motorSpeedRad", NUMBER, "maxMotorTorque", nonnegative);
        var weld = Map.of("referenceAngleRad", NUMBER, "frequencyHz", nonnegative,
                "dampingRatio", Map.of("type", "number", "minimum", 0, "maximum", 1));
        var pivot = Map.of("collideConnected", BOOL, "pivotWorld", POSITION);
        var changes = Map.of("anyOf", List.of(patch(spring), patch(hinge), patch(merge(motor, pivot)),
                patch(merge(slider, local)), patch(merge(slider, pivot)), patch(merge(wheel, local)), patch(merge(wheel, pivot)),
                patch(merge(weld, local)), patch(merge(weld, pivot))));
        var update = object(merge(common, Map.of("action", Map.of("const", "update"), "jointRef", REF, "patch", changes)),
                "previewOnly", "previewRef");
        var remove = object(merge(common, Map.of("action", Map.of("const", "remove"), "jointRef", REF)),
                "previewOnly", "previewRef");
        var action = Map.of("type", "string", "enum", List.of("add", "update", "remove"));
        var fields = merge(common, Map.of("action", action, "type", Map.of("enum", List.of("DISTANCE", "REVOLUTE", "PRISMATIC", "WHEEL", "WELD")),
                "jointRef", REF, "bodyARef", REF, "bodyBRef", REF, "pivotWorld", POSITION, "patch", changes));
        var input = merge(object(fields, "previewOnly", "previewRef", "type", "jointRef", "bodyARef", "bodyBRef",
                "pivotWorld", "patch"), Map.of("oneOf", List.of(addDistance, addPivot, update, remove)));
        var state = Map.of("oneOf", List.of(object(Map.of("present", Map.of("const", false))),
                object(merge(spring, Map.of("type", distance))), object(merge(hinge, Map.of("type", revolute))),
                object(merge(merge(slider, local), Map.of("type", Map.of("const", "PRISMATIC")))),
                object(merge(merge(wheel, local), Map.of("type", Map.of("const", "WHEEL")))),
                object(merge(merge(weld, local), Map.of("type", Map.of("const", "WELD"))))));
        var units = Map.of("oneOf", List.of(jointUnitSchema(PhysicsJointComponent.TYPE_DISTANCE),
                jointUnitSchema(PhysicsJointComponent.TYPE_PRISMATIC), jointUnitSchema(PhysicsJointComponent.TYPE_WHEEL),
                jointUnitSchema(PhysicsJointComponent.TYPE_WELD)));
        var output = new LinkedHashMap<String, Object>();
        fields(output, REF, "sceneRef bodyARef bodyBRef jointRef previewRef undoToken");
        fields(output, BOOL, "previewOnly wouldChange changed");
        output.put("before", state);
        output.put("after", state);
        output.put("revision", INTEGER);
        output.put("action", action);
        output.put("impact", object(Map.of("pixelsPerMeter", NUMBER, "units", units, "targetJointRef", REF,
                "removedJointRefs", array(REF), "jointCountDelta", Map.of("type", "integer",
                        "enum", List.of(-1, 0, 1))), "targetJointRef"));
        register(server, Tool.builder("edit_physics_joint", input)
                .description("Add one native DISTANCE between body centers or REVOLUTE, PRISMATIC, WHEEL or WELD at pivotWorld. "
                        + "Use ordered entity refs from inspect_physics. Update one joint by jointRef in a separate edit. "
                        + "Use local world units for anchors or a single world pivot except for DISTANCE. "
                        + "For PRISMATIC and WHEEL use a nonzero local axis on body A. PRISMATIC normalizes the supplied axis. WHEEL keeps raw coordinates. "
                        + "WELD takes a signed referenceAngleRad (body B minus A) without wrapping. "
                        + "Lengths in meters, angles in radians. PRISMATIC speed in m/s and force in N. "
                        + "Angular speed in rad/s and torque in N*m. Remove keeps both bodies. "
                        + "Gear sources are protected. Preview by default, then repeat exactly with previewOnly=false "
                        + "and the single-use previewRef within two minutes. Rediscover joints after every edit or undo. "
                        + "After a lost reply or OUTCOME_UNKNOWN inspect the scene without retrying.")
                .outputSchema(object(output, "jointRef", "previewRef", "undoToken")).build(), StudioAutomation::editPhysicsJoint);
    }

    private static Map<String, Object> jointUnitSchema(int type) {
        var constants = new LinkedHashMap<String, Object>();
        StudioAutomation.jointUnits(type).forEach((key, unit) -> constants.put(key, Map.of("const", unit)));
        return object(constants);
    }

    private void registerShapeEdit(McpServer.StreamableSyncSpecification server) {
        var action = Map.of("type", "string", "enum", List.of("add", "update", "duplicate", "remove", "auto_size"));
        var common = Map.of("sceneRef", REF, "entityRef", REF, "expectedRevision", INTEGER,
                "previewOnly", merge(BOOL, Map.of("default", true)), "previewRef", REF);
        var properties = new LinkedHashMap<String, Object>();
        fields(properties, NUMBER, "offsetX offsetY");
        fields(properties, Map.of("type", "number", "minimum", 0), "density friction restitution");
        fields(properties, Map.of("type", "integer", "minimum", 0, "maximum", 65535), "categoryBits maskBits");
        properties.put("groupIndex", Map.of("type", "integer", "minimum", -32768, "maximum", 32767));
        properties.put("sensor", BOOL);
        var dimension = Map.of("type", "number", "exclusiveMinimum", 0);
        var box = Map.of("kind", Map.of("const", "BOX"), "width", dimension, "height", dimension);
        var circle = Map.of("kind", Map.of("const", "CIRCLE"), "diameter", dimension);
        var polygon = Map.of("kind", Map.of("const", "POLYGON"), "vertices",
                Map.of("type", "array", "items", POSITION, "minItems", 3, "maxItems", 100));
        var optional = properties.keySet().toArray(String[]::new);
        var shape = Map.of("oneOf", List.of(object(merge(properties, box), optional),
                object(merge(properties, circle), optional), object(merge(properties, polygon), optional)));
        var changes = Map.of("anyOf", List.of(patch(merge(properties, box)), patch(merge(properties, circle)),
                patch(merge(properties, polygon))));
        var add = object(merge(common, Map.of("action", Map.of("const", "add"), "shape", shape)),
                "previewOnly", "previewRef");
        var update = object(merge(common, Map.of("action", Map.of("const", "update"), "shapeRef", REF, "patch", changes)),
                "previewOnly", "previewRef");
        var targeted = object(merge(common, Map.of("action", Map.of("enum", List.of("duplicate", "remove", "auto_size")),
                "shapeRef", REF)), "previewOnly", "previewRef");
        var input = merge(object(merge(common, Map.of("action", action, "shape", shape, "shapeRef", REF, "patch", changes)),
                "previewOnly", "previewRef", "shape", "shapeRef", "patch"), Map.of("oneOf", List.of(add, update, targeted)));
        var state = merge(properties, Map.of("angleDegrees", NUMBER, "enabled", BOOL, "linked", BOOL));
        var values = Map.of("oneOf", List.of(object(Map.of("present", Map.of("const", false))),
                object(merge(state, box)), object(merge(state, circle)), object(merge(state, polygon))));
        var sprite = object(Map.of("width", NUMBER, "height", NUMBER, "scaleX", NUMBER, "scaleY", NUMBER));
        var impact = object(Map.of("entityRef", REF, "pixelsPerMeter", NUMBER, "units", STRING, "sprite", sprite,
                "beforeShapeRefs", array(REF), "survivingShapeRefs", array(REF), "afterCount", INTEGER,
                "targetShapeRef", REF, "insertAfterShapeRef", REF), "targetShapeRef", "insertAfterShapeRef", "sprite");
        var output = new LinkedHashMap<String, Object>();
        fields(output, REF, "sceneRef entityRef shapeRef previewRef undoToken");
        fields(output, BOOL, "previewOnly wouldChange changed");
        output.put("before", values);
        output.put("after", values);
        output.put("impact", impact);
        output.put("revision", INTEGER);
        output.put("action", action);
        register(server, Tool.builder("edit_physics_shape", input)
                .description("Add, update, duplicate or remove one independent BOX, CIRCLE or POLYGON on an actor body. "
                        + "For polygons supply 3-100 ordered local vertices, implicitly closed, without holes. "
                        + "Replace the entire contour. Output shows effective winding. Convex pieces are never targets. "
                        + "Duplicate inserts after its source. Remove keeps the body. "
                        + "Use auto_size once on BOX or CIRCLE from absolute scaled sprite dimensions, "
                        + "using the smaller dimension for diameter. Only update takes a patch. "
                        + "Use inspect_physics source refs. Full dimensions and offsets are local world units. "
                        + "Supply all destination dimensions on type change. Minimum half size is 0.001 m. "
                        + "Preview by default. Repeat exactly with previewOnly=false and this session's single-use "
                        + "previewRef within two minutes. Impact uses prior references. Rediscover all shapes after "
                        + "each change. After a lost reply or OUTCOME_UNKNOWN read get_scene and inspect_physics without retrying.")
                .outputSchema(object(output, "shapeRef", "previewRef", "undoToken")).build(), StudioAutomation::editPhysicsShape);
    }

    private void registerBodyEdit(McpServer.StreamableSyncSpecification server) {
        var type = Map.of("type", "string", "enum", List.of("STATIC", "KINEMATIC", "DYNAMIC"));
        var action = Map.of("type", "string", "enum", List.of("add", "update", "remove"));
        var damping = Map.of("type", "number", "minimum", 0);
        var values = Map.of("type", type, "gravityScale", NUMBER, "linearDamping", damping,
                "angularDamping", damping, "fixedRotation", BOOL, "bullet", BOOL, "allowSleep", BOOL);
        var common = Map.of("sceneRef", REF, "entityRef", REF, "expectedRevision", INTEGER,
                "previewOnly", merge(BOOL, Map.of("default", true)), "previewRef", REF);
        var add = object(merge(common, Map.of("action", Map.of("const", "add"), "type", type)),
                "type", "previewOnly", "previewRef");
        var update = object(merge(common, Map.of("action", Map.of("const", "update"), "patch", patch(values))),
                "previewOnly", "previewRef");
        var remove = object(merge(common, Map.of("action", Map.of("const", "remove"))), "previewOnly", "previewRef");
        var input = merge(object(merge(common, Map.of("action", action, "type", type, "patch", patch(values))),
                "previewOnly", "previewRef", "type", "patch"), Map.of("oneOf", List.of(add, update, remove)));
        var state = Map.of("oneOf", List.of(object(Map.of("present", Map.of("const", false))),
                object(merge(values, Map.of("present", Map.of("const", true), "awake", BOOL)))));
        var box = object(Map.of("widthM", NUMBER, "heightM", NUMBER, "width", NUMBER, "height", NUMBER));
        var joint = object(Map.of("jointRef", REF, "type", STRING, "relation", STRING, "removed", BOOL));
        var impact = object(Map.of("createsTransform", BOOL, "pixelsPerMeter", NUMBER, "childRefs", array(REF),
                "defaultBox", box, "shapeRefs", array(REF), "joints", array(joint),
                "removedShapeRefs", array(REF), "removedJointRefs", array(REF),
                "preservedBodyRefs", array(REF)), "defaultBox");
        var output = new LinkedHashMap<String, Object>();
        fields(output, REF, "sceneRef entityRef previewRef undoToken");
        fields(output, BOOL, "previewOnly wouldChange changed");
        output.put("before", state);
        output.put("after", state);
        output.put("impact", impact);
        output.put("revision", INTEGER);
        output.put("action", action);
        register(server, Tool.builder("edit_physics_body", input)
                .description("Add one actor body (default DYNAMIC, native box dimensions in metres and scene units) "
                        + "update its properties or remove only its physics. Physics must already be enabled. "
                        + "Remove accepts no patch. Review all removedShapeRefs and removedJointRefs, including indirect "
                        + "Gear dependencies. The actor, transform, children, animation and Spatial data remain. "
                        + "Preview by default. To confirm repeat exactly with previewOnly=false and this session's "
                        + "latest single-use previewRef within two minutes. After an uncertain response read get_scene, "
                        + "get_entity and inspect_physics. Never replay automatically.")
                .outputSchema(object(output, "previewRef", "undoToken")).build(), StudioAutomation::editPhysicsBody);
    }

    private void registerScenePhysics(McpServer.StreamableSyncSpecification server) {
        var action = Map.of("type", "string", "enum", List.of("enable", "update"));
        var input = object(Map.of("sceneRef", REF, "expectedRevision", INTEGER, "action", action,
                "gravity", POSITION, "pixelsPerMeter", Map.of("type", "number", "exclusiveMinimum", 0),
                "previewOnly", merge(BOOL, Map.of("default", true)), "previewRef", REF),
                "gravity", "pixelsPerMeter", "previewOnly", "previewRef");
        var settings = object(Map.of("physicsEnabled", BOOL, "gravity", POSITION, "pixelsPerMeter", NUMBER,
                "doSleep", BOOL));
        var output = new LinkedHashMap<String, Object>();
        fields(output, REF, "sceneRef previewRef undoToken");
        fields(output, BOOL, "previewOnly wouldChange changed emptyPhysics nativeVerificationPending");
        output.put("before", settings);
        output.put("after", settings);
        output.put("revision", INTEGER);
        output.put("action", action);
        output.put("units", object(Map.of("gravity", STRING, "pixelsPerMeter", STRING)));
        output.put("effect", Map.of("type", "string", "enum",
                List.of("none", "initialize", "synchronizeScale", "setGravity")));
        register(server, Tool.builder("configure_scene_physics", input)
                .description("Enable scene physics on a scene without physics data, optionally with gravity (x,y in "
                        + "m/s^2) and initial pixelsPerMeter. Use update on an enabled scene with at least one setting. "
                        + "Gravity can change on populated scenes. A scale change needs empty physics. No disable or "
                        + "purge. Preview checks the active document, revision, current binding and dependencies. "
                        + "Native initialization or synchronization and verification happen only on application. "
                        + "If authorized and wouldChange, repeat the same arguments with previewOnly=false and this "
                        + "session's latest single-use previewRef within two minutes. Use inspect_physics after a "
                        + "lost response. Never retry an uncertain edit.")
                .outputSchema(object(output, "previewRef", "undoToken")).build(), (studio, args) -> {
                    var gravity = (Map<?, ?>) args.get("gravity");
                    return studio.configureScenePhysics((String) args.get("sceneRef"), revision(args),
                            (String) args.get("action"), gravity == null ? null : physicsNumber(gravity.get("x")),
                            gravity == null ? null : physicsNumber(gravity.get("y")),
                            args.containsKey("pixelsPerMeter") ? physicsNumber(args.get("pixelsPerMeter")) : null,
                            !Boolean.FALSE.equals(args.get("previewOnly")), (String) args.get("previewRef"));
                });
    }

    private static float physicsNumber(Object value) {
        if (!(value instanceof Number n) || !Float.isFinite(n.floatValue())
                || n.floatValue() == 0 && n.doubleValue() != 0) {
            throw new Failure("INVALID_SETTINGS");
        }
        return n.floatValue();
    }

    private void registerPhysicsInspection(McpServer.StreamableSyncSpecification server, Map<String, ?> paged) {
        var view = Map.of("type", "string", "enum", List.of("scene", "bodies", "shapes", "joints"), "default", "scene");
        var input = object(merge(paged, Map.of("view", view, "entityRef", REF, "shapeRef", REF, "jointRef", REF)),
                "expectedRevision", "view", "entityRef", "shapeRef", "jointRef", "offset", "limit");
        var body = new LinkedHashMap<String, Object>();
        body.put("entityRef", REF);
        body.put("name", STRING);
        body.put("shapeCount", INTEGER);
        body.put("type", Map.of("type", "string", "enum", List.of("STATIC", "KINEMATIC", "DYNAMIC")));
        fields(body, NUMBER, "gravityScale linearDamping angularDamping");
        fields(body, BOOL, "staticOnly fixedRotation bullet allowSleep");

        var shape = new LinkedHashMap<String, Object>();
        shape.put("shapeRef", REF);
        shape.put("kind", Map.of("type", "string", "enum", List.of("BOX", "CIRCLE", "POLYGON")));
        fields(shape, BOOL, "enabled sensor linked");
        fields(shape, NUMBER, "density friction restitution");
        fields(shape, Map.of("type", "integer", "minimum", 0, "maximum", 65535), "categoryBits maskBits");
        shape.put("groupIndex", Map.of("type", "integer", "minimum", -32768, "maximum", 32767));
        var geometry = new LinkedHashMap<String, Object>();
        fields(geometry, NUMBER, "offsetX offsetY angleDegrees width height diameter");
        geometry.put("volumeRef", REF);
        geometry.put("vertices", array(POSITION));

        var joint = new LinkedHashMap<String, Object>();
        fields(joint, REF, "jointRef bodyARef bodyBRef");
        fields(joint, POSITION, "anchorA anchorB");
        joint.put("collideConnected", BOOL);
        joint.put("type", STRING);
        var params = new LinkedHashMap<String, Object>();
        fields(params, NUMBER, "lengthM frequencyHz dampingRatio lowerAngleRad upperAngleRad motorSpeedRad "
                + "maxMotorTorque lowerTranslationM upperTranslationM motorSpeedMps maxMotorForce referenceAngleRad "
                + "maxForce maxTorque angularOffsetRad correctionFactor lengthAM lengthBM ratio");
        fields(params, POSITION, "axis linearOffset groundA groundB");
        fields(params, BOOL, "enableLimit enableMotor");
        fields(params, REF, "joint1Ref joint2Ref");
        var common = Map.of("sceneRef", REF, "revision", INTEGER, "view", view, "physicsEnabled", BOOL,
                "pixelsPerMeter", NUMBER, "gravity", POSITION, "doSleep", BOOL);
        var extra = new LinkedHashMap<String, Object>();
        fields(extra, INTEGER, "bodyCount jointCount offset limit total nextOffset");
        extra.put("entityRef", REF);
        extra.put("bodies", array(object(body)));
        extra.put("shapes", array(object(merge(shape, geometry), geometry.keySet().toArray(String[]::new))));
        extra.put("joints", array(object(merge(joint, params), params.keySet().toArray(String[]::new))));
        register(server, Tool.builder("inspect_physics", input).annotations(READ)
                .description("Read authored Physics in the active scene, without changing focus. Scene (default) "
                        + "takes no filters or paging. List bodies or pass a body entityRef. Shapes requires its "
                        + "owner entityRef and returns source shapes, not compiled pieces. Use shapeRef for one "
                        + "source. Linked geometry comes from inspect_tiled_spatial with the same entityRef and "
                        + "volumeRef. Joints accepts a body entityRef or a jointRef. Native joints without a stable "
                        + "entity reference have revision-scoped read handles. "
                        + "Shape dimensions, offsets, vertices and joint anchors are local world units. Ground anchors "
                        + "are world positions. Gravity is m/s^2, damping is nonnegative, angles and speeds use the "
                        + "indicated degrees, radians, metres or per-second units. Tiled bodies are static only. "
                        + "Use offset 0, limit 1..100 and expectedRevision for continuation. Rediscover after "
                        + "replacement, document changes, expired references or RESTART_PAGINATION.")
                .outputSchema(object(merge(common, extra), extra.keySet().toArray(String[]::new))).build(),
                (studio, args) -> {
                    String mode = (String) args.getOrDefault("view", "scene");
                    if (mode.equals("scene") && (args.containsKey("offset") || args.containsKey("limit"))) {
                        throw new Failure("INVALID_QUERY");
                    }
                    return studio.inspectPhysics(read(args), mode, (String) args.get("entityRef"),
                            (String) args.get("shapeRef"), (String) args.get("jointRef"), page(args));
                });
    }

    private void registerHudWrite(McpServer.StreamableSyncSpecification server, boolean undo) {
        String name = undo ? "undo_hud" : "edit_hud";
        String description = undo
                ? "Undo the last verified HUD update in this session. Use the hudRef, revision as expectedRevision "
                + "and undoToken from the applied result. A native edit or history navigation invalidates the token. "
                + "No scene undo, save or redo. On uncertainty inspect_hud again. Never retry automatically."
                : "Edit the active author HUD. Use inspect_hud first. For create, supply kind and exactly one "
                + "parentRef (Group, Stack, empty Container or ScrollPane) or empty cellRef (Table, Window or Dialog). "
                + "TABLE needs rows and columns 1..64. IMAGE needs an available project image resourceRef. "
                + "Optional initial node patch. The applied nodeRef is fresh. For update, "
                + "use nodeRef for visible, FREE dimensions and placement, eligible table fillParent, text on "
                + "labels, text buttons, CheckBox and non-password TextField (also messageText, maxLength), "
                + "TextraLabel typingEnabled, CheckBox checked, ProgressBar or Slider range, disabled where supported. "
                + "SelectBox (unique items, maxListCount 0 unlimited) and List (required) accept up to 100 items "
                + "as strings on create. On update use items with operation add/rename (text), move (toIndex) or "
                + "remove, and index. Zero-based, toIndex is the final rank. Selection follows the row or its "
                + "successor then predecessor on removal. selectedIndex -1 only for empty or optional List. "
                + "WINDOW and DIALOG accept title, movable, resizable, modal, keepWithinStage. A modal Dialog "
                + "must be a FREE child of the root Group. Dialog starts closed in Test and rejects visible. "
                + "Both start at 240x160 with a 1x1 grid. CELL writes preferred size on the host. "
                + "SCROLL_PANE takes one direct child, e.g. a Table. Configure scrollingDisabledX/Y, "
                + "fadeScrollBars, flickScroll, smoothScrolling and overscrollX/Y. "
                + "Set tooltip.enabled true with optional text, false alone to remove. Inspect again before "
                + "assigning tooltip.styleRef (tooltip role) or tooltip.fontRef on update. "
                + "After creation, discover resources via inspect_hud. Update with widget styleRef (including "
                + "built-in Default), bitmap fontRef or images keyed by button state. Only use fresh resourceRef "
                + "options of the right role, never names, paths or IDs. Null clears font or individual image "
                + "overrides. Use cellRef for constraints. Omit to keep. Null resets min, pref and max cell sizes. "
                + "For action skin, supply only the HUD target and skinRef from skin options or null to remove. "
                + "Check all styles including hidden widgets and tooltips. "
                + "For dialog_result specify dialogRef and operation add, update, move or remove. Add a "
                + "TEXT_BUTTON, IMAGE_BUTTON or IMAGE_TEXT_BUTTON using kind. Default resultId is generated "
                + "(result-1 etc.), closeAfterActivation defaults true. Supply nodeRef for existing results. "
                + "Move by offset -1 or 1. Add/update allow a unique nonblank resultId, closeAfterActivation "
                + "and compatible patch.text. Update also accepts patch.styleRef, fontRef and images by type. "
                + "For window_action use an ordinary button nodeRef, a Window or Dialog targetRef and operation "
                + "add (windowAction SHOW, HIDE or TOGGLE), update (windowAction and/or replacementRef), "
                + "or remove. One action per target. Hidden ancestors stay hidden. "
                + "For remove, review the subtree and every lost action on surviving owners (zero-based index). "
                + "At most 100 nodes and 100 lost actions. Applied parentRef and any freed cellRef are fresh. "
                + "For action table, use operation and cellRef. Merge needs otherCellRef in the same row, "
                + "delete_column needs a zero-based logicalColumn covered by the anchor. For move_content (empty "
                + "destination) or swap_contents (occupied destination), use an occupied cellRef and a distinct "
                + "otherCellRef in the same table. Constraints stay with each cell. No patch. Review table.cells "
                + "before/after (new cells have no ref), constraints and fallback. Shift intervals are inclusive "
                + "in the old grid. The applied nodeRef identifies the table. "
                + "Preview by default. Review authored values and derived layout changes. Materialization occurs "
                + "only on apply. If changed and authorized, repeat the same edit with previewOnly=false and "
                + "the latest single-use previewRef within two minutes. One native undo, no save. Rediscover "
                + "targets after publication. If uncertain, inspect_hud then capture_hud. Never retry automatically.";
        expose(server, Tool.builder(name, HudSchema.writeInput(undo))
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(!undo)
                        .idempotentHint(false).openWorldHint(false).build())
                .description(description).outputSchema(HudSchema.writeOutput(undo)).build(), (exchange, request) -> {
            String id = exchange.sessionId();
            var args = request.arguments() == null ? Map.<String, Object>of() : request.arguments();
            try {
                boolean confirming = Boolean.FALSE.equals(args.get("previewOnly")) || args.containsKey("previewRef");
                Object result;
                if ("skin".equals(args.get("action"))
                        || "create".equals(args.get("action")) && "IMAGE".equals(args.get("kind"))
                        || args.get("patch") instanceof Map<?, ?> patch
                        && (patch.containsKey("styleRef") || patch.containsKey("fontRef") || patch.containsKey("images")
                        || "update".equals(args.get("action")) && patch.containsKey("tooltip"))) {
                    result = queue.publication(id, slot -> {
                        var stage = slot.studio(() -> hudInput(() -> session(id).hud().resourceCheck(confirming,
                                () -> parseHudEdit(args), hudAccess(id, name, slot::check))));
                        slot.check();
                        var proof = hudInput(() -> stage.sources().verify(slot::check));
                        return slot.commit(running -> hudInput(() -> session(id).hud().update(confirming,
                                stage::request, stage, proof, hudAccess(id, name, running), StudioTools::boundHud)));
                    });
                } else {
                    result = queue.guarded(id, running -> hudInput(() -> {
                        var hud = session(id).hud();
                        Runnable check = hudAccess(id, name, running);
                        if (undo) {
                            return hud.undo(HudSchema.parseUndo(args), check);
                        }
                        return hud.update(confirming, () -> parseHudEdit(args), null, null,
                                check, StudioTools::boundHud);
                    }));
                }
                return CallToolResult.builder().structuredContent(result).build();
            } catch (Failure failed) {
                return hudError(failed.getMessage());
            }
        });
    }

    private Runnable hudAccess(String id, String name, Runnable running) {
        return () -> {
            running.run();
            if (!access.live(id) || !access.allows(name)) {
                throw new Failure("ACCESS_DENIED");
            }
        };
    }

    private static HudReads.Update parseHudEdit(Map<String, Object> args) {
        boundHud(args);
        return HudSchema.parseUpdate(args);
    }

    private static void boundHud(Map<String, Object> value) {
        var json = GAME_OBJECT_JSON.valueToTree(value);
        checkHudSize(json);
        int limit = value.containsKey("choices") ? 504 : 512;
        if (GAME_OBJECT_JSON.writeValueAsBytes(json).length > limit * 1024) {
            throw new Failure("DATA_LIMIT");
        }
    }

    private static <T> T hudInput(Supplier<T> decode) {
        try {
            return decode.get();
        } catch (IllegalArgumentException | games.pixscape.studio.service.hud.HudEditRejectedException invalid) {
            if (invalid.getCause() instanceof Failure failure) {
                throw failure;
            }
            throw new Failure("INVALID_HUD_EDIT");
        }
    }

    private void registerHudOpening(McpServer.StreamableSyncSpecification server) {
        String name = "open_hud_screen";
        expose(server, Tool.builder(name, HudSchema.screenInput("screenRef"))
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(false)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Explicitly switch to one HUD from inspect_hud view=catalog. Requires Studio editing. "
                        + "Preview by default. An active target has no effect. Otherwise confirm the same screenRef "
                        + "within two minutes using previewOnly=false and the one-use previewRef. An open tab keeps "
                        + "its unsaved state. Activation can leave a tab in ERROR. No save, association or undo. "
                        + "After any switch or uncertain outcome read inspect_hud with empty arguments before "
                        + "editing or capturing. Never retry automatically.")
                .outputSchema(HudSchema.openingOutput()).build(), (exchange, request) -> {
            String id = exchange.sessionId();
            try {
                var intent = HudSchema.screenIntent(request.arguments(), "screenRef");
                var result = queue.publication(id, slot -> {
                    var input = slot.studio(() -> {
                        hudAccess(id, name, slot::check).run();
                        return session(id).beginHudOpening(intent.value(), intent.confirmation());
                    });
                    var source = input.target().source();
                    games.pixscape.studio.service.hud.SceneHudSource.Verified verified;
                    try {
                        verified = source == null ? null : source.verified(slot::check);
                    } catch (Failure failed) {
                        throw failed;
                    } catch (java.io.IOException | RuntimeException invalid) {
                        throw new Failure("INVALID_HUD_SOURCE");
                    }
                    return slot.commit(running -> session(id).finishHudOpening(
                            input, verified, hudAccess(id, name, running)));
                });
                return CallToolResult.builder().structuredContent(result).build();
            } catch (Failure failed) {
                String code = failed.getMessage();
                String reason = "Read inspect_hud with empty arguments and rediscover the target before a new preview.";
                return CallToolResult.builder().isError(true).addTextContent(code + ". " + reason)
                        .structuredContent(Map.of("code", code, "reason", reason)).build();
            } catch (IllegalArgumentException invalid) {
                return screenError("INVALID_HUD_QUERY");
            }
        });
    }

    private void registerHudCreation(McpServer.StreamableSyncSpecification server, ImageImportSource input) {
        String name = "create_hud_screen";
        expose(server, Tool.builder(name, HudSchema.screenInput("name"))
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(false)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Create a durable blank project HUD with one empty expanding TABLE cell. Use a simple "
                        + "name without a path or extension. No overwrite, editor activation, scene association, "
                        + "save of open documents or undo. Preview by default. Confirm the same name within two "
                        + "minutes with previewOnly=false and the one-use previewRef. If refreshPending, rediscover "
                        + "via inspect_hud view=catalog. A screenRef is for discovery only. After an uncertain result "
                        + "check both files even if absent from the catalog. Never retry automatically.")
                .outputSchema(HudSchema.creationOutput()).build(), (exchange, request) -> {
            String id = exchange.sessionId();
            try {
                var intent = HudSchema.screenIntent(request.arguments(), "name");
                HudScreenPublication.simpleName(intent.value());
                var data = queue.publication(id, slot -> createHudScreen(id, input, intent, slot));
                return CallToolResult.builder().structuredContent(data).build();
            } catch (Failure failed) {
                return screenError(failed.getMessage());
            } catch (HudScreenPublication.Conflict conflict) {
                return screenError(conflict.issue().name());
            } catch (IllegalArgumentException invalid) {
                return screenError("INVALID_HUD_NAME");
            }
        });
    }

    private static CallToolResult screenError(String code) {
        String reason = switch (code) {
            case "OUTCOME_UNKNOWN", "INCOMPLETE_PAIR", "VERIFICATION_UNCERTAIN" ->
                    "Do not retry. Read inspect_hud view=catalog and check both files, even if the screen is absent.";
            case "INVALID_IMPORT_DIRECTORY" -> "Check the configured Studio import directory.";
            case "NAME_TAKEN" -> "The HUD name is already in use.";
            default -> "Check the project, permissions and HUD target before requesting a new preview.";
        };
        return CallToolResult.builder().isError(true).addTextContent(code + ". " + reason)
                .structuredContent(Map.of("code", code, "reason", reason)).build();
    }

    private Map<String, Object> createHudScreen(String id, ImageImportSource input, HudSchema.ScreenIntent intent,
                                                StudioQueue.Request slot) {
        var accessCheck = hudAccess(id, "create_hud_screen", slot::check);
        var request = slot.studio(() -> {
            accessCheck.run();
            return session(id).beginHudCreation(intent.value(), intent.confirmation());
        });
        boolean preview = request.expected() == null;
        var data = new LinkedHashMap<String, Object>();
        data.put("name", request.name());
        data.put("previewOnly", preview);
        data.put("durable", true);
        data.put("created", !preview);
        data.put("refreshPending", false);
        data.put("root", "TABLE");
        data.put("cells", 1);
        data.put("expandX", true);
        data.put("expandY", true);
        Runnable authorize = () -> {
            try {
                input.checkProject(request.root());
            } catch (java.io.IOException | ImageImportSource.Rejected unavailable) {
                throw new Failure("INVALID_IMPORT_DIRECTORY");
            }
            slot.studio(() -> {
                accessCheck.run();
                session(id).checkHudCreation(request);
                return null;
            });
        };
        try {
            authorize.run();
            var plan = HudScreenPublication.preview(request.root(), request.name(), accessCheck);
            if (preview) {
                data.put("previewRef", slot.commit(running -> {
                    hudAccess(id, "create_hud_screen", running).run();
                    return session(id).offerHudCreation(request, plan);
                }));
                return data;
            }
            if (!plan.equals(request.expected())) {
                throw new Failure("IMPACT_MISMATCH");
            }
            HudScreenPublication.publish(plan, authorize, accessCheck);
        } catch (Failure | HudScreenPublication.Conflict failed) {
            throw failed;
        } catch (java.io.IOException | RuntimeException unavailable) {
            throw new Failure("PUBLICATION_UNAVAILABLE");
        }
        try {
            HudScreenCatalog next;
            try {
                next = HudScreenCatalog.read(request.root(), request.previous(), accessCheck);
            } catch (java.io.IOException changed) {
                next = null;
            }
            var observed = next;
            data.putAll(slot.commit(running -> {
                hudAccess(id, "create_hud_screen", running).run();
                return session(id).finishHudCreation(request, observed);
            }));
            return data;
        } catch (RuntimeException late) {
            throw new Failure("OUTCOME_UNKNOWN");
        }
    }

    private void registerSceneHud(McpServer.StreamableSyncSpecification server) {
        String name = "set_scene_hud";
        expose(server, Tool.builder(name, HudSchema.sceneInput())
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(true)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Set or replace the active scene's default HUD with action=set and a screenRef from "
                        + "inspect_hud view=catalog. Use action=remove without a target to detach even a missing HUD. "
                        + "Use sceneRef and expectedRevision from get_scene. Preview by default. Confirm the same intent "
                        + "within two minutes using previewOnly=false and the one-use previewRef. An open author "
                        + "publication takes precedence over disk. Presentation refresh is asynchronous. No save, tab "
                        + "switch or visibility change. Use undo with the returned scene token. After an uncertain result "
                        + "read get_scene and the contextual HUD catalog. Never retry automatically.")
                .outputSchema(HudSchema.sceneOutput()).build(), (exchange, request) -> {
            String id = exchange.sessionId();
            try {
                var intent = HudSchema.sceneIntent(request.arguments() == null ? Map.of() : request.arguments());
                var result = queue.publication(id, slot -> {
                    var input = slot.studio(() -> session(id).beginSceneHud(intent.sceneRef(), intent.revision(),
                            intent.screenRef(), intent.preview(), intent.previewRef(), hudAccess(id, name, slot::check)));
                    try {
                        var proof = input.source() == null ? null : input.source().verify(slot::check);
                        return slot.commit(running -> session(id).finishSceneHud(input, proof, hudAccess(id, name, running)));
                    } catch (Failure failed) {
                        throw failed;
                    } catch (java.io.IOException | RuntimeException invalid) {
                        throw new Failure("INVALID_HUD_SOURCE");
                    }
                });
                return CallToolResult.builder().structuredContent(result).build();
            } catch (Failure failed) {
                String code = failed.getMessage();
                String reason = switch (code) {
                    case "INVALID_HUD_SOURCE" -> "Check the descriptor and the current open or saved document.";
                    case "OUTCOME_UNKNOWN" -> "Do not retry. Read get_scene and inspect_hud view=catalog with that scene.";
                    default -> "Check the active scene and permissions, then rediscover the HUD and preview again.";
                };
                return CallToolResult.builder().isError(true).addTextContent(code + ". " + reason)
                        .structuredContent(Map.of("code", code, "reason", reason)).build();
            } catch (IllegalArgumentException invalid) {
                return error(new Failure("INVALID_HUD_QUERY"));
            }
        });
    }

    void releaseProject() {
        models.release();
        sessions.clear();
    }

    private CallToolResult readHudCatalog(String id, StudioAutomation.CatalogQuery query) {
        return queue.publication(id, slot -> {
            var input = slot.studio(() -> session(id).beginCatalog(query));
            try {
                var catalog = HudScreenCatalog.read(input.root(), input.previous(), slot::check);
                return hudResponse(slot, slot.studio(() -> session(id).finishCatalog(query, input, catalog)));
            } catch (java.io.IOException unavailable) {
                throw new Failure("HUD_CATALOG_UNAVAILABLE");
            }
        });
    }

    private static CallToolResult hudResponse(StudioQueue.Request slot, Map<String, Object> result) {
        slot.check();
        var json = GAME_OBJECT_JSON.valueToTree(result);
        checkHudSize(json);
        if (GAME_OBJECT_JSON.writeValueAsBytes(json).length > 512 * 1024) {
            throw new Failure("DATA_LIMIT");
        }
        slot.check();
        return CallToolResult.builder().structuredContent(result).build();
    }

    private void registerHud(McpServer.StreamableSyncSpecification server) {
        expose(server, Tool.builder("inspect_hud", HudSchema.input()).annotations(READ)
                .description("Read the active HUD author document including unsaved edits, even in Test. Start with {}. "
                        + "Use view=catalog from any project tab for descriptor names and opaque screenRef values, "
                        + "not validation or activation handles. Pass sceneRef and expectedRevision together from "
                        + "get_scene to include its association even outside the page. locallyVisible is a preference, "
                        + "not evidence of a rendered image. Continue with nextOffset and the same limit or restart "
                        + "at zero after changes. Other views require hudRef and expectedRevision. hierarchy lists Items "
                        + "in preorder, optionally under nodeRef. node requires nodeRef, cell requires cellRef. "
                        + "parentRef identifies the owning widget or table. cellRef links its explicit slot. "
                        + "Depth, ranks, rows, columns and indices start at zero. Sizes, padding and offsets are "
                        + "logical HUD units, pivots are fractions. Null constraints mean natural size. "
                        + "resources requires kind image, font, skin or style. Only style also requires nodeRef. "
                        + "Match resourceRef to fontRef or skinRef. hierarchy and resources default to 50 rows, "
                        + "limit 1..100. Use nextOffset with unchanged filters. Rediscover after edits or tab switches.")
                .outputSchema(HudSchema.output()).build(), (exchange, request) -> {
            String id = exchange.sessionId();
            try {
                var args = request.arguments() == null ? Map.<String, Object>of() : request.arguments();
                if ("catalog".equals(args.get("view"))) {
                    var catalog = HudSchema.catalog(args);
                    var scene = catalog.sceneRef() == null ? null : new Read(catalog.sceneRef(), catalog.revision());
                    return readHudCatalog(id, new StudioAutomation.CatalogQuery(scene,
                            new Page(catalog.offset(), catalog.limit())));
                }
                var query = HudSchema.parse(args);
                return queue.publication(id, slot -> {
                    HudReads.Images images = null;
                    if ("image".equals(query.kind())) {
                        var input = slot.studio(() -> session(id).hud().images(query));
                        var available = input.candidates().stream().filter(candidate -> {
                            slot.check();
                            return candidate.available();
                        }).sorted(java.util.Comparator.comparing(value -> value.option().label())).toList();
                        images = new HudReads.Images(input.generation(), available);
                    }
                    var options = images;
                    var result = slot.studio(() -> session(id).hud().read(query, options));
                    return hudResponse(slot, result);
                });
            } catch (Failure failure) {
                String code = failure.getMessage();
                return hudError("OUTCOME_UNKNOWN".equals(code) ? "HUD_READ_FAILED" : code);
            } catch (IllegalArgumentException invalid) {
                return hudError("INVALID_HUD_QUERY");
            } catch (RuntimeException failed) {
                return hudError("HUD_READ_FAILED");
            }
        });
    }

    private static void checkHudSize(tools.jackson.databind.JsonNode value) {
        if (value.isString() && value.asString().length() > 4096 || value.isArray() && value.size() > 100) {
            throw new Failure("DATA_LIMIT");
        }
        for (var child : value) {
            checkHudSize(child);
        }
    }

    private static CallToolResult hudError(String code) {
        String reason = switch (code) {
            case "NO_PROJECT" -> "Open a Studio project first.";
            case "HUD_CATALOG_UNAVAILABLE" -> "Check the project HUD directory and restart at offset zero.";
            case "NO_ACTIVE_SCENE", "STALE_REVISION" -> "Read get_scene again before requesting the association.";
            case "NO_ACTIVE_HUD" -> "Open and activate a HUD tab in Studio, then call inspect_hud with {}.";
            case "BUSY" -> "Wait for Studio to finish switching documents and retry.";
            case "INCOMPATIBLE_HUD_SKIN" -> "The skin cannot satisfy all widget, dialog or tooltip resources. "
                    + "Check styles and fonts, including hidden widgets, before requesting a new preview.";
            case "INVALID_HUD_EDIT" -> "Check the target, properties and final values. Start a new preview.";
            case "INVALID_PREVIEW" -> "Inspect the active HUD again and request a new preview.";
            case "UNDO_CONFLICT" -> "The last HUD update cannot be verified. Inspect the active HUD.";
            case "OUTCOME_UNKNOWN" -> "Do not retry. Read inspect_hud screen, hierarchy and target, then capture_hud.";
            case "INVALID_HUD_QUERY" -> "Check the fields for this view and use references from inspect_hud.";
            case "RESTART_PAGINATION" -> "Restart at offset zero with the current options and the same limit.";
            case "DATA_LIMIT" -> "Reduce the page size or inspect oversized widget values in Studio.";
            case "HUD_RESOURCES_UNAVAILABLE" -> "Check the HUD resources in Studio before listing options again.";
            default -> "Call inspect_hud with {} again and rediscover the current references.";
        };
        return CallToolResult.builder().isError(true).addTextContent(code + ". " + reason)
                .structuredContent(Map.of("code", code, "reason", reason)).build();
    }

    private void registerGameObjects(McpServer.StreamableSyncSpecification server, Map<String, ?> pagination) {
        var views = Map.of("type", "string", "enum", List.of("hierarchy", "catalog", "asset"));
        var input = object(merge(pagination, Map.of("sceneRef", REF, "expectedRevision", INTEGER, "view", views,
                "entityRef", REF, "assetRef", REF)), "expectedRevision", "offset", "limit", "entityRef", "assetRef");
        var pose = object(Map.of("x", NUMBER, "y", NUMBER, "originX", NUMBER, "originY", NUMBER,
                "scaleX", NUMBER, "scaleY", NUMBER, "rotationRad", NUMBER));
        var name = Map.of("type", "string", "maxLength", 256);
        var common = new LinkedHashMap<String, Object>();
        fields(common, STRING, "kind visual");
        fields(common, BOOL, "composition member visible");
        fields(common, INTEGER, "depth rank childCount");
        common.put("name", name);
        common.put("zIndex", Map.of("type", "integer"));
        common.put("local", pose);
        var scene = new LinkedHashMap<>(common);
        fields(scene, REF, "entityRef rootRef queryRootRef parentRef layerRef");
        fields(scene, BOOL, "layerVisible editorVisible");
        scene.put("layerIndex", INTEGER);
        scene.put("layerName", name);
        scene.put("world", pose);
        scene.put("source", Map.of("type", "string", "enum", List.of("SCENE_ONLY", "RESOLVED", "MISSING", "UNREADABLE")));
        scene.put("sourceName", name);
        var node = new LinkedHashMap<>(common);
        fields(node, REF, "key parent");
        fields(node, BOOL, "footprint representation");
        node.put("record", Map.of("const", "node"));
        node.put("body", STRING);
        node.put("objects", array(REF));
        node.put("shapes", array(STRING));
        node.put("resources", array(object(Map.of("type", STRING, "available", BOOL))));
        var joint = object(Map.of("record", Map.of("const", "joint"), "key", REF, "type", STRING, "bodyA", REF,
                "bodyB", REF, "sources", array(REF)));
        var rows = array(Map.of("oneOf", List.of(object(scene, "parentRef", "sourceName"),
                object(Map.of("assetRef", REF, "name", name)), object(node, "parent"), joint)));
        var output = object(Map.of("sceneRef", REF, "revision", INTEGER, "view", views,
                "rows", rows, "offset", INTEGER, "limit", INTEGER, "total", INTEGER, "nextOffset", INTEGER), "nextOffset");
        expose(server, Tool.builder("inspect_game_object", input).annotations(READ)
                .description("Read compositions in the active scene from get_scene. hierarchy without a target lists "
                        + "top-level compositions. With entityRef it returns that item and descendants in Items preorder, "
                        + "including hidden members. Depth starts at zero at queryRootRef. rank is zero-based among "
                        + "all siblings. rootRef is the top ancestor. parentRef is absent at the top. layer is inherited. "
                        + "local and world x/y are pivots in world units, origin is local, scale is unitless, rotationRad "
                        + "is in radians. A source is provenance only. catalog takes no target. asset requires a catalog "
                        + "assetRef and returns local nodes in preorder then internal joints. n keys, OBJECT targets and "
                        + "j joint keys (including Gear sources) are file-local only. Never pass them as entity references. "
                        + "Default 50, limit 1..100. Continue with nextOffset as offset, the same limit and expectedRevision. "
                        + "Restart at zero on RESTART_PAGINATION. Rediscover after replacement or a document switch.")
                .outputSchema(output).build(), (exchange, request) -> readGameObjects(exchange.sessionId(), request.arguments()));
    }

    private static final tools.jackson.databind.ObjectMapper GAME_OBJECT_JSON = new tools.jackson.databind.ObjectMapper();

    private static Map<String, Object> creationOutput(Map<String, String> action, Map<String, Object> impact) {
        var fields = object(Map.of("sceneRef", REF, "action", action, "revision", INTEGER, "impact", impact,
                "previewOnly", BOOL, "changed", Map.of("const", true), "previewRef", REF, "undoToken", REF,
                "entityRef", REF), "previewRef", "undoToken", "entityRef");
        return merge(fields, Map.of("if", Map.of("properties", Map.of("previewOnly", Map.of("const", true))),
                "then", Map.of("required", List.of("previewRef"), "not", Map.of("anyOf", List.of(
                        Map.of("required", List.of("undoToken")), Map.of("required", List.of("entityRef"))))),
                "else", Map.of("required", List.of("undoToken", "entityRef"),
                        "not", Map.of("required", List.of("previewRef")))));
    }

    private void registerMoveItems(McpServer.StreamableSyncSpecification server) {
        var action = Map.of("type", "string", "const", "move");
        var input = merge(object(Map.of("sceneRef", REF, "expectedRevision", INTEGER, "action", action,
                "entityRefs", merge(array(REF), Map.of("minItems", 1, "uniqueItems", true)),
                "layerRef", REF, "parentRef", REF, "beforeRef", REF, "afterRef", REF,
                "previewOnly", merge(BOOL, Map.of("default", true)), "previewRef", REF),
                "layerRef", "parentRef", "beforeRef", "afterRef", "previewOnly", "previewRef"),
                Map.of("oneOf", List.of(Map.of("required", List.of("layerRef")),
                                Map.of("required", List.of("parentRef"))),
                        "not", Map.of("required", List.of("beforeRef", "afterRef")),
                        "if", Map.of("required", List.of("previewOnly"),
                                "properties", Map.of("previewOnly", Map.of("const", false))),
                        "then", Map.of("required", List.of("previewRef")),
                        "else", Map.of("not", Map.of("required", List.of("previewRef")))));
        var pose = object(Map.of("x", NUMBER, "y", NUMBER, "originX", NUMBER, "originY", NUMBER,
                "rotationRad", NUMBER, "scaleX", NUMBER, "scaleY", NUMBER));
        var z = Map.of("type", "integer");
        var destination = object(Map.of("layerRoot", BOOL, "layerRef", REF, "parentRef", REF,
                "rank", INTEGER, "z", z, "localPose", pose), "parentRef");
        var root = object(Map.of("entityRef", REF, "before", destination, "after", destination, "worldPose", pose));
        var sibling = object(Map.of("entityRef", REF, "beforeZ", z, "afterZ", z));
        var owner = object(Map.of("entityRef", REF, "beforeRef", REF, "afterRef", REF), "beforeRef", "afterRef");
        var impact = object(Map.of("roots", array(root), "coveredDescendants", array(REF), "promotions", array(REF),
                "renumbered", array(sibling), "spatialOwners", array(owner), "initialized", array(REF),
                "groundToSprite", array(REF), "modified", array(REF), "dependencies", array(REF), "layers", array(REF)));
        var output = object(Map.of("sceneRef", REF, "action", action, "revision", INTEGER, "impact", impact,
                "previewOnly", BOOL, "changed", BOOL, "previewRef", REF, "undoToken", REF), "previewRef", "undoToken");
        var emptyAction = Map.of("type", "string", "const", "create_empty");
        var name = Map.of("type", "string", "minLength", 1, "pattern", "\\S");
        var preview = merge(BOOL, Map.of("default", true));
        var empty = object(Map.of("sceneRef", REF, "expectedRevision", INTEGER, "action", emptyAction,
                "layerRef", REF, "parentRef", REF, "x", NUMBER, "y", NUMBER, "name", name,
                "previewOnly", preview, "previewRef", REF), "name", "layerRef", "parentRef", "x", "y",
                "previewOnly", "previewRef");
        var confirmation = Map.of("if", input.get("if"), "then", input.get("then"), "else", input.get("else"));
        var emptyInput = merge(merge(empty, confirmation), Map.of("oneOf", List.of(
                Map.of("required", List.of("layerRef", "x", "y"), "not", Map.of("required", List.of("parentRef"))),
                Map.of("required", List.of("parentRef"), "not", Map.of("anyOf", List.of(
                        Map.of("required", List.of("layerRef")), Map.of("required", List.of("x")),
                        Map.of("required", List.of("y"))))))));
        var group = object(Map.of("layerRef", REF, "parentRef", REF, "name", name,
                "rank", INTEGER, "z", z, "localPose", pose, "worldPose", pose, "promoteParent", BOOL), "parentRef");
        var emptyImpact = object(Map.of("group", group, "renumbered", array(sibling),
                "dependencies", array(REF), "modified", array(REF)));
        var emptyOutput = creationOutput(emptyAction, emptyImpact);
        var grouping = Map.of("type", "string", "const", "group");
        var groupInput = merge(object(Map.of("sceneRef", REF, "expectedRevision", INTEGER, "action", grouping,
                "entityRefs", merge(array(REF), Map.of("minItems", 1, "uniqueItems", true)),
                "name", name, "previewOnly", preview, "previewRef", REF),
                "name", "previewOnly", "previewRef"), confirmation);
        var member = object(Map.of("entityRef", REF, "beforeZ", z, "afterZ", z, "worldPose", pose, "localPose", pose));
        var groupImpact = object(Map.of("group", group, "worldPivot", POSITION, "members", array(member),
                "covered", array(REF), "descendants", array(REF), "joints", array(REF),
                "renumbered", array(sibling), "dependencies", array(REF), "modified", array(REF)));
        var groupOutput = creationOutput(grouping, groupImpact);
        Map<String, Object> inputs = Map.of("type", "object", "oneOf", List.of(input, emptyInput, groupInput));
        Map<String, Object> outputs = Map.of("type", "object", "oneOf", List.of(output, emptyOutput, groupOutput));
        expose(server, Tool.builder("edit_game_object", inputs)
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(false)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Use group with distinct entityRefs for a contiguous span of roots on one layer. "
                        + "An ancestor covers its descendants. Optional name. No model is published. "
                        + "Use create_empty for an empty scene group with optional name (default Game Object). "
                        + "Choose layerRef with logical world x,y or parentRef alone for local origin. "
                        + "Use move for existing items in Items order with entityRefs from the scene hierarchy. "
                        + "Choose parentRef or layerRef. Optional beforeRef or afterRef names a direct sibling, "
                        + "otherwise insert at rank zero (front). Logical world poses stay fixed before parallax. "
                        + "Preview first. Review promotion, Z, Spatial owners and Ground to Sprite conversions. "
                        + "If changed, repeat identical arguments with previewOnly=false and the latest single-use "
                        + "previewRef within two minutes. Up to 100 entities including dependencies. One Undo. "
                        + "After an uncertain outcome inspect scene, hierarchy and physics. Never retry automatically.")
                .outputSchema(outputs).build(), (exchange, request) -> {
                    String id = exchange.sessionId();
                    try {
                        var result = queue.call(id, () -> session(id).moveItems(request.arguments(),
                                () -> access.live(id) && access.allows("edit_game_object")));
                        return CallToolResult.builder().structuredContent(result).build();
                    } catch (Failure failed) {
                        return error(failed);
                    }
                });
    }

    private void registerPublication(McpServer.StreamableSyncSpecification server, ImageImportSource input) {
        var name = Map.of("type", "string", "minLength", 1, "maxLength", 120,
                "pattern", "^[\\p{L}\\p{N}_-](?:[\\p{L}\\p{N}_ -]*[\\p{L}\\p{N}_-])?$");
        var common = Map.of("sceneRef", REF, "expectedRevision", INTEGER, "entityRef", REF, "name", name);
        var preview = object(merge(common, Map.of("previewOnly", merge(BOOL, Map.of("const", true, "default", true)))),
                "previewOnly");
        var confirm = object(merge(common, Map.of("previewOnly", merge(BOOL, Map.of("const", false)), "previewRef", REF)));
        var schema = Map.<String, Object>of("type", "object", "oneOf", List.of(preview, confirm));
        var fields = merge(Map.of("sceneRef", REF, "entityRef", REF, "name", name, "revision", INTEGER,
                        "persistent", BOOL, "published", BOOL, "previewOnly", BOOL, "thumbnail", STRING, "normalized", STRING),
                Map.of("entities", INTEGER, "members", INTEGER, "depth", INTEGER, "shapes", INTEGER,
                        "joints", INTEGER, "resources", INTEGER, "resourceFiles", INTEGER));
        var output = object(merge(fields, Map.of("previewRef", REF, "assetRef", REF, "refreshPending", BOOL,
                "guidance", STRING)), "previewRef", "assetRef", "refreshPending", "guidance");
        expose(server, Tool.builder("publish_game_object", schema)
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(false)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Publish an existing top-level Game Object as a new persistent project model. "
                        + "For a selection use edit_game_object group first, then discover the root. "
                        + "Use a simple new name without an extension. Preview is the default. Confirm once with "
                        + "previewOnly=false and previewRef within two minutes. This is not human approval. "
                        + "No scene changes, overwrite or Undo. After a lost reply or OUTCOME_UNKNOWN inspect "
                        + "the catalog and asset with inspect_game_object. Never retry automatically.")
                .outputSchema(output).build(), (exchange, request) -> {
                    String id = exchange.sessionId();
                    if (!importing.compareAndSet(false, true)) {
                        return error(new Failure("BUSY"));
                    }
                    try {
                        var result = queue.publication(id, slot -> new PublicationJob(slot, () -> session(id),
                                models, () -> access.live(id) && access.allows("publish_game_object"), input)
                                .run(request.arguments()));
                        return CallToolResult.builder().structuredContent(result).build();
                    } catch (Failure failure) {
                        return error(failure);
                    } finally {
                        importing.set(false);
                    }
                });
    }

    /** Runs on the SDK worker. Only the short studio() suppliers touch session or editor state. */
    private record PublicationJob(StudioQueue.Request slot, Supplier<StudioAutomation> session, GameObjectIndex models,
                               BooleanSupplier permitted, ImageImportSource input) {
        Map<String, Object> run(Map<String, Object> args) {
            try {
                var request = slot.studio(() -> session.get().beginPublication(args, models, permitted));
                var capture = request.capture();
                var source = capture.source();
                if (capture.asset() == null) {
                    capture = slot.studio(() -> session.get().captureModel(source.scene(), source.revision(),
                            source.entity(), request.capture(), permitted));
                }
                Path root = Path.of(source.project());
                input.checkProject(root);
                var encoded = GameObjectCatalog.encode(capture.asset());
                var model = encoded.model();
                var resources = slot.studio(() -> session.get().publicationResources(request, model));
                var proof = GameObjectPublication.preview(root, request.name(), encoded, resources);
                check(request);
                var result = GameObjectPublisher.impact(source.scene(), source.entity(), source.revision(),
                        request.expected() != null, encoded, proof);
                if (request.expected() == null) {
                    result.put("previewRef", slot.studio(() -> {
                        check(request);
                        return session.get().proposePublication(request, proof, model);
                    }));
                } else {
                    if (!request.expected().proof().equals(proof)) {
                        throw new Failure("IMPACT_MISMATCH");
                    }
                    publish(request, encoded, proof, result);
                }
                return result;
            } catch (Failure failure) {
                throw failure;
            } catch (GameObjectInspection.Limit exceeded) {
                throw new Failure("DATA_LIMIT");
            } catch (FileAlreadyExistsException occupied) {
                throw new Failure("ASSET_EXISTS");
            } catch (ImageImportSource.Rejected invalid) {
                throw new Failure(switch (invalid.getMessage()) {
                    case "IMPACT_MISMATCH", "OUTCOME_UNKNOWN", "INVALID_IMPORT_DIRECTORY" -> invalid.getMessage();
                    default -> "MISSING_DEPENDENCY";
                });
            } catch (IOException missing) {
                throw new Failure("MISSING_DEPENDENCY");
            } catch (RuntimeException | StackOverflowError invalid) {
                throw new Failure("INVALID_ASSET");
            }
        }

        private void check(PublicationRequest request) {
            slot.check();
            if (!permitted.getAsBoolean() || !models.current(request.capture().source().project(), request.ticket())) {
                throw new Failure("BUSY");
            }
            if (request.expected() != null && System.nanoTime() - request.expected().expires() >= 0) {
                throw new Failure("PREVIEW_REQUIRED");
            }
        }

        private void authorize(PublicationRequest request, GameObjectCatalog.Encoded encoded,
                               GameObjectPublication.Proof proof) {
            check(request);
            var source = request.capture().source();
            var current = slot.studio(() -> {
                var studio = session.get();
                if (!proof.resources().equals(studio.publicationResources(request, encoded.model()))) {
                    throw new Failure("IMPACT_MISMATCH");
                }
                return studio.captureModel(source.scene(), source.revision(), source.entity(), null, permitted);
            });
            if (!source.equals(current.source()) || current.asset() == null
                    || !Arrays.equals(encoded.bytes(), GameObjectCatalog.encode(current.asset()).bytes())) {
                throw new Failure("IMPACT_MISMATCH");
            }
        }

        private void publish(PublicationRequest request, GameObjectCatalog.Encoded encoded,
                             GameObjectPublication.Proof proof, Map<String, Object> result) throws IOException {
            GameObjectCatalog.Entry entry;
            // Reject stale metadata before staging. The last Studio turn must validate the
            // complete graph, followed by the worker's content checks and final permission check.
            var current = slot.studio(() -> session.get().publicationResources(request, encoded.model()));
            if (!proof.resources().equals(current)) {
                throw new Failure("IMPACT_MISMATCH");
            }
            check(request);
            var stage = new GameObjectPublication(proof, encoded.bytes());
            try (stage) {
                entry = stage.publish(() -> authorize(request, encoded, proof), () -> check(request));
            } catch (IOException | RuntimeException failure) {
                if (stage.committed()) {
                    rediscover(result);
                    return;
                }
                if (failure instanceof IOException && !(failure instanceof FileAlreadyExistsException)) {
                    throw new Failure("PUBLICATION_FAILED");
                }
                throw failure;
            }
            try {
                String ref = slot.studio(() -> session.get().publishedModel(request.capture().source(), entry));
                result.put("assetRef", ref);
                result.put("refreshPending", false);
            } catch (RuntimeException late) {
                rediscover(result);
            }
        }

        private static void rediscover(Map<String, Object> result) {
            result.put("refreshPending", true);
            result.put("guidance", "Published. Rediscover the model with inspect_game_object catalog. Do not retry.");
        }
    }

    private void registerDrop(McpServer.StreamableSyncSpecification server) {
        var input = merge(object(Map.of("sceneRef", REF, "expectedRevision", INTEGER, "assetRef", REF,
                "layerRef", REF, "parentRef", REF, "x", NUMBER, "y", NUMBER,
                "previewOnly", merge(BOOL, Map.of("default", true)), "previewRef", REF),
                "previewOnly", "previewRef", "layerRef", "parentRef"), Map.of("oneOf", List.of(
                        Map.of("required", List.of("layerRef")), Map.of("required", List.of("parentRef")))));
        var pose = object(Map.of("x", NUMBER, "y", NUMBER, "originX", NUMBER, "originY", NUMBER,
                "rotationRad", NUMBER, "scaleX", NUMBER, "scaleY", NUMBER));
        var dependency = object(Map.of("name", STRING, "type", STRING, "frames", INTEGER));
        var impact = object(merge(Map.of("entities", INTEGER, "bodies", INTEGER, "shapes", INTEGER, "joints", INTEGER,
                "lights", INTEGER, "legacySwitch", BOOL, "footprints", array(REF), "representations", array(REF),
                "resources", array(dependency)), Map.of("initialized", array(REF), "groundToSprite", array(REF),
                "inherited", BOOL)), "initialized", "groundToSprite", "inherited");
        var output = object(merge(Map.of("sceneRef", REF, "assetRef", REF, "layerRef", REF, "pose", pose,
                        "impact", impact, "previewOnly", BOOL, "changed", BOOL, "revision", INTEGER),
                Map.of("entityRef", REF, "previewRef", REF, "undoToken", REF, "publicationPending", BOOL,
                        "parentRef", REF, "localPose", pose)),
                "entityRef", "previewRef", "undoToken", "publicationPending", "parentRef", "localPose");
        expose(server, Tool.builder("instantiate_game_object", input)
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(false)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Place a model from inspect_game_object catalog on layerRef or under an existing "
                        + "composition via parentRef. Supply exactly one destination. Logical world x,y are "
                        + "the native root transform position before parallax. Preview first. Review resources, "
                        + "Spatial keys and Legacy lighting switch. Repeat identical inputs with previewOnly=false "
                        + "and the single-use previewRef within two minutes. Up to 100 nodes, shapes, joints and "
                        + "resources each. One Undo removes the entire instance. Never retry an uncertain edit.")
                .outputSchema(output).build(), (exchange, request) -> drop(exchange.sessionId(), request.arguments()));
    }

    private CallToolResult drop(String id, Map<String, Object> args) {
        try {
            var destination = new StudioAutomation.Destination((String) args.get("layerRef"), (String) args.get("parentRef"),
                    ((Number) args.get("x")).floatValue(), ((Number) args.get("y")).floatValue());
            var request = (StudioAutomation.DropRequest) queue.call(id, () -> session(id).beginDrop(
                    read(args), (String) args.get("assetRef"), destination, (String) args.get("previewRef"),
                    !Boolean.FALSE.equals(args.get("previewOnly")), models));
            var query = request.query();
            var root = java.nio.file.Path.of(query.project());
            var decoded = new GameObjectCatalog(root).load(query.asset());
            var resources = (ModelResources) queue.call(id, () -> session(id).dropResources(request, decoded.model()));
            var proof = resources.check(root, true);
            var result = queue.call(id, () -> session(id).finishDrop(request, decoded, resources, proof,
                    () -> access.live(id) && access.allows("instantiate_game_object")
                            && models.current(query.project(), request.ticket())));
            return CallToolResult.builder().structuredContent(result).build();
        } catch (Failure failure) {
            return error(failure);
        } catch (GameObjectInspection.Limit exceeded) {
            return error(new Failure("DATA_LIMIT"));
        } catch (java.io.IOException | java.io.UncheckedIOException | java.nio.file.DirectoryIteratorException changed) {
            return error(new Failure("INVALID_REFERENCE"));
        } catch (IllegalArgumentException | ImageImportSource.Rejected invalid) {
            return error(new Failure("INVALID_ASSET"));
        }
    }

    private record ModelRead(GameObjectReads.Request query, long ticket) {
        GameObjectReads.FilesRead load(GameObjectIndex index) throws java.io.IOException {
            return query.view().equals("catalog")
                    ? new GameObjectReads.FilesRead(index.read(ticket), null, Map.of()) : query.load();
        }
    }

    private CallToolResult readGameObjects(String id, Map<String, Object> args) {
        try {
            var request = (ModelRead) queue.call(id, () -> {
                var query = session(id).beginGameObjectRead(read(args), (String) args.get("view"),
                        (String) args.get("entityRef"), (String) args.get("assetRef"), page(args));
                return new ModelRead(query, models.bind(query.project()));
            });
            var query = request.query();
            var files = request.load(models);
            Map<Integer, GameObjectModel.Resource> resources = files.model() == null ? Map.of()
                    : readResources(id, query, files.model());
            var available = query.availability(resources);
            Object result = queue.call(id, () -> session(id).finishGameObjectRead(query, files, resources, available));
            // A file can be replaced while the final Studio callback waits for a frame.
            if (!files.equals(request.load(models)) || !available.equals(query.availability(resources))) {
                throw new Failure("RESTART_PAGINATION");
            }
            if (GAME_OBJECT_JSON.writeValueAsBytes(result).length > 512 * 1024) {
                throw new Failure("DATA_LIMIT");
            }
            return CallToolResult.builder().structuredContent(result).build();
        } catch (Failure failure) {
            return error(failure);
        } catch (GameObjectInspection.Limit exceeded) {
            return error(new Failure("DATA_LIMIT"));
        } catch (IllegalArgumentException invalid) {
            return error(new Failure("INVALID_ASSET"));
        } catch (java.io.IOException | java.io.UncheckedIOException | java.nio.file.DirectoryIteratorException changed) {
            return error(new Failure("asset".equals(args.get("view")) ? "INVALID_REFERENCE" : "RESTART_PAGINATION"));
        }
    }

    @SuppressWarnings("unchecked")
    private Map<Integer, GameObjectModel.Resource> readResources(String id, GameObjectReads.Request query, GameObjectModel model) {
        return (Map<Integer, GameObjectModel.Resource>) queue.call(id, () -> session(id).gameObjectResources(query, model));
    }

    private void registerInspection(McpServer.StreamableSyncSpecification server, Map<String, ?> pagination,
                                    Map<String, Object> layer) {
        var read = Map.of("sceneRef", REF, "expectedRevision", INTEGER);
        var paged = merge(read, pagination);
        registerTiledInspection(server, paged);
        registerPhysicsInspection(server, paged);
        var input = object(paged, "expectedRevision", "offset", "limit");
        var base = Map.of("sceneRef", REF, "revision", INTEGER);
        var page = merge(base, Map.of("offset", INTEGER, "limit", INTEGER, "total", INTEGER, "nextOffset", INTEGER));
        var row = object(Map.of("name", STRING, "layerRef", REF, "index", INTEGER, "visible", BOOL,
                "locked", BOOL, "active", BOOL, "spatialEnabled", BOOL, "entityCount", INTEGER, "tiledMapCount", INTEGER,
                "properties", layerProperties(false)), "properties");
        var list = object(merge(paged, Map.of("includeProperties", BOOL)), "expectedRevision", "offset", "limit",
                "includeProperties");
        register(server, Tool.builder("list_layers", list).annotations(READ)
                .description("List scene layers top to bottom with object and Tiled map counts. "
                        + "includeProperties adds exact values or fails with DATA_LIMIT above 256 name or 2048 description "
                        + "characters. Refresh after changing the active layer.")
                .outputSchema(object(merge(page, Map.of("layers", array(row))), "nextOffset")).build(),
                (studio, args) -> studio.layers(read(args), page(args), Boolean.TRUE.equals(args.get("includeProperties"))));
        var filters = Map.of("kind", REF, "layerRef", REF, "nameContains", Map.of("type", "string", "maxLength", 256));
        var entities = merge(page, Map.of("entities", array(entitySchema(false))));
        register(server, Tool.builder("list_entities", object(merge(paged, filters),
                        "expectedRevision", "offset", "limit", "kind", "layerRef", "nameContains")).annotations(READ)
                .description("Filter scene objects by effective layer, exact kind and name substring (case insensitive). "
                        + "World pivots are in scene units. Editor visibility does not imply being on screen.")
                .outputSchema(object(entities, "nextOffset")).build(), (studio, args) -> studio.entities(read(args),
                        new Filter((String) args.get("layerRef"), (String) args.get("kind"),
                                (String) args.get("nameContains")), page(args)));
        register(server, Tool.builder("get_entity", object(merge(read, Map.of("entityRef", REF)), "expectedRevision"))
                .annotations(READ).description("Inspect one object. Local pivot, origin, scale and rotation in radians "
                        + "are authored values. Add displayOffset to worldPosition before projection.")
                .outputSchema(object(merge(base, Map.of("entity", entitySchema(true))))).build(),
                (studio, args) -> studio.entity(read(args), (String) args.get("entityRef")));
        var signed = Map.of("type", "integer");
        var cells = object(Map.of("count", INTEGER, "minX", signed, "minY", signed, "maxX", signed, "maxY", signed));
        var selection = merge(entities, Map.of("activeLayer", layer, "primaryRef", REF, "editingMode", STRING,
                "entityEditMode", STRING, "tiledTargetRef", REF, "cells", cells, "cellMapRef", REF, "blockCount", INTEGER));
        var selectionSchema = object(merge(selection, Map.of("bodyRef", REF, "jointRef", REF, "shapeSelected", BOOL,
                "jointSelected", BOOL, "blockMapRef", REF)), "nextOffset", "activeLayer", "primaryRef",
                "tiledTargetRef", "cells", "cellMapRef", "blockMapRef", "bodyRef", "jointRef");
        register(server, Tool.builder("get_selection", input).annotations(READ)
                .description("Inspect selection, active layer and edit mode. Total counts entities only. "
                        + "Spatial cells, blocks and physics selections are reported separately.")
                .outputSchema(selectionSchema).build(), (studio, args) -> studio.selection(read(args), page(args)));
        register(server, Tool.builder("select_entities", object(merge(read,
                        Map.of("entityRefs", merge(array(REF), Map.of("uniqueItems", true))))))
                .description("Replace the selection with up to 100 distinct scene objects. First is primary. "
                        + "An empty list clears it. No content or history change.")
                .outputSchema(selectionSchema).build(), (studio, args) -> studio.select((String) args.get("sceneRef"),
                        revision(args), (List<?>) args.get("entityRefs")));
        registerProperties(server, merge(read, Map.of("entityRef", REF)), merge(base, Map.of("entityRef", REF)));
        var dimensions = Map.of("maxWidth", dimension(1280), "maxHeight", dimension(720));
        var rect = object(Map.of("x", INTEGER, "y", INTEGER, "width", INTEGER, "height", INTEGER));
        var matrix = object(Map.of("a", NUMBER, "b", NUMBER, "c", NUMBER, "d", NUMBER, "e", NUMBER, "f", NUMBER));
        var camera = object(Map.of("x", NUMBER, "y", NUMBER, "zoom", NUMBER));
        var frame = merge(base, Map.of("frameId", INTEGER, "viewport", rect, "camera", camera, "worldToPng", matrix,
                "sourceWidth", INTEGER, "sourceHeight", INTEGER, "pngWidth", INTEGER, "pngHeight", INTEGER));
        var tool = Tool.builder("capture_viewport", object(merge(read, dimensions),
                        "expectedRevision", "maxWidth", "maxHeight")).annotations(READ)
                .description("Capture the next full canvas PNG before Studio UI. Viewport in physical GL pixels "
                        + "(bottom left). Rendered world to PNG (top left, right/down): u=a*x+b*y+c, v=d*x+e*y+f. "
                        + "HUD uses a separate space. Fits 1280x720 by default, never upscales.")
                .outputSchema(object(merge(frame, Map.of("hdpiX", NUMBER, "hdpiY", NUMBER, "readMicros", INTEGER))))
                .build();
        expose(server, tool, (exchange, request) -> {
            var args = request.arguments();
            var target = read(args);
            String id = exchange.sessionId();
            try {
                return capture.capture(queue, target.sceneRef(), ((Number) args.getOrDefault("maxWidth", 1280)).intValue(),
                        ((Number) args.getOrDefault("maxHeight", 720)).intValue(), rendered -> {
                            var studio = sessions.get(id);
                            if (studio == null) {
                                throw new Failure("INVALID_REFERENCE");
                            }
                            return studio.captureRevision(target, rendered);
                        }, () -> access.live(id));
            } catch (Failure failure) {
                return error(failure);
            }
        });
        expose(server, Tool.builder("capture_hud", HudSchema.captureInput(dimensions)).annotations(READ)
                .description("Capture the active authored HUD, including unsaved edits, background, grid and layout "
                        + "debug as drawn, before editor overlays. One RGB PNG, no Test mode. Start with inspect_hud "
                        + "{} and hierarchy. Up to 100 nodeRefs and cellRefs combined, omit both for just the image. "
                        + "Fits 1280x720 by default, never upscales. Physical GL viewport starts at bottom left. "
                        + "HUD units (bottom left, right/up) to PNG (top left, right/down) use u=a*x+b*y+c, v=d*x+e*y+f. "
                        + "For nonempty boxes floor minima and ceil exclusive maxima. Recapture after scrolling or "
                        + "resizing even at the same revision. Never mix rectangles from different frames.")
                .outputSchema(HudSchema.captureOutput(rect, matrix)).build(), (exchange, request) -> {
            String id = exchange.sessionId();
            try {
                var shot = HudSchema.parseCapture(request.arguments() == null ? Map.of() : request.arguments());
                return capture.captureHud(queue, shot.query(), shot.width(), shot.height(),
                        () -> session(id).hud(), () -> access.live(id));
            } catch (Failure failed) {
                return captureError("OUTCOME_UNKNOWN".equals(failed.getMessage()) ? "HUD_READ_FAILED" : failed.getMessage());
            } catch (IllegalArgumentException invalid) {
                return captureError("INVALID_HUD_QUERY");
            } catch (RuntimeException failed) {
                return captureError("HUD_READ_FAILED");
            }
        });
    }

    private static CallToolResult captureError(String code) {
        String reason = switch (code) {
            case "BUSY" -> "Wait for the current capture or editor gesture to finish, then retry.";
            case "INVALID_HUD_QUERY" -> "Use hudRef and expectedRevision, dimensions 1..2048 and up to 100 distinct targets.";
            case "INVALID_REFERENCE" -> "Use the same client and rediscover the active HUD, nodes and cells via inspect_hud.";
            case "STALE_REVISION" -> "Read the current HUD revision and hierarchy again before capturing.";
            case "HUD_TEST_MODE" -> "Leave interactive Test in Studio before capturing the authored HUD.";
            case "HUD_RESOURCES_UNAVAILABLE" -> "Check resources and wait for a stable READY preview, then retry.";
            case "HUD_MASK_UNAVAILABLE" -> "Check native password masking and font support before retrying.";
            case "VIEWPORT_UNAVAILABLE" -> "Restore a visible, stable HUD preview in Studio and retry.";
            case "CAPTURE_TIMEOUT" -> "Wait for Studio to render normally and request a new frame.";
            case "CAPTURE_TOO_LARGE" -> "Reduce the HUD surface or the requested PNG dimensions and retry.";
            case "DATA_LIMIT" -> "Request fewer targets.";
            default -> null;
        };
        if (reason == null) {
            return hudError(code);
        }
        return CallToolResult.builder().isError(true).addTextContent(code + ". " + reason)
                .structuredContent(Map.of("code", code, "reason", reason)).build();
    }

    private void registerViewport(McpServer.StreamableSyncSpecification server) {
        var bounds = merge(object(Map.of("minX", NUMBER, "minY", NUMBER, "maxX", NUMBER, "maxY", NUMBER)),
                Map.of("description", "World edges in scene units, +x right and +y up."));
        var area = object(Map.of("x", INTEGER, "y", INTEGER, "width", INTEGER, "height", INTEGER, "world", bounds));
        var x = merge(NUMBER, Map.of("description", "Full canvas center in world units, positive right."));
        var y = merge(NUMBER, Map.of("description", "Full canvas center in world units, positive up."));
        var zoom = Map.of("type", "number", "minimum", CanvasView.MIN_ZOOM, "maximum", CanvasView.MAX_ZOOM,
                "description", "Raw camera zoom. Magnification = 1 / zoom. Omit on write to keep current zoom.");
        var state = object(Map.of("sceneRef", REF, "revision", INTEGER,
                "viewId", merge(REF, Map.of("description", "Opaque current view identity, independent of content revision and frames.")),
                "x", x, "y", y, "zoom", zoom, "minZoom", NUMBER, "maxZoom", NUMBER,
                "canvas", merge(area, Map.of("description", "Full capture canvas including parts under panels.")),
                "clearArea", merge(nullable(area), Map.of("description",
                        "Central intersection excluding docks and visible rulers. Null if empty. Floating windows may overlap."))),
                "clearArea");
        register(server, Tool.builder("get_viewport", object(Map.of("sceneRef", REF))).annotations(READ)
                .description("Read the current editor view without rendering. Rectangles use logical window pixels "
                        + "from bottom left, right/up. capture_viewport uses framebuffer pixels and a top-left PNG. "
                        + "VIEWPORT_UNAVAILABLE if geometry is unavailable.")
                .outputSchema(state).build(), (studio, args) -> studio.viewport((String) args.get("sceneRef")));
        var expectedView = merge(REF, Map.of("description", "Required viewId from your last observation or move."));
        var effects = ToolAnnotations.builder().readOnlyHint(false).destructiveHint(false)
                .idempotentHint(false).openWorldHint(false).build();
        var change = Map.of("before", state, "after", state, "changed", BOOL);
        register(server, Tool.builder("set_viewport", object(Map.of("sceneRef", REF, "x", x, "y", y, "zoom", zoom,
                        "expectedView", expectedView), "zoom"))
                .annotations(effects)
                .description("Set the absolute editor view. No scene edit or Undo. Returns current state before and after, "
                        + "not a rendered frame. Explicitly capture_viewport and verify camera, geometry and viewId. "
                        + "Restore before coordinates and zoom only with your last move's after.viewId. "
                        + "STALE_VIEW means stop. After a lost reply or OUTCOME_UNKNOWN inspect without retrying.")
                .outputSchema(object(change)).build(),
                (studio, args) -> studio.setViewport((String) args.get("sceneRef"), (String) args.get("expectedView"),
                        ((Number) args.get("x")).doubleValue(), ((Number) args.get("y")).doubleValue(),
                        args.get("zoom") instanceof Number value ? value.doubleValue() : null));

        var targets = merge(array(REF), Map.of("minItems", 1, "uniqueItems", true,
                "description", "Explicit targets. For a selection, read get_selection and verify completeness first."));
        var padding = Map.of("type", "integer", "minimum", 0, "maximum", Integer.MAX_VALUE, "default", 32,
                "description", "Minimum logical pixels on each side inside clearArea, excluding docks and rulers.");
        var input = object(Map.of("sceneRef", REF, "expectedRevision", INTEGER, "expectedView", expectedView,
                "entityRefs", targets, "paddingPx", padding), "paddingPx");
        var output = object(merge(change, Map.of("bounds", bounds, "paddingPx", padding,
                "targetCount", Map.of("type", "integer", "minimum", 1, "maximum", 100),
                "emitterPointRefs", merge(array(REF), Map.of("description", "Emitters included by world point only.")))));
        register(server, Tool.builder("frame_entities", input).annotations(effects)
                .description("Fit visible sprites, current animation poses, composed Game Objects and emitter points "
                        + "in the clear editor area. Off-screen and locked targets are allowed. Magnification = 1 / zoom "
                        + "(raw 0.1 to 20). A point keeps zoom. No selection, scene or Undo change. Returns an applied pose. "
                        + "Explicitly capture_viewport and verify scene, revision, camera, geometry and viewId. "
                        + "Restore before coordinates and zoom only via set_viewport with after.viewId. "
                        + "Stop on STALE_VIEW. Inspect after OUTCOME_UNKNOWN without retrying. "
                        + "BOUNDS_UNAVAILABLE may require a normal frame. Hidden, unsupported or impossible targets fail together.")
                .outputSchema(output).build(), (studio, args) -> studio.frameEntities((String) args.get("sceneRef"),
                        revision(args), (String) args.get("expectedView"), (List<?>) args.get("entityRefs"),
                        (Number) args.get("paddingPx")));
    }

    private void registerProperties(McpServer.StreamableSyncSpecification server, Map<String, Object> input,
                                    Map<String, Object> output) {
        var fields = new LinkedHashMap<String, Object>();
        for (var key : SceneProperties.ALLOWED) {
            fields.put(key.id(), Map.of("type", SceneProperties.type(key)));
        }
        var values = merge(object(fields, fields.keySet().toArray(String[]::new)), Map.of("minProperties", 1));
        var choice = object(Map.of("value", STRING, "label", STRING, "example", BOOL));
        var descriptor = object(merge(Map.of("key", Map.of("type", "string", "enum", List.copyOf(fields.keySet())),
                "type", Map.of("type", "string", "enum", List.of("number", "string", "boolean")),
                "value", Map.of("anyOf", List.of(STRING, NUMBER, BOOL)), "unit", STRING, "constraint", STRING,
                "editable", BOOL, "reason", STRING, "group", STRING, "domain", STRING),
                Map.of("choices", array(choice))), "reason", "group", "domain", "choices");
        var spatial = object(Map.of("ownerRef", REF, "inherited", BOOL, "binding", REF, "clip", STRING,
                "provenance", Map.of("type", "string", "enum", List.of("exact", "reference", "unavailable"))),
                "ownerRef", "clip");
        register(server, Tool.builder("get_editable_properties", object(input, "expectedRevision")).annotations(READ)
                .description("Read applicable Inspector properties without selecting the object. Only editable keys "
                        + "with the same group may be written together. Visibility is the object's own flag. "
                        + "Use choices[].value for assets, clips, blend modes and shaders. Light colors use #RRGGBB, "
                        + "material tint uses #RRGGBBAA. Check domain for numeric ranges and renderer limits. "
                        + "Spatial values use Inspector pixels. Read ownerRef separately to edit an inherited footprint. "
                        + "A reference visual uses the fallback clip until the first real edit.")
                .outputSchema(object(merge(output, Map.of("properties", array(descriptor), "spatial", spatial)),
                        "spatial")).build(),
                (studio, args) -> studio.editableProperties(read(args), (String) args.get("entityRef")));
        register(server, Tool.builder("set_properties", object(merge(input,
                        Map.of("properties", values, "expectedSpatial", REF)), "expectedSpatial"))
                .description("Edit one existing object in Inspector units. Use typed keys from get_editable_properties "
                        + "in one group. Spatial edits require expectedSpatial from this entity's spatial.binding. "
                        + "Read again after a clip or owner change. Pivots are projected from the footprint owner's origin. "
                        + "One change yields one undo token. Never retry an uncertain edit.")
                .outputSchema(object(merge(output, Map.of("before", values, "after", values, "changed", BOOL,
                        "undoToken", REF)), "undoToken")).build(),
                (studio, args) -> studio.setProperties((String) args.get("sceneRef"), (String) args.get("entityRef"),
                        revision(args), (Map<?, ?>) args.get("properties"), (String) args.get("expectedSpatial")));
    }

    private static Map<String, Object> dimension(int value) {
        return Map.of("type", "integer", "minimum", 1, "maximum", 2048, "default", value);
    }

    private static Map<String, Object> entitySchema(boolean detail) {
        var optional = new LinkedHashMap<String, Object>();
        optional.put("layerRef", REF);
        optional.put("parentRef", REF);
        optional.put("layerIndex", INTEGER);
        optional.put("zIndex", Map.of("type", "integer"));
        optional.put("visible", BOOL);
        optional.put("layerVisible", BOOL);
        optional.put("localPosition", POSITION);
        optional.put("worldPosition", POSITION);
        if (detail) {
            optional.put("assetRef", REF);
            fields(optional, STRING, "assetType assetName projection tiledLayerKind clip");
            fields(optional, POSITION, "origin scale displayOffset");
            fields(optional, BOOL, "spatialEnabled autoStart loop paused enabled playing");
            fields(optional, INTEGER, "widthCells heightCells tileWidth tileHeight jointType");
            fields(optional, NUMBER, "width height rotationRad fps intensity radius coneAngleDeg rotationDeg");
        }
        return object(merge(optional, Map.of("entityRef", REF, "name", STRING, "kind", STRING, "editorVisible", BOOL)),
                optional.keySet().toArray(String[]::new));
    }

    private static void fields(Map<String, Object> fields, Map<String, Object> schema, String names) {
        for (String name : names.split(" ")) {
            fields.put(name, schema);
        }
    }

    private static Map<String, Object> merge(Map<String, ?> first, Map<String, ?> second) {
        var result = new LinkedHashMap<String, Object>(first);
        result.putAll(second);
        return result;
    }

    private static Read read(Map<String, Object> args) {
        return new Read((String) args.get("sceneRef"), args.containsKey("expectedRevision") ? revision(args) : null);
    }

    private StudioAutomation session(String id) {
        var studio = sessions.computeIfAbsent(id, key -> factory.get());
        if (sessions.size() > 16) {
            sessions.pollFirstEntry();
        }
        return studio;
    }

    private void registerParticles(McpServer.StreamableSyncSpecification server, ImageImportSource input) {
        var name = Map.of("type", "string", "minLength", 1, "maxLength", 120);
        var ms = Map.of("type", "integer", "minimum", 1, "maximum", 60000);
        var units = Map.of("type", "number", "minimum", 0, "maximum", 4096);
        var degrees = Map.of("type", "number", "minimum", -360, "maximum", 360);
        var fraction = Map.of("type", "number", "minimum", 0, "maximum", 1);
        var alpha = merge(array(object(Map.of("time", fraction, "value", fraction))),
                Map.of("minItems", 2, "maxItems", 8));
        var emitter = object(Map.ofEntries(
                Map.entry("continuous", BOOL), Map.entry("durationMs", ms),
                Map.entry("emissionPerSecond", Map.of("type", "integer", "minimum", 1, "maximum", 256)),
                Map.entry("maxParticles", Map.of("type", "integer", "minimum", 1, "maximum", 512)),
                Map.entry("lifeMs", object(Map.of("min", ms, "max", ms))),
                Map.entry("spawnWidth", units), Map.entry("spawnHeight", units),
                Map.entry("speed", object(Map.of("min", units, "max", units))),
                Map.entry("angleDeg", object(Map.of("min", degrees, "max", degrees))),
                Map.entry("size", Map.of("type", "number", "exclusiveMinimum", 0, "maximum", 4096)),
                Map.entry("tint", Map.of("type", "string", "pattern", "^#[a-fA-F0-9]{6}$", "maxLength", 7)),
                Map.entry("alpha", alpha), Map.entry("additive", BOOL)));
        var spec = Map.of("name", name, "imageRef", REF, "emitter", emitter);
        var summary = merge(spec, Map.of("assetType", Map.of("type", "string", "enum", List.of("PARTICLE")),
                "saturationLikely", BOOL));
        var preview = Tool.builder("preview_particle_asset", object(merge(spec, Map.of("sceneRef", REF))))
                .annotations(READ)
                .description("Preview one emitter using a shared project PNG IMAGE reference. No write. Centered rectangle (zero axes for a point), speed in world units/s, degrees from +X toward +Y, size in world width. Linear alpha from age 0 to 1. Emission is capped by maxParticles, not an exact count. Token expires in two minutes.")
                .outputSchema(object(merge(summary, Map.of("creationToken", REF)))).build();
        var create = Tool.builder("create_particle_asset", object(Map.of("sceneRef", REF, "creationToken", REF)))
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(false)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Create the previewed PARTICLE permanently without placing it. Ctrl+Z only undoes later placement. The token is not user consent. If the result is uncertain, check the saved registry and files. Never retry an uncertain result.")
                .outputSchema(object(merge(summary, Map.of("assetRef", REF, "created", BOOL)))).build();
        expose(server, preview, (exchange, request) ->
                importAsset(input, exchange.sessionId(), request.arguments(), false, ImportKind.PARTICLE));
        expose(server, create, (exchange, request) ->
                importAsset(input, exchange.sessionId(), request.arguments(), true, ImportKind.PARTICLE));
    }

    private static float scalar(Object value) {
        double number = ((Number) value).doubleValue();
        float result = (float) number;
        if (!Float.isFinite(result) || result == 0 && number != 0) {
            throw new ImageImportSource.Rejected("INVALID_PARTICLE");
        }
        return result;
    }

    private static ParticleImportService.Range range(Object value) {
        var bounds = (Map<?, ?>) value;
        var min = (Number) bounds.get("min");
        var max = (Number) bounds.get("max");
        if (min.doubleValue() > max.doubleValue()) {
            throw new ImageImportSource.Rejected("INVALID_PARTICLE");
        }
        return new ParticleImportService.Range(scalar(min), scalar(max));
    }

    private static ParticleImportService.Emitter emitter(Map<?, ?> params) {
        var life = (Map<?, ?>) params.get("lifeMs");
        var alpha = ((List<?>) params.get("alpha")).stream().map(entry -> {
            var point = (Map<?, ?>) entry;
            double time = ((Number) point.get("time")).doubleValue();
            float converted = scalar(time);
            if (converted == 1 && time != 1) {
                throw new ImageImportSource.Rejected("INVALID_PARTICLE");
            }
            return new ParticleImportService.Point(converted, scalar(point.get("value")));
        }).toList();
        return new ParticleImportService.Emitter((Boolean) params.get("continuous"), integer(params.get("durationMs")),
                integer(params.get("emissionPerSecond")), integer(params.get("maxParticles")),
                new ParticleImportService.Life(integer(life.get("min")), integer(life.get("max"))),
                scalar(params.get("spawnWidth")), scalar(params.get("spawnHeight")), range(params.get("speed")),
                range(params.get("angleDeg")), scalar(params.get("size")), (String) params.get("tint"),
                alpha, (Boolean) params.get("additive"));
    }

    private static Map<String, Object> particleSummary(ParticleImportService.Approval approval, String imageRef) {
        return Map.of("name", approval.name(), "assetType", "PARTICLE", "imageRef", imageRef,
                "emitter", approval.emitter(), "saturationLikely", approval.emitter().saturationLikely());
    }

    private Object particle(ImageImportSource input, String id, Map<String, Object> args, boolean publish)
            throws java.io.IOException {
        String scene = (String) args.get("sceneRef");
        if (publish) {
            var request = (StudioAutomation.ParticleRequest) queue.call(id, () ->
                    session(id).consumeParticle(scene, (String) args.get("creationToken")));
            try (var staged = ParticleImportService.stage(input, request.snapshot(), request.approval())) {
                Object ref = queue.call(id, () -> session(id).publishParticle(scene, request, staged));
                return merge(particleSummary(request.approval(), request.imageRef()), Map.of("assetRef", ref, "created", true));
            }
        }
        String name = (String) args.get("name");
        ParticleImportService.validateName(name);
        var spec = emitter((Map<?, ?>) args.get("emitter"));
        var request = (StudioAutomation.ParticleRequest) queue.call(id, () ->
                session(id).beginParticle(scene, (String) args.get("imageRef")));
        var approval = ParticleImportService.preview(input, request.snapshot(), name, request.imageId(), spec);
        Object token = queue.call(id, () -> session(id).approveParticle(scene, request, approval));
        return merge(particleSummary(approval, request.imageRef()), Map.of("creationToken", token));
    }

    private enum ImportKind { IMAGE, ANIMATION, PARTICLE }

    private void registerAnimations(McpServer.StreamableSyncSpecification server, ImageImportSource input) {
        var name = Map.of("type", "string", "minLength", 1, "maxLength", 120);
        var dimension = Map.of("type", "integer", "minimum", 1, "maximum", 2048);
        var index = Map.of("type", "integer", "minimum", 0, "maximum", 255);
        var sheet = object(Map.of("sourceFile", Map.of("type", "string", "minLength", 5, "maxLength", 124),
                "frameWidth", dimension, "frameHeight", dimension));
        var clip = object(Map.of("name", name, "start", index, "end", index, "anchorX", NUMBER, "anchorY", NUMBER,
                "flipX", BOOL), "flipX", "anchorX", "anchorY");
        var clips = merge(array(merge(clip, Map.of("dependentRequired",
                Map.of("anchorX", List.of("anchorY"), "anchorY", List.of("anchorX"))))),
                Map.of("minItems", 1, "maxItems", 64));
        var refs = merge(array(REF), Map.of("minItems", 1, "maxItems", 256));
        var request = object(Map.of("name", name, "sceneRef", REF, "sheet", sheet, "frameRefs", refs,
                        "fps", Map.of("type", "number", "minimum", 0.1), "currentClip", name, "clips", clips),
                "sheet", "frameRefs", "fps", "currentClip", "clips");
        var exclusive = merge(request, Map.of("if", Map.of("required", List.of("sheet")),
                "then", Map.of("not", Map.of("required", List.of("frameRefs"))),
                "else", Map.of("required", List.of("frameRefs"))));
        var summary = Map.of("name", name, "assetType", Map.of("type", "string", "enum", List.of("ANIMATION")),
                "frameCount", INTEGER, "frames", array(object(Map.of("width", dimension, "height", dimension))),
                "fps", NUMBER, "currentClip", name, "clips", clips, "estimatedFileWrites", INTEGER);
        var preview = Tool.builder("preview_animation_asset", exclusive).annotations(READ)
                .description("Preview a new animation without writing. Supply exactly one PNG sheet (simple input filename, exact grid, row major) or ordered IMAGE frameRefs (project PNGs, repeats allowed). Up to 256 frames, 64 clips. Inclusive zero-based ranges may run backwards. Anchors are paired source pixels from bottom left before flipX. Defaults: 12 fps, first clip or default. Token expires in two minutes.")
                .outputSchema(object(merge(summary, Map.of("creationToken", REF)))).build();
        var create = Tool.builder("create_animation_asset", object(Map.of("sceneRef", REF, "creationToken", REF)))
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(false)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Create the previewed ANIMATION permanently without placing it. Ctrl+Z only undoes later placement. The token is not user consent. If the result is uncertain, check the saved registry and files. Never retry an uncertain result.")
                .outputSchema(object(merge(summary, Map.of("assetRef", REF, "created", BOOL)))).build();
        expose(server, preview, (exchange, requestArgs) ->
                importAsset(input, exchange.sessionId(), requestArgs.arguments(), false, ImportKind.ANIMATION));
        expose(server, create, (exchange, requestArgs) ->
                importAsset(input, exchange.sessionId(), requestArgs.arguments(), true, ImportKind.ANIMATION));
    }

    private static int integer(Object value) {
        return new java.math.BigDecimal(value.toString()).intValueExact();
    }

    private static Float anchor(Object value) {
        return value == null ? null : ((Number) value).floatValue();
    }

    private static Spec spec(Map<String, Object> args, List<Integer> ids) {
        var source = (Map<?, ?>) args.get("sheet");
        var sheet = source == null ? null : new Sheet((String) source.get("sourceFile"),
                integer(source.get("frameWidth")), integer(source.get("frameHeight")));
        var entries = (List<?>) args.get("clips");
        var clips = entries == null ? null : entries.stream().map(entry -> {
            var c = (Map<?, ?>) entry;
            return new Clip((String) c.get("name"), integer(c.get("start")), integer(c.get("end")),
                    Boolean.TRUE.equals(c.get("flipX")), anchor(c.get("anchorX")), anchor(c.get("anchorY")));
        }).toList();
        return new Spec((String) args.get("name"), sheet, ids, ((Number) args.getOrDefault("fps", 12)).floatValue(),
                (String) args.get("currentClip"), clips);
    }

    static Map<String, Object> summary(AnimationImportService.Approval approval) {
        Spec spec = approval.spec();
        var clips = spec.clips().stream().map(c -> {
            var row = new LinkedHashMap<String, Object>(Map.of("name", c.name(), "start", c.start(),
                    "end", c.end(), "flipX", c.flipX()));
            if (c.anchorX() != null) {
                row.put("anchorX", c.anchorX());
                row.put("anchorY", c.anchorY());
            }
            return row;
        }).toList();
        int count = approval.frames().size();
        // Both response schemas bound the dimension list. Only the ordered preview is capped.
        var frames = approval.frames().stream().limit(DEFAULT_ARRAY_LIMIT)
                .map(f -> Map.of("width", f.width(), "height", f.height())).toList();
        return Map.of("name", spec.name(), "assetType", "ANIMATION", "frameCount", count, "frames", frames,
                "fps", spec.fps(), "currentClip", spec.currentClip(), "clips", clips, "estimatedFileWrites", count + 1);
    }

    private Object animation(ImageImportSource input, String id, Map<String, Object> args, boolean publish) throws java.io.IOException {
        String scene = (String) args.get("sceneRef");
        if (publish) {
            var request = (StudioAutomation.AnimationRequest) queue.call(id, () ->
                    session(id).consumeAnimation(scene, (String) args.get("creationToken")));
            try (var staged = AnimationImportService.stage(input, request.snapshot(), request.approval())) {
                Object ref = queue.call(id, () -> session(id).publishAnimation(scene, request, staged));
                return merge(summary(request.approval()), Map.of("assetRef", ref, "created", true));
            }
        }
        AnimationImportService.validateName((String) args.get("name"));
        var request = (StudioAutomation.AnimationRequest) queue.call(id, () ->
                session(id).beginAnimation(scene, (List<?>) args.get("frameRefs")));
        var approval = AnimationImportService.preview(input, request.snapshot(), spec(args, request.ids()));
        var token = queue.call(id, () -> session(id).approveAnimation(scene, request, approval));
        return merge(summary(approval), Map.of("creationToken", token));
    }

    private void registerImports(McpServer.StreamableSyncSpecification server, ImageImportSource input) {
        var name = Map.of("type", "string", "minLength", 1, "maxLength", 120);
        var image = Map.of("assetType", Map.of("type", "string", "enum", List.of("IMAGE")),
                "name", name, "width", INTEGER, "height", INTEGER);
        var preview = Tool.builder("preview_image_import", object(Map.of("sceneRef", REF, "sourceFile",
                        Map.of("type", "string", "minLength", 1, "maxLength", 125), "name", name), "name"))
                .annotations(READ)
                .description("Check one PNG or JPEG filename in the configured input directory. Optional simple name without extension. No project write. The session token expires in two minutes.")
                .outputSchema(object(merge(image, Map.of("importToken", REF, "format", STRING, "bytes", INTEGER))))
                .build();
        var publish = Tool.builder("import_image_asset", object(Map.of("sceneRef", REF, "importToken", REF)))
                .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(false)
                        .idempotentHint(false).openWorldHint(false).build())
                .description("Add the previewed image permanently to the project. Ctrl+Z only undoes later placement. The token is not user consent. If the result is uncertain, check the saved registry and files. Never retry an uncertain result.")
                .outputSchema(object(merge(image, Map.of("assetRef", REF, "imported", BOOL)))).build();
        expose(server, preview, (exchange, request) -> importAsset(input, exchange.sessionId(), request.arguments(), false, ImportKind.IMAGE));
        expose(server, publish, (exchange, request) -> importAsset(input, exchange.sessionId(), request.arguments(), true, ImportKind.IMAGE));
    }

    private CallToolResult importAsset(ImageImportSource input, String id, Map<String, Object> args,
                                       boolean publish, ImportKind kind) {
        if (!importing.compareAndSet(false, true)) {
            return error(new Failure("BUSY"));
        }
        try {
            String scene = (String) args.get("sceneRef");
            if (kind == ImportKind.PARTICLE) {
                return CallToolResult.builder().structuredContent(particle(input, id, args, publish)).build();
            }
            if (kind == ImportKind.ANIMATION) {
                return CallToolResult.builder().structuredContent(animation(input, id, args, publish)).build();
            }
            String token = publish ? (String) args.get("importToken") : null;
            var request = (StudioAutomation.ImportRequest) queue.call(id, () -> session(id).beginImport(scene, token));
            Object result;
            if (publish) {
                try (var staged = ImageImportService.stage(input, request.snapshot(), request.approval())) {
                    result = queue.call(id, () -> session(id).publishImport(scene, request, staged));
                }
            } else {
                var approval = ImageImportService.preview(input, request.snapshot(),
                        (String) args.get("sourceFile"), (String) args.get("name"));
                result = queue.call(id, () -> session(id).approveImport(scene, request, approval));
            }
            return CallToolResult.builder().structuredContent(result).build();
        } catch (ImageImportSource.Rejected refused) {
            return importFailure(refused.getMessage());
        } catch (Failure failed) {
            return importFailure(failed.getMessage());
        } catch (java.io.IOException | RuntimeException unavailable) {
            System.getLogger(StudioTools.class.getName()).log(System.Logger.Level.WARNING,
                    "Asset import failed", unavailable);
            if (kind != ImportKind.IMAGE && !publish) {
                if (unavailable instanceof java.nio.file.NoSuchFileException) {
                    return importFailure("MISSING_DEPENDENCY");
                }
                if (unavailable instanceof java.nio.file.AccessDeniedException || unavailable instanceof SecurityException) {
                    return importFailure("ACCESS_DENIED");
                }
            }
            return importFailure("IMPORT_FAILED");
        } finally {
            importing.set(false);
        }
    }

    private static CallToolResult importFailure(String code) {
        if ("OUTCOME_UNKNOWN".equals(code)) {
            String reason = "If the result is uncertain, check the saved registry and files. Never retry an uncertain result.";
            return CallToolResult.builder().isError(true).addTextContent(code + ". " + reason)
                    .structuredContent(Map.of("code", code, "reason", reason)).build();
        }
        return error(new Failure(code));
    }

    private void expose(McpServer.StreamableSyncSpecification server, Tool tool,
                        BiFunction<io.modelcontextprotocol.server.McpSyncServerExchange,
                                io.modelcontextprotocol.spec.McpSchema.CallToolRequest, CallToolResult> handler) {
        if (access.allows(tool.name())) {
            server.toolCall(tool, (exchange, request) -> {
                if (!access.live(exchange.sessionId()) || !access.allows(tool.name())) {
                    return error(new Failure("ACCESS_DENIED"));
                }
                return handler.apply(exchange, request);
            });
        }
    }

    private void register(McpServer.StreamableSyncSpecification server, Tool tool,
                          BiFunction<StudioAutomation, Map<String, Object>, Object> handler) {
        expose(server, tool, (exchange, request) -> {
            String id = exchange.sessionId();
            Map<String, Object> args = request.arguments() == null ? Map.of() : Map.copyOf(request.arguments());
            try {
                Object result = queue.call(id, () -> handler.apply(session(id), args));
                return CallToolResult.builder().structuredContent(result).build();
            } catch (Failure failure) {
                return error(failure);
            }
        });
    }

    private static CallToolResult error(Failure failure) {
        String code = failure.getMessage();
        if (failure.missingSpace != null) {
            String reason = "Missing " + failure.missingSpace + " world units. Set an explicit gap to move the last object.";
            var details = new java.util.HashMap<String, Object>();
            details.put("code", code);
            details.put("missingSpace", failure.missingSpace);
            details.put("units", "world");
            details.put("reason", reason);
            if (failure instanceof StudioAutomation.BatchFailure batch) {
                details.put("index", batch.index);
                details.put("operation", batch.operation);
                details.put("phase", batch.phase);
            }
            return CallToolResult.builder().isError(true).addTextContent(code + ". " + reason)
                    .structuredContent(details).build();
        }
        if (failure instanceof StudioAutomation.BatchFailure batch) {
            String reason = switch (batch.phase) {
                case "restored" -> "The edit did not complete. The previous state was restored.";
                case "unknown" -> "Recovery could not be verified. Inspect the scene before continuing.";
                default -> switch (code) {
                    case "INCOMPATIBLE_GROUP" -> "Use a separate set_properties for each property group.";
                    case "ALIAS_TYPE" -> "Use a layer alias for layers and an entity alias for entities.";
                    case "UNKNOWN_ALIAS" -> "Declare resultRef earlier in the same batch.";
                    case "DUPLICATE_ALIAS" -> "Each resultRef must be unique in the batch.";
                    case "UNSUPPORTED_TARGET" -> "Use a standalone sprite or edit a standalone animation.";
                    case "LAYER_LOCKED" -> "The target layer is locked.";
                    case "INVALID_REFERENCE" -> "Read the current scene and entity references again.";
                    case "DUPLICATE_REJECTED" -> "Check the sprite's assets, object references and layer.";
                    case "DATA_LIMIT", "COPY_LIMIT", "OPERATION_LIMIT", "CONTENT_LIMIT", "LAYER_LIMIT" -> "Reduce the size of the batch.";
                    default -> "Invalid batch operation: " + code;
                };
            };
            return CallToolResult.builder().isError(true).addTextContent(
                    code + " at " + batch.index + " (" + batch.operation + "). " + reason)
                    .structuredContent(Map.of("code", code, "index", batch.index, "operation", batch.operation,
                            "phase", batch.phase, "reason", reason)).build();
        }
        String guidance = switch (code) {
            case "INVALID_MOVE" -> "Check the sibling, locks, hierarchy, Spatial ownership and physical ancestors.";
            case "MOVE_FAILED" -> "Move rejected. Read the current hierarchy before preparing a new move.";
            case "PHYSICS_DATA_PRESENT" -> "Activation and scale changes require a scene without physics data.";
            case "JOINT_CONFLICT" -> "Changing this body type would invalidate a Gear dependency.";
            case "LINKED_SHAPE" -> "A shape is linked to a Spatial volume. Keep its collision body.";
            case "ORPHAN_SHAPES" -> "Resolve existing physics data before adding a body.";
            case "BODY_EXISTS" -> "This actor already has a body. Use update to change its properties.";
            case "PHYSICS_NOT_READY" -> "Wait for the scene to finish synchronizing, then inspect physics.";
            case "PHYSICS_DISABLED" -> "Use enable on a scene without physics data.";
            case "USE_UPDATE" -> "Physics is already enabled. Use update to change its settings.";
            case "INVALID_SETTINGS" -> "Supply a complete finite gravity vector or a representable positive scale.";
            default -> null;
        };
        if (guidance != null) {
            return CallToolResult.builder().isError(true).addTextContent(code + ". " + guidance)
                    .structuredContent(Map.of("code", code, "reason", guidance)).build();
        }
        if ("LINKED_COLLISION".equals(code)) {
            String reason = "This volume owns a linked physics collision. Deletion is blocked to protect its body and joints.";
            return CallToolResult.builder().isError(true).addTextContent(reason)
                    .structuredContent(Map.of("code", code, "reason", reason)).build();
        }
        if ("SPATIAL_DEPTH_IN_USE".equals(code) && failure.key != null) {
            return CallToolResult.builder().isError(true).addTextContent(code)
                    .structuredContent(Map.of("code", code, "conflictingMapRef", failure.key)).build();
        }
        if ("SPATIAL_LAYER_IN_USE".equals(code)) {
            return CallToolResult.builder().isError(true).addTextContent(code)
                    .structuredContent(Map.of("code", code, "conflictingLayerRef", failure.key)).build();
        }
        if ("SPATIAL_ROOT_REQUIRED".equals(code)) {
            var details = new LinkedHashMap<String, Object>();
            details.put("code", code);
            if (failure.key != null) {
                details.put("rootRef", failure.key);
            }
            if (failure.domain != null) {
                details.put("suggestedAction", failure.domain);
            }
            return CallToolResult.builder().isError(true).addTextContent(code).structuredContent(details).build();
        }
        if (failure.key == null) {
            return CallToolResult.builder().isError(true).addTextContent(code)
                    .structuredContent(Map.of("code", code)).build();
        }
        if (failure.domain != null) {
            return CallToolResult.builder().isError(true)
                    .addTextContent(code + " (" + failure.key + ") " + failure.domain)
                    .structuredContent(Map.of("code", code, "key", failure.key, "domain", failure.domain)).build();
        }
        return CallToolResult.builder().isError(true).addTextContent(code + " (" + failure.key + ")")
                .structuredContent(Map.of("code", code, "key", failure.key)).build();
    }

    private static Page page(Map<String, Object> args) {
        return new Page(((Number) args.getOrDefault("offset", 0)).intValue(),
                ((Number) args.getOrDefault("limit", 50)).intValue());
    }

    private static long revision(Map<String, Object> args) {
        return ((Number) args.get("expectedRevision")).longValue();
    }

    private static Edit edit(Map<String, Object> args) {
        return new Edit((String) args.get("sceneRef"), (String) args.get("layerRef"), revision(args),
                new Position(((Number) args.get("x")).floatValue(), ((Number) args.get("y")).floatValue()));
    }

    private static Map<String, Object> editSchema(String target) {
        return object(Map.of("sceneRef", REF, "layerRef", REF, target, REF,
                "expectedRevision", INTEGER, "x", NUMBER, "y", NUMBER));
    }

    private static Map<String, Object> object(Map<String, ?> properties, String... optional) {
        var excluded = List.of(optional);
        return Map.of("type", "object", "properties", properties, "additionalProperties", false,
                "required", properties.keySet().stream().filter(key -> !excluded.contains(key)).sorted().toList());
    }

    private static Map<String, Object> array(Map<String, Object> items) {
        return Map.of("type", "array", "items", items, "maxItems", DEFAULT_ARRAY_LIMIT);
    }

    private static Map<String, Object> nullable(Map<String, Object> type) {
        return Map.of("anyOf", List.of(type, Map.of("type", "null")));
    }
}
