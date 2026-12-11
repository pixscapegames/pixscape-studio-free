package games.pixscape.studio.importer.tmx;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.XmlReader;
import games.pixscape.runtime.property.PropertySet;
import games.pixscape.runtime.property.PropertyValue;
import games.pixscape.runtime.property.PropertyType;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.asset.TsxTilesetDescriptor;
import games.pixscape.studio.service.asset.TsxTilesetImportParser;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

public final class TmxPreflightService {

    private final TmxFileResolver fileResolver;

    public TmxPreflightService() {
        this(new TmxFileResolver());
    }

    TmxPreflightService(TmxFileResolver fileResolver) {
        this.fileResolver = fileResolver;
    }

    /**
     * Shared TSX/TMX tile and tileset definition parser; file paths are text and unsupported types are diagnosed and skipped.
     */
    public static PropertySet readAssetProperties(XmlReader.Element owner, String location, TiledPropertyTypes types,
                                                 Consumer<TmxDiagnostic> diagnostics) {
        AnalysisState state = new AnalysisState(location);
        state.types = types;
        ParsedProperties parsed = new TmxPreflightService().readAssetProperties(owner, state, location);
        for (TmxDiagnostic diagnostic : state.diagnostics) {
            diagnostics.accept(diagnostic);
            if (diagnostic.severity() == TmxDiagnosticSeverity.BLOCKING) {
                throw new IllegalArgumentException(diagnostic.code() + ": " + diagnostic.location() + ": " + diagnostic.message());
            }
        }
        return parsed.properties();
    }

    public TmxPreflightReport analyze(TmxPreflightRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("request is null");
        }

        FileHandle tmxFile = request.tmxFile();
        String sourcePath = pathOf(tmxFile);
        AnalysisState state = new AnalysisState(sourcePath);
        try {
            state.types = TiledPropertyTypes.load(request.tiledProject());
        } catch (RuntimeException ex) {
            state.blocking("TMX_PROJECT_INVALID", ex.getMessage(), sourcePath);
            return state.toReport();
        }

        if (tmxFile == null || !tmxFile.exists() || tmxFile.isDirectory()) {
            state.blocking("TMX_MISSING", "TMX file is missing.", sourcePath);
            return state.toReport();
        }

        XmlReader.Element map;
        try {
            map = new XmlReader().parse(tmxFile);
        } catch (RuntimeException ex) {
            state.blocking("TMX_INVALID_XML", "TMX XML could not be parsed: " + ex.getMessage(), sourcePath);
            return state.toReport();
        }

        if (!"map".equals(map.getName())) {
            state.blocking("TMX_INVALID_XML", "Root element is not a TMX map.", sourcePath);
            return state.toReport();
        }

        TmxMapInfo mapInfo = readMapInfo(map, state);
        state.mapInfo = mapInfo;

        if (map.hasAttribute("parallaxoriginx") || map.hasAttribute("parallaxoriginy")) {
            state.warning("TMX_MAP_PARALLAX_ORIGIN_IGNORED", "Map parallax origin is detected but Pixscape has no equivalent.", "map");
        }
        readTilesets(map, tmxFile, mapInfo, state);
        state.tilesets.sort(Comparator.comparingInt(TmxTilesetInfo::firstGid));
        validateTilesetGidRanges(state);

        LayerContext rootContext = new LayerContext("", true, 1f, 0f, 0f, 1f, 1f);
        readLayers(map, rootContext, state);
        validateObjectPropertyReferences(state);
        validateTileLayerOffsets(state);

        return state.toReport();
    }

    private TmxMapInfo readMapInfo(XmlReader.Element map, AnalysisState state) {
        String orientation = map.getAttribute("orientation", "");
        int width = intAttribute(map, "width", -1);
        int height = intAttribute(map, "height", -1);
        int tileWidth = intAttribute(map, "tilewidth", -1);
        int tileHeight = intAttribute(map, "tileheight", -1);
        boolean infinite = "1".equals(map.getAttribute("infinite", "0"));

        if (width <= 0 || height <= 0) {
            state.blocking("TMX_INVALID_MAP_DIMENSIONS", "Map width and height must be positive.", "map");
        }
        if (tileWidth <= 0 || tileHeight <= 0) {
            state.blocking("TMX_INVALID_TILE_DIMENSIONS", "Map tile width and tile height must be positive.", "map");
        }
        if (infinite) {
            state.blocking("TMX_INFINITE_MAP", "Infinite TMX maps are not part of the first import scope.", "map");
        }

        if (!"orthogonal".equals(orientation) && !"isometric".equals(orientation)) {
            String message = switch (orientation) {
                case "hexagonal" -> "Hexagonal TMX maps are not supported by the first import scope.";
                case "staggered" -> "Staggered TMX maps are not supported by the first import scope.";
                default -> "Unsupported TMX orientation: " + orientation;
            };
            state.blocking("TMX_UNSUPPORTED_ORIENTATION", message, "map");
        }

        ParsedProperties properties = readPropertiesWithPaths(map, state, "map");
        return new TmxMapInfo(orientation, width, height, tileWidth, tileHeight, infinite,
                properties.properties(), properties.objectReferences());
    }

    private void readTilesets(XmlReader.Element map,
                              FileHandle tmxFile,
                              TmxMapInfo mapInfo,
                              AnalysisState state) {
        for (int i = 0; i < map.getChildCount(); i++) {
            XmlReader.Element child = map.getChild(i);
            if (!"tileset".equals(child.getName())) continue;

            int firstGid = intAttribute(child, "firstgid", -1);
            if (firstGid <= 0) {
                state.blocking("TMX_INVALID_TILESET_FIRSTGID", "Tileset firstgid must be positive.", "tileset");
            }

            String source = child.getAttribute("source", null);
            if (source != null && !source.isBlank()) {
                readExternalTileset(firstGid, source, tmxFile, mapInfo, state);
            } else {
                state.tilesets.add(readTilesetElement(firstGid, null, false, child, tmxFile, mapInfo, state));
            }
        }
    }

    private void validateTilesetGidRanges(AnalysisState state) {
        TmxTilesetInfo previous = null;
        TmxTilesetInfo furthestTileset = null;
        long maxEndExclusive = 0;
        // The tilesets are sorted by firstgid. Retain the furthest end, including nested ranges.
        for (TmxTilesetInfo tileset : state.tilesets) {
            int firstGid = tileset.firstGid();
            long endExclusive = (long) firstGid + tileset.tileCount();
            if (previous != null && previous.firstGid() == firstGid) {
                state.blocking("TMX_DUPLICATE_TILESET_FIRSTGID",
                        "Tilesets declare the same firstgid " + firstGid + ": "
                                + tilesetGidRange(previous) + " and " + tilesetGidRange(tileset) + ".",
                        "tilesets");
            } else if (firstGid > 0 && tileset.tileCount() > 0
                    && furthestTileset != null && firstGid < maxEndExclusive) {
                state.blocking("TMX_TILESET_GID_RANGE_OVERLAP",
                        "Tileset GID ranges overlap: " + tilesetGidRange(furthestTileset)
                                + " and " + tilesetGidRange(tileset) + ".",
                        "tilesets");
            }
            if (firstGid > 0 && tileset.tileCount() > 0 && endExclusive > maxEndExclusive) {
                maxEndExclusive = endExclusive;
                furthestTileset = tileset;
            }
            previous = tileset;
        }
    }

    private static String tilesetGidRange(TmxTilesetInfo tileset) {
        String source = tileset.external() ? " (" + tileset.sourcePath() + ")" : "";
        return "tileset '" + tileset.name() + "'" + source + " [" + tileset.firstGid() + ", "
                + ((long) tileset.firstGid() + tileset.tileCount()) + ")";
    }

    private void readExternalTileset(int firstGid,
                                     String source,
                                     FileHandle tmxFile,
                                     TmxMapInfo mapInfo,
                                     AnalysisState state) {
        FileHandle tsxFile = fileResolver.resolveRelative(tmxFile, source);
        String tsxPath = pathOf(tsxFile);
        if (tsxFile == null || !tsxFile.exists() || tsxFile.isDirectory()) {
            state.blocking("TMX_TSX_MISSING", "External TSX file is missing: " + source, source);
            state.tilesets.add(new TmxTilesetInfo(firstGid, tsxPath, null, 0, 0, 0, 0, 0, 0,
                    TmxObjectAlignment.UNSPECIFIED, 0, 0,
                    null, 0, 0, null, false, true, Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList(), new PropertySet()));
            return;
        }

        XmlReader.Element tileset;
        try {
            tileset = new XmlReader().parse(tsxFile);
        } catch (RuntimeException ex) {
            state.blocking("TMX_TSX_INVALID_XML", "External TSX XML could not be parsed: " + ex.getMessage(), tsxPath);
            state.tilesets.add(new TmxTilesetInfo(firstGid, tsxPath, null, 0, 0, 0, 0, 0, 0,
                    TmxObjectAlignment.UNSPECIFIED, 0, 0,
                    null, 0, 0, null, false, true, Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList(), new PropertySet()));
            return;
        }

        state.tilesets.add(readTilesetElement(firstGid, tsxPath, true, tileset, tsxFile, mapInfo, state));
    }

    private TmxTilesetInfo readTilesetElement(int firstGid,
                                              String sourcePath,
                                              boolean external,
                                              XmlReader.Element tileset,
                                              FileHandle declaringFile,
                                              TmxMapInfo mapInfo,
                                              AnalysisState state) {
        String name = tileset.getAttribute("name", null);
        int tileWidth = intAttribute(tileset, "tilewidth", 0);
        int tileHeight = intAttribute(tileset, "tileheight", 0);
        int declaredTileCount = intAttribute(tileset, "tilecount", 0);
        int columns = intAttribute(tileset, "columns", 0);
        int spacing = intAttribute(tileset, "spacing", 0);
        int margin = intAttribute(tileset, "margin", 0);
        String rawObjectAlignment = tileset.getAttribute("objectalignment", null);
        TmxObjectAlignment objectAlignment = TmxObjectAlignment.fromTiled(rawObjectAlignment);
        if (objectAlignment == null) {
            state.blocking(
                    "TMX_TILESET_OBJECT_ALIGNMENT_INVALID",
                    "Unsupported tileset objectalignment: " + rawObjectAlignment,
                    name
            );
            objectAlignment = TmxObjectAlignment.UNSPECIFIED;
        }
        boolean imageCollectionForm = hasPerTileImages(tileset);
        List<TsxTilesetDescriptor.ImageCollectionTile> imageCollectionTiles =
                readImageCollectionTiles(tileset, declaringFile, declaredTileCount, state);
        int tileCount = Math.max(declaredTileCount, imageCollectionTileCount(imageCollectionTiles));
        List<TmxTileDefinitionInfo> tileDefinitions =
                readTileDefinitions(tileset, tileCount, name, state);

        if (!imageCollectionForm
                && (tileWidth > 0 && mapInfo.tileWidth() > 0 && tileWidth != mapInfo.tileWidth()
                || tileHeight > 0 && mapInfo.tileHeight() > 0 && tileHeight != mapInfo.tileHeight())) {
            state.blocking(
                    "TMX_TILESET_TILE_SIZE_INCOMPATIBLE",
                    "Tileset tile size is incompatible with the map tile size for the first import scope.",
                    name
            );
        }

        XmlReader.Element tileOffset = tileset.getChildByName("tileoffset");
        int tileOffsetX = 0;
        int tileOffsetY = 0;
        if (tileOffset != null) {
            tileOffsetX = intAttribute(tileOffset, "x", 0);
            tileOffsetY = intAttribute(tileOffset, "y", 0);
        }

        List<TsxTilesetDescriptor.TileAnimation> tileAnimations = TsxTilesetImportParser.parseTileAnimations(
                tileset,
                tileCount,
                (code, message, location) -> state.blocking(code, message, location)
        );

        ParsedProperties properties = readAssetProperties(tileset, state, "tileset '" + name + "'");

        XmlReader.Element image = tileset.getChildByName("image");
        String imageSource = image != null ? image.getAttribute("source", null) : null;
        int imageWidth = image != null ? intAttribute(image, "width", 0) : 0;
        int imageHeight = image != null ? intAttribute(image, "height", 0) : 0;
        FileHandle resolvedImage = imageSource != null ? fileResolver.resolveRelative(declaringFile, imageSource) : null;
        boolean imageExists = resolvedImage != null && resolvedImage.exists() && !resolvedImage.isDirectory();

        if (imageCollectionForm) {
            imageSource = null;
            imageWidth = 0;
            imageHeight = 0;
            resolvedImage = null;
            imageExists = false;
        } else if (imageSource == null || imageSource.isBlank()) {
            state.blocking("TMX_TILESET_IMAGE_MISSING", "Tileset does not declare a single image source.", name);
        } else if (!imageExists) {
            state.blocking("TMX_TILESET_IMAGE_MISSING", "Tileset image is missing: " + imageSource, imageSource);
        }

        return new TmxTilesetInfo(
                firstGid,
                sourcePath,
                name,
                tileWidth,
                tileHeight,
                tileCount,
                columns,
                spacing,
                margin,
                objectAlignment,
                tileOffsetX,
                tileOffsetY,
                imageSource,
                imageWidth,
                imageHeight,
                pathOf(resolvedImage),
                imageExists,
                external,
                imageCollectionTiles,
                tileAnimations,
                tileDefinitions,
                properties.properties()
        );
    }

    private void readLayers(XmlReader.Element parent, LayerContext context, AnalysisState state) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            XmlReader.Element child = parent.getChild(i);
            switch (child.getName()) {
                case "group" -> readGroup(child, context, state);
                case "layer" -> readTileLayer(child, context, state);
                case "objectgroup" -> readObjectLayer(child, context, state);
                case "imagelayer" -> readImageLayer(child, context, state);
                default -> {
                }
            }
        }
    }

    private void readGroup(XmlReader.Element group, LayerContext parent, AnalysisState state) {
        String rawName = group.getAttribute("name", "Group");
        String path = parent.namePrefix().isBlank() ? rawName : parent.namePrefix() + "/" + rawName;
        boolean visible = parent.visible() && intAttribute(group, "visible", 1) != 0;
        float opacity = parent.opacity() * floatAttribute(group, "opacity", 1f);
        float offsetX = parent.offsetX() + floatAttribute(group, "offsetx", 0f);
        float offsetY = parent.offsetY() + floatAttribute(group, "offsety", 0f);
        float parallaxX = parent.parallaxX() * floatAttribute(group, "parallaxx", 1f);
        float parallaxY = parent.parallaxY() * floatAttribute(group, "parallaxy", 1f);
        warnIgnoredProperties(group, state.diagnostics::add, "group", path);
        readLayers(group, new LayerContext(path, visible, opacity, offsetX, offsetY, parallaxX, parallaxY), state);
    }

    private void readObjectLayer(XmlReader.Element layer,
                                 LayerContext context,
                                 AnalysisState state) {
        String name = layerName(layer, context);
        boolean visible = context.visible() && intAttribute(layer, "visible", 1) != 0;
        float opacity = context.opacity() * floatAttribute(layer, "opacity", 1f);
        float offsetX = context.offsetX() + floatAttribute(layer, "offsetx", 0f);
        float offsetY = context.offsetY() + floatAttribute(layer, "offsety", 0f);
        float parallaxX = context.parallaxX() * floatAttribute(layer, "parallaxx", 1f);
        float parallaxY = context.parallaxY() * floatAttribute(layer, "parallaxy", 1f);
        String rawDrawOrder = layer.getAttribute("draworder", "topdown");
        TmxObjectDrawOrder drawOrder;
        if ("index".equals(rawDrawOrder)) {
            drawOrder = TmxObjectDrawOrder.INDEX;
        } else if ("topdown".equals(rawDrawOrder)) {
            drawOrder = TmxObjectDrawOrder.TOP_DOWN;
        } else {
            state.blocking(
                    "TMX_OBJECT_DRAW_ORDER_INVALID",
                    "Unsupported Object Layer draworder: " + rawDrawOrder,
                    name
            );
            drawOrder = TmxObjectDrawOrder.TOP_DOWN;
        }
        ParsedProperties parsedProperties = readPropertiesWithPaths(
                layer, state, "Object Layer '" + name + "'");
        PropertySet properties = parsedProperties.properties();
        List<TmxObjectInfo> objects = new ArrayList<>();

        for (int i = 0; i < layer.getChildCount(); i++) {
            XmlReader.Element child = layer.getChild(i);
            if ("object".equals(child.getName())) {
                objects.add(readObject(child, name, state));
            }
        }

        state.layers.add(new TmxObjectLayerInfo(
                name,
                layer.getAttribute("name", layer.getName()),
                visible,
                opacity,
                offsetX,
                offsetY,
                parallaxX,
                parallaxY,
                drawOrder,
                properties,
                parsedProperties.objectReferences(),
                objects
        ));
        warnIgnoredLayerPresentationAttributes(layer, state, name, opacity);
    }

    private TmxObjectInfo readObject(XmlReader.Element object,
                                     String layerName,
                                     AnalysisState state) {
        String name = object.getAttribute("name", "");
        String className = object.getAttribute("class", null);
        String legacyType = object.getAttribute("type", null);
        String location = objectLocation(layerName, object.getAttribute("id", null), name);
        int id = readObjectId(object, location, state);
        float x = floatAttribute(object, "x", 0f);
        float y = floatAttribute(object, "y", 0f);
        float width = floatAttribute(object, "width", 0f);
        float height = floatAttribute(object, "height", 0f);
        float rotation = floatAttribute(object, "rotation", 0f);
        boolean visible = booleanAttribute(object, "visible", true);
        String template = object.getAttribute("template", null);
        Long gid = readObjectGid(object, location, state);
        TmxObjectKind kind = readObjectKind(object, template, location, state);
        List<TmxObjectPoint> points = readObjectPoints(object, kind, location, state);
        ParsedProperties parsedProperties = readPropertiesWithPaths(object, state, location);
        PropertySet properties = parsedProperties.properties();

        if (kind == TmxObjectKind.TILE) {
            validateTileObject(gid, location, state);
        }

        if (className != null && legacyType != null && !className.equals(legacyType)) {
            state.warning(
                    "TMX_OBJECT_CLASS_TYPE_CONFLICT",
                    "Object declares different class ('" + className + "') and legacy type ('" + legacyType + "') values.",
                    location
            );
        }
        diagnoseObjectKind(kind, location, state);

        return new TmxObjectInfo(
                id,
                name,
                className,
                legacyType,
                x,
                y,
                width,
                height,
                rotation,
                visible,
                template,
                gid,
                kind,
                points,
                properties,
                parsedProperties.paths(),
                parsedProperties.objectReferences()
        );
    }

    private List<TmxTileDefinitionInfo> readTileDefinitions(XmlReader.Element tileset,
                                                            int tileCount,
                                                            String tilesetName,
                                                            AnalysisState state) {
        List<TmxTileDefinitionInfo> definitions = new ArrayList<>();
        Set<Integer> ids = new HashSet<>();
        for (int i = 0; i < tileset.getChildCount(); i++) {
            XmlReader.Element tile = tileset.getChild(i);
            if (!"tile".equals(tile.getName())) continue;
            int localTileId = intAttribute(tile, "id", -1);
            String location = "tileset '" + tilesetName + "' / tile " + localTileId;
            if (localTileId < 0 || (tileCount > 0 && localTileId >= tileCount)) {
                state.blocking(
                        "TMX_TILE_METADATA_ID_OUT_OF_RANGE",
                        "Tile metadata id is outside the tileset tile range: " + localTileId,
                        location
                );
                continue;
            }
            if (!ids.add(localTileId)) {
                state.blocking(
                        "TMX_TILE_METADATA_ID_DUPLICATE",
                        "Duplicate tile definition id: " + localTileId,
                        location
                );
                continue;
            }
            String className = tile.getAttribute("class", null);
            String legacyType = tile.getAttribute("type", null);
            if (className != null && legacyType != null && !className.equals(legacyType)) {
                state.warning(
                        "TMX_TILE_CLASS_TYPE_CONFLICT",
                        "Tile declares different class ('" + className
                                + "') and legacy type ('" + legacyType + "') values.",
                        location
                );
            }
            ParsedProperties parsed = readAssetProperties(tile, state, location);
            definitions.add(new TmxTileDefinitionInfo(
                    localTileId, className, legacyType, parsed.properties(), parsed.paths()));
        }
        return definitions;
    }

    private int readObjectId(XmlReader.Element object, String location, AnalysisState state) {
        String rawId = object.getAttribute("id", null);
        if (rawId == null) return TmxObjectInfo.NO_SOURCE_ID;

        int id;
        try {
            id = Integer.parseInt(rawId);
        } catch (NumberFormatException ex) {
            state.warning(
                    "TMX_OBJECT_ID_INVALID",
                    "Tiled object ID is not a signed 32-bit integer and will not be used: " + rawId,
                    location
            );
            return TmxObjectInfo.NO_SOURCE_ID;
        }
        if (id <= 0) {
            return TmxObjectInfo.NO_SOURCE_ID;
        }
        String previousLocation = state.objectIdLocations.get(id);
        if (previousLocation != null) {
            state.warning(
                    "TMX_OBJECT_ID_DUPLICATE",
                    "Duplicate Tiled object ID " + id + "; first declared at " + previousLocation + ".",
                    location
            );
        } else {
            state.objectIdLocations.put(id, location);
        }
        return id;
    }

    private Long readObjectGid(XmlReader.Element object, String location, AnalysisState state) {
        String rawGid = object.getAttribute("gid", null);
        if (rawGid == null) return null;
        try {
            long gid = Long.parseLong(rawGid);
            if (gid < 0 || gid > 0xffffffffL) throw new NumberFormatException();
            return gid;
        } catch (NumberFormatException ex) {
            state.blocking("TMX_OBJECT_GID_INVALID", "Tile object GID is not a valid unsigned 32-bit value: " + rawGid, location);
            return null;
        }
    }

    private TmxObjectKind readObjectKind(XmlReader.Element object,
                                         String template,
                                         String location,
                                         AnalysisState state) {
        if (template != null) return TmxObjectKind.TEMPLATE;

        int kindCount = 0;
        TmxObjectKind kind = TmxObjectKind.RECTANGLE;
        if (object.hasAttribute("gid")) {
            kind = TmxObjectKind.TILE;
            kindCount++;
        }
        String unknownChild = null;
        for (int i = 0; i < object.getChildCount(); i++) {
            XmlReader.Element child = object.getChild(i);
            TmxObjectKind childKind = switch (child.getName()) {
                case "point" -> TmxObjectKind.POINT;
                case "ellipse" -> TmxObjectKind.ELLIPSE;
                case "polygon" -> TmxObjectKind.POLYGON;
                case "polyline" -> TmxObjectKind.POLYLINE;
                case "text" -> TmxObjectKind.TEXT;
                case "properties" -> null;
                default -> {
                    unknownChild = child.getName();
                    yield null;
                }
            };
            if (childKind != null) {
                kind = childKind;
                kindCount++;
            }
        }
        if (unknownChild != null) {
            state.blocking(
                    "TMX_OBJECT_KIND_UNKNOWN",
                    "Object contains an unknown Tiled shape element: " + unknownChild + ".",
                    location
            );
            return TmxObjectKind.UNKNOWN;
        }
        if (kindCount > 1) {
            state.blocking(
                    "TMX_OBJECT_KIND_AMBIGUOUS",
                    "Object declares more than one Tiled object kind.",
                    location
            );
            return TmxObjectKind.UNKNOWN;
        }
        return kind;
    }

    private List<TmxObjectPoint> readObjectPoints(XmlReader.Element object,
                                                  TmxObjectKind kind,
                                                  String location,
                                                  AnalysisState state) {
        if (kind != TmxObjectKind.POLYGON && kind != TmxObjectKind.POLYLINE) {
            return List.of();
        }
        XmlReader.Element shape = object.getChildByName(
                kind == TmxObjectKind.POLYGON ? "polygon" : "polyline");
        String code = kind == TmxObjectKind.POLYGON
                ? "TMX_POLYGON_POINTS_INVALID"
                : "TMX_POLYLINE_POINTS_INVALID";
        String raw = shape != null ? shape.getAttribute("points", null) : null;
        if (raw == null || raw.trim().isEmpty()) {
            state.blocking(code, kind.name() + " object requires a non-empty points attribute.", location);
            return List.of();
        }

        String[] tokens = raw.trim().split("\\s+");
        List<TmxObjectPoint> points = new ArrayList<>(tokens.length);
        for (String token : tokens) {
            String[] coordinates = token.split(",", -1);
            if (coordinates.length != 2
                    || coordinates[0].isEmpty()
                    || coordinates[1].isEmpty()) {
                state.blocking(code, kind.name() + " point must use exactly x,y syntax: " + token,
                        location);
                return List.of();
            }
            try {
                float x = Float.parseFloat(coordinates[0]);
                float y = Float.parseFloat(coordinates[1]);
                if (Float.isNaN(x) || Float.isInfinite(x)
                        || Float.isNaN(y) || Float.isInfinite(y)) {
                    throw new NumberFormatException();
                }
                points.add(new TmxObjectPoint(x, y));
            } catch (NumberFormatException ex) {
                state.blocking(code, kind.name() + " point coordinates must be finite floats: " + token,
                        location);
                return List.of();
            }
        }

        int minimum = kind == TmxObjectKind.POLYGON ? 3 : 2;
        if (points.size() < minimum) {
            state.blocking(code, kind.name() + " object requires at least " + minimum + " points.",
                    location);
            return List.of();
        }
        return List.copyOf(points);
    }

    private void diagnoseObjectKind(TmxObjectKind kind, String location, AnalysisState state) {
        switch (kind) {
            case ELLIPSE, TEXT -> state.warning(
                    "TMX_OBJECT_KIND_DEFERRED",
                    "Unsupported Tiled object kind for import: " + kind.name().toLowerCase(Locale.ROOT) + ".",
                    location
            );
            case TEMPLATE -> state.blocking(
                    "TMX_OBJECT_TEMPLATE_UNSUPPORTED",
                    "Template-backed Tiled objects are not supported.",
                    location
            );
            default -> {
            }
        }
    }

    private void validateTileObject(Long gid, String location, AnalysisState state) {
        if (gid == null) return;
        TmxGidSupport.DecodedGid decoded = TmxGidSupport.decode((int) (gid & 0xffffffffL));

        TmxTilesetInfo tileset = resolveTileset(decoded.cleanGid, state.tilesets);
        if (tileset == null) {
            state.blocking(
                    "TMX_TILE_OBJECT_GID_UNRESOLVED",
                    "Tile Object GID does not resolve to a tileset: " + decoded.cleanGid,
                    location
            );
            return;
        }

        int localTileId = decoded.cleanGid - tileset.firstGid();
        if (tileset.imageCollection() && !hasImageCollectionTile(tileset, localTileId)) {
            state.blocking(
                    "TMX_TILE_OBJECT_GID_UNRESOLVED",
                    "Tile Object GID resolves to a missing image-collection tile: " + decoded.cleanGid,
                    location
            );
            return;
        }
    }

    private static void validateTileLayerOffsets(AnalysisState state) {
        Set<Integer> usedTilesets = new HashSet<>();
        for (TmxLayerInfo layer : state.layers) {
            if (!(layer instanceof TmxTileLayerInfo tileLayer)) continue;
            for (TmxTileCellInfo cell : tileLayer.cells()) {
                usedTilesets.add(cell.tilesetFirstGid());
            }
        }
        for (TmxTilesetInfo tileset : state.tilesets) {
            if ((tileset.tileOffsetX() != 0 || tileset.tileOffsetY() != 0)
                    && usedTilesets.contains(tileset.firstGid())) {
                state.blocking(
                        "TMX_TILEOFFSET_UNSUPPORTED",
                        "Non-zero tileset tileoffset is not supported for Tile Layer cells.",
                        tileset.name()
                );
            }
        }
    }

    private static boolean hasImageCollectionTile(TmxTilesetInfo tileset, int localTileId) {
        for (TsxTilesetDescriptor.ImageCollectionTile tile : tileset.imageCollectionTiles()) {
            if (tile != null && tile.localTileId() == localTileId) return true;
        }
        return false;
    }

    private ParsedProperties readAssetProperties(XmlReader.Element owner, AnalysisState state, String location) {
        AnalysisState metadataState = new AnalysisState(state.sourcePath);
        metadataState.assetDefinitionScope = true;
        metadataState.types = state.types;
        ParsedProperties parsed = readPropertiesWithPaths(owner, metadataState, location);
        state.diagnostics.addAll(metadataState.diagnostics);
        return parsed;
    }

    private ParsedProperties readPropertiesWithPaths(XmlReader.Element owner,
                                                     AnalysisState state,
                                                     String ownerLocation) {
        ParsedProperties parsed = readPropertiesWithPaths(owner, state, ownerLocation, List.of());
        String className = owner.getAttribute("class", null);
        if (className == null || className.isBlank()) {
            className = owner.getAttribute("type", null);
        }
        Set<String> explicit = new HashSet<>();
        // Explicit but unsupported values are skipped, not replaced by external defaults.
        XmlReader.Element declared = owner.getChildByName("properties");
        if (declared != null) {
            for (int i = 0; i < declared.getChildCount(); i++) {
                if ("property".equals(declared.getChild(i).getName())) {
                    explicit.add(declared.getChild(i).getAttribute("name", ""));
                }
            }
        }
        // A tile object's explicit values include its tile definition, before class-default diagnosis.
        if (owner.getName().equals("object") && owner.hasAttribute("gid")) {
            Long gid = readObjectGid(owner, ownerLocation, state);
            if (gid != null) {
                int cleanGid = TmxGidSupport.decode((int) (gid & 0xffffffffL)).cleanGid;
                TmxTilesetInfo tileset = resolveTileset(cleanGid, state.tilesets);
                if (tileset != null) {
                    for (TmxTileDefinitionInfo tile : tileset.tileDefinitions()) {
                        if (tile.localTileId() != cleanGid - tileset.firstGid()) {
                            continue;
                        }
                        for (List<String> declaredPath : tile.propertyPaths()) {
                            if (!declaredPath.isEmpty()) {
                                explicit.add(declaredPath.get(0));
                            }
                        }
                        if (className == null || className.isBlank()) {
                            className = tile.className() != null ? tile.className() : tile.legacyType();
                        }
                        break;
                    }
                }
            }
        }
        try {
            state.types.requireExplicitMembers(className, explicit);
        } catch (IllegalArgumentException ex) {
            state.blocking("TMX_CLASS_DEFAULT_UNSUPPORTED", ex.getMessage(), ownerLocation);
        }
        return parsed;
    }

    private ParsedProperties readPropertiesWithPaths(XmlReader.Element owner,
                                                     AnalysisState state,
                                                     String ownerLocation,
                                                     List<String> pathPrefix) {
        XmlReader.Element propertiesElement = owner.getChildByName("properties");
        if (propertiesElement == null) {
            return new ParsedProperties(new PropertySet(0), List.of(), List.of());
        }

        int propertyCount = 0;
        for (int i = 0; i < propertiesElement.getChildCount(); i++) {
            if ("property".equals(propertiesElement.getChild(i).getName())) propertyCount++;
        }
        PropertySet properties = new PropertySet(propertyCount);
        Set<String> names = new LinkedHashSet<>();
        List<List<String>> paths = new ArrayList<>();
        List<TmxObjectPropertyReference> objectReferences = new ArrayList<>();
        for (int i = 0; i < propertiesElement.getChildCount(); i++) {
            XmlReader.Element property = propertiesElement.getChild(i);
            if (!"property".equals(property.getName())) continue;
            readProperty(property, properties, names, paths, objectReferences,
                    state, ownerLocation, pathPrefix);
        }
        return new ParsedProperties(properties, List.copyOf(paths), List.copyOf(objectReferences));
    }

    private void readProperty(XmlReader.Element property,
                              PropertySet properties,
                              Set<String> names,
                              List<List<String>> paths,
                              List<TmxObjectPropertyReference> objectReferences,
                              AnalysisState state,
                              String ownerLocation,
                              List<String> pathPrefix) {
        String name = property.getAttribute("name", null);
        List<String> path = appendPath(pathPrefix, name);
        String location = ownerLocation + " / property " + quotedPropertyPath(path, name);
        if (name == null || name.isEmpty() || name.trim().isEmpty()) {
            state.blocking("TMX_PROPERTY_NAME_INVALID", "Tiled property name must not be missing, empty, or whitespace-only.", location);
            return;
        }
        if (!names.add(name)) {
            state.blocking("TMX_PROPERTY_NAME_DUPLICATE", "Duplicate Tiled property name '" + name + "'.", location);
            return;
        }
        paths.add(List.copyOf(path));
        List<List<String>> valuePaths = new ArrayList<>();
        List<TmxObjectPropertyReference> valueReferences = new ArrayList<>();
        PropertyValue value = readPropertyValue(property, valuePaths, valueReferences, state, ownerLocation, path);
        if (value != null) {
            properties.put(name, value);
            paths.addAll(valuePaths);
            objectReferences.addAll(valueReferences);
        }
    }

    private PropertyValue readPropertyValue(XmlReader.Element property, List<List<String>> paths,
                                            List<TmxObjectPropertyReference> references, AnalysisState state,
                                            String ownerLocation, List<String> path) {
        String location = ownerLocation + " / property '" + String.join(".", path) + "'";
        String type = property.getAttribute("type", "string");
        String customType = property.getAttribute("propertytype", null);
        String value = property.hasAttribute("value") ? property.getAttribute("value") : property.getText();
        // Handle file before enum/custom-type validation: the declared path is plain text.
        if ("file".equals(type)) {
            return PropertyValue.ofString(value == null ? "" : value);
        }
        if (!isSupportedPropertyType(type)) {
            state.warning("TMX_PROPERTY_TYPE_UNSUPPORTED",
                    "Property '" + String.join(".", path) + "' of unsupported Tiled type '" + type
                            + "' was ignored.", location);
            return null;
        }
        try {
            if (!"class".equals(type) && customType != null && !customType.isBlank()) {
                var definition = state.types.enumNamed(customType);
                if (definition == null) {
                    state.blocking(state.types.isProvided() ? "TMX_ENUM_DEFINITION_MISSING" : "TMX_PROJECT_REQUIRED",
                            "Enum '" + customType + "' requires an unambiguous definition in an explicitly selected .tiled-project.", location);
                    return null;
                }
                if (definition.storageType() == PropertyType.STRING && type.equals("string")) {
                    return PropertyValue.ofEnum(definition, value == null ? "" : value);
                }
                if (definition.storageType() == PropertyType.INTEGER && type.equals("int")) {
                    return PropertyValue.ofEnum(definition, parsePropertyInt(value, location, state));
                }
                state.blocking("TMX_ENUM_STORAGE_MISMATCH", "Enum '" + customType + "' does not use '" + type + "' storage.", location);
                return null;
            }
            switch (type) {
                case "string": return PropertyValue.ofString(value == null ? "" : value);
                case "bool": return PropertyValue.ofBoolean(parsePropertyBoolean(value, location, state));
                case "int": return PropertyValue.ofInt(parsePropertyInt(value, location, state));
                case "float": return PropertyValue.ofFloat(parsePropertyFloat(value, location, state));
                case "color": return PropertyValue.ofColorRgba8888(parsePropertyColorRgba8888(
                        property.hasAttribute("value") || (value != null && !value.isEmpty()) ? value : null, location, state));
                case "object": {
                    int sourceId = parsePropertyObjectReference(value == null || value.isEmpty() ? null : value, location, state);
                    if (state.assetDefinitionScope && sourceId != 0) {
                        state.blocking("TMX_OBJECT_PROPERTY_SCOPE_UNSUPPORTED",
                                "OBJECT target #" + sourceId + " belongs to the tileset-local object domain, which is not imported.", location);
                        return null;
                    }
                    references.add(new TmxObjectPropertyReference(path, sourceId, location));
                    return PropertyValue.ofObjectStableId(sourceId == 0 ? -1 : sourceId);
                }
                case "list": {
                    if (property.hasAttribute("value") || (property.getText() != null && !property.getText().isBlank())) {
                        state.blocking("TMX_PROPERTY_VALUE_INVALID", "LIST values must use typed item children, not scalar text.", location);
                        return null;
                    }
                    com.badlogic.gdx.utils.Array<PropertyValue> items = new com.badlogic.gdx.utils.Array<>();
                    for (int i = 0; i < property.getChildCount(); i++) {
                        XmlReader.Element item = property.getChild(i);
                        if (!item.getName().equals("item")) {
                            state.blocking("TMX_PROPERTY_VALUE_INVALID", "LIST child must be an item.", location + "[" + i + "]");
                            return null;
                        }
                        List<List<String>> itemPaths = new ArrayList<>();
                        List<TmxObjectPropertyReference> itemReferences = new ArrayList<>();
                        PropertyValue parsed = readPropertyValue(item, itemPaths, itemReferences, state, ownerLocation,
                                appendPath(path, "[" + items.size + "]"));
                        if (parsed != null) {
                            items.add(parsed);
                            paths.addAll(itemPaths);
                            references.addAll(itemReferences);
                        }
                    }
                    return PropertyValue.ofList(items);
                }
                case "class": {
                    if (customType == null || customType.isBlank()) {
                        state.blocking("TMX_CLASS_PROPERTY_TYPE_INVALID", "Tiled CLASS property must declare a non-blank propertytype.", location);
                        return null;
                    }
                    state.types.requireExplicitMembers(customType, property);
                    ParsedProperties members = readPropertiesWithPaths(property, state, ownerLocation, path);
                    paths.addAll(members.paths());
                    references.addAll(members.objectReferences());
                    return PropertyValue.ofClass(customType, members.properties());
                }
                default: throw new IllegalStateException("Unrecognized supported property type: " + type);
            }
        } catch (InvalidPropertyValueException ignored) {
            return null; // Parser has already supplied a precise diagnostic.
        } catch (IllegalArgumentException | IllegalStateException ex) {
            state.blocking("TMX_PROPERTY_VALUE_INVALID", ex.getMessage(), location);
            return null;
        }
    }

    private static List<String> appendPath(List<String> prefix, String name) {
        List<String> path = new ArrayList<>(prefix.size() + 1);
        path.addAll(prefix);
        if (name != null) path.add(name);
        return path;
    }

    private static boolean isSupportedPropertyType(String type) {
        return switch (type) {
            case "string", "file", "bool", "int", "float", "color", "object", "list", "class" -> true;
            default -> false;
        };
    }

    private boolean parsePropertyBoolean(String value,
                                         String location,
                                         AnalysisState state) throws InvalidPropertyValueException {
        String effectiveValue = value != null ? value : "false";
        if ("true".equals(effectiveValue)) return true;
        if ("false".equals(effectiveValue)) return false;
        state.blocking("TMX_PROPERTY_VALUE_INVALID", "Boolean property value must be 'true' or 'false': " + effectiveValue, location);
        throw new InvalidPropertyValueException();
    }

    private int parsePropertyInt(String value,
                                 String location,
                                 AnalysisState state) throws InvalidPropertyValueException {
        String effectiveValue = value != null ? value : "0";
        try {
            return Integer.parseInt(effectiveValue);
        } catch (NumberFormatException ex) {
            state.blocking("TMX_PROPERTY_VALUE_INVALID", "Integer property value is malformed or outside the signed 32-bit range: " + effectiveValue, location);
            throw new InvalidPropertyValueException();
        }
    }

    private double parsePropertyFloat(String value,
                                     String location,
                                     AnalysisState state) throws InvalidPropertyValueException {
        String effectiveValue = value != null ? value : "0";
        try {
            double parsed = Double.parseDouble(effectiveValue);
            if (Double.isNaN(parsed) || Double.isInfinite(parsed)) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException ex) {
            state.blocking("TMX_PROPERTY_VALUE_INVALID", "Float property value must be a finite double: " + effectiveValue, location);
            throw new InvalidPropertyValueException();
        }
    }

    /**
     * Converts Tiled's strict {@code #AARRGGBB} notation into Runtime RGBA8888
     * ({@code 0xRRGGBBAA}).
     */
    private int parsePropertyColorRgba8888(String value,
                                           String location,
                                           AnalysisState state)
            throws InvalidPropertyValueException {
        String effectiveValue = value != null ? value : "#00000000";
        if (effectiveValue.length() == 9 && effectiveValue.charAt(0) == '#') {
            int alpha = parseHexByte(effectiveValue, 1);
            int red = parseHexByte(effectiveValue, 3);
            int green = parseHexByte(effectiveValue, 5);
            int blue = parseHexByte(effectiveValue, 7);
            if (alpha >= 0 && red >= 0 && green >= 0 && blue >= 0) {
                return (red << 24) | (green << 16) | (blue << 8) | alpha;
            }
        }
        state.blocking("TMX_PROPERTY_VALUE_INVALID",
                "Tiled color property value must use #AARRGGBB format: " + effectiveValue,
                location);
        throw new InvalidPropertyValueException();
    }

    private int parsePropertyObjectReference(String value,
                                             String location,
                                             AnalysisState state)
            throws InvalidPropertyValueException {
        String effectiveValue = value != null ? value : "0";
        try {
            int sourceObjectId = Integer.parseInt(effectiveValue);
            if (sourceObjectId < 0) throw new NumberFormatException();
            return sourceObjectId;
        } catch (NumberFormatException ex) {
            state.blocking("TMX_PROPERTY_VALUE_INVALID",
                    "Object property value must be a non-negative signed 32-bit integer: "
                            + effectiveValue, location);
            throw new InvalidPropertyValueException();
        }
    }

    private static void validateObjectPropertyReferences(AnalysisState state) {
        Map<Integer, List<TmxObjectInfo>> objectsById = new HashMap<>();
        for (TmxLayerInfo layer : state.layers) {
            if (!(layer instanceof TmxObjectLayerInfo objectLayer)) continue;
            for (TmxObjectInfo object : objectLayer.objects()) {
                if (object.hasPositiveSourceId()) {
                    objectsById.computeIfAbsent(object.id(), ignored -> new ArrayList<>()).add(object);
                }
            }
        }
        validateObjectPropertyReferences(state, state.mapInfo.objectPropertyReferences(), objectsById);
        for (TmxLayerInfo layer : state.layers) {
            validateObjectPropertyReferences(state, layer.objectPropertyReferences(), objectsById);
            if (!(layer instanceof TmxObjectLayerInfo objectLayer)) {
                continue;
            }
            for (TmxObjectInfo object : objectLayer.objects()) {
                validateObjectPropertyReferences(state, object.objectPropertyReferences(), objectsById);
            }
        }
    }

    private static void validateObjectPropertyReferences(AnalysisState state,
                                                         List<TmxObjectPropertyReference> references,
                                                         Map<Integer, List<TmxObjectInfo>> objectsById) {
        for (TmxObjectPropertyReference reference : references) {
            if (reference.sourceObjectId() == 0) continue;
            List<TmxObjectInfo> targets = objectsById.get(reference.sourceObjectId());
            if (targets == null || targets.isEmpty()) {
                state.blocking("TMX_OBJECT_REFERENCE_UNRESOLVED",
                        "Object property reference target #" + reference.sourceObjectId()
                                + " does not exist in this map.", reference.location());
            } else if (targets.size() != 1) {
                state.blocking("TMX_OBJECT_REFERENCE_AMBIGUOUS",
                        "Object property reference target #" + reference.sourceObjectId()
                                + " is ambiguous.", reference.location());
            } else if (!isV1MaterializedObjectKind(targets.get(0).kind())) {
                state.blocking("TMX_OBJECT_REFERENCE_TARGET_UNSUPPORTED",
                        "Object property reference target #" + reference.sourceObjectId()
                                + " is not materialized by this import scope.", reference.location());
            }
        }
    }

    private static boolean isV1MaterializedObjectKind(TmxObjectKind kind) {
        return kind == TmxObjectKind.RECTANGLE || kind == TmxObjectKind.POINT
                || kind == TmxObjectKind.TILE || kind == TmxObjectKind.POLYGON
                || kind == TmxObjectKind.POLYLINE;
    }

    private static int parseHexByte(String value, int start) {
        int high = Character.digit(value.charAt(start), 16);
        int low = Character.digit(value.charAt(start + 1), 16);
        return high < 0 || low < 0 ? -1 : (high << 4) | low;
    }

    private static String objectLocation(String layerName, String rawId, String name) {
        String id = rawId != null ? rawId : "missing id";
        String suffix = name != null && !name.isEmpty() ? " ('" + name + "')" : "";
        return "Object Layer '" + layerName + "' / object #" + id + suffix;
    }

    private static String quotedPropertyPath(List<String> path, String name) {
        return name != null ? "'" + String.join(".", path) + "'" : "<missing>";
    }

    private void warnIgnoredImageLayerAttributes(XmlReader.Element layer,
                                                 AnalysisState state,
                                                 String location) {
        if (layer.hasAttribute("blendmode")) {
            state.warning("TMX_LAYER_BLENDMODE_IGNORED", "Layer blend mode is detected but ignored by preflight.", location);
        }
    }

    private void readImageLayer(XmlReader.Element layer, LayerContext context, AnalysisState state) {
        String name = layerName(layer, context);
        String originalName = layer.getAttribute("name", layer.getName());
        boolean visible = context.visible() && intAttribute(layer, "visible", 1) != 0;
        float opacity = context.opacity() * floatAttribute(layer, "opacity", 1f);
        float offsetX = context.offsetX() + floatAttribute(layer, "offsetx", 0f);
        float offsetY = context.offsetY() + floatAttribute(layer, "offsety", 0f);
        float parallaxX = context.parallaxX() * floatAttribute(layer, "parallaxx", 1f);
        float parallaxY = context.parallaxY() * floatAttribute(layer, "parallaxy", 1f);
        float x = floatAttribute(layer, "x", 0f);
        float y = floatAttribute(layer, "y", 0f);
        boolean repeatX = booleanAttribute(layer, "repeatx", false);
        boolean repeatY = booleanAttribute(layer, "repeaty", false);

        XmlReader.Element image = layer.getChildByName("image");
        String imageSource = image != null ? image.getAttribute("source", null) : null;
        int imageWidth = image != null ? intAttribute(image, "width", 0) : 0;
        int imageHeight = image != null ? intAttribute(image, "height", 0) : 0;
        FileHandle resolvedImage = imageSource != null ? fileResolver.resolveRelative(new FileHandle(state.sourcePath), imageSource) : null;
        boolean imageExists = resolvedImage != null && resolvedImage.exists() && !resolvedImage.isDirectory();

        if (image == null) {
            state.blocking("TMX_IMAGE_LAYER_IMAGE_MISSING", "Image layer has no image element.", name);
        } else if (imageSource == null || imageSource.isBlank()) {
            state.blocking("TMX_IMAGE_LAYER_SOURCE_MISSING", "Image layer image source is missing.", name);
        } else if (!imageExists) {
            state.blocking("TMX_IMAGE_LAYER_IMAGE_MISSING", "Image layer image is missing: " + imageSource, imageSource);
        } else if (!StudioFs.isImageFile(imageSource)) {
            state.blocking("TMX_IMAGE_LAYER_IMAGE_UNSUPPORTED", "Image layer image format is not supported: " + imageSource, imageSource);
        }

        ParsedProperties properties = readPropertiesWithPaths(layer, state, "Image Layer '" + name + "'");
        state.layers.add(new TmxImageLayerInfo(
                name,
                originalName,
                visible,
                opacity,
                offsetX,
                offsetY,
                parallaxX,
                parallaxY,
                x,
                y,
                repeatX,
                repeatY,
                imageSource,
                imageWidth,
                imageHeight,
                pathOf(resolvedImage),
                imageExists,
                properties.properties(),
                properties.objectReferences()
        ));

        if (layer.hasAttribute("tintcolor")) {
            state.warning("TMX_IMAGE_LAYER_TINT_IGNORED", "Image layer tint color is detected but ignored.", name);
        }
        if (image != null && image.hasAttribute("trans")) {
            state.warning("TMX_IMAGE_LAYER_TRANSPARENT_COLOR_IGNORED", "Image layer transparent color is detected but ignored.", name);
        }
        warnIgnoredImageLayerAttributes(layer, state, name);
    }

    private void readTileLayer(XmlReader.Element layer, LayerContext context, AnalysisState state) {
        String name = layerName(layer, context);
        boolean visible = context.visible() && intAttribute(layer, "visible", 1) != 0;
        float opacity = context.opacity() * floatAttribute(layer, "opacity", 1f);
        float offsetX = context.offsetX() + floatAttribute(layer, "offsetx", 0f);
        float offsetY = context.offsetY() + floatAttribute(layer, "offsety", 0f);
        float parallaxX = context.parallaxX() * floatAttribute(layer, "parallaxx", 1f);
        float parallaxY = context.parallaxY() * floatAttribute(layer, "parallaxy", 1f);
        int width = intAttribute(layer, "width", state.mapInfo != null ? state.mapInfo.width() : 0);
        int height = intAttribute(layer, "height", state.mapInfo != null ? state.mapInfo.height() : 0);
        XmlReader.Element data = layer.getChildByName("data");

        int nonEmpty = 0;
        boolean hasTransformFlags = false;
        List<TmxTileCellInfo> cells = new ArrayList<>();
        String encoding = data != null ? data.getAttribute("encoding", null) : null;
        String compression = data != null ? data.getAttribute("compression", null) : null;

        if (width <= 0 || height <= 0) {
            state.blocking("TMX_INVALID_LAYER_DIMENSIONS", "Tile layer width and height must be positive.", name);
        }

        int[] gids = null;
        if (data == null) {
            state.blocking("TMX_LAYER_DATA_MISSING", "Tile layer has no data element.", name);
        } else {
            try {
                gids = decodeLayerData(data, width, height);
            } catch (LayerDataException ex) {
                state.blocking(ex.code, ex.getMessage(), name);
            }
        }

        if (gids != null) {
            for (int i = 0; i < gids.length; i++) {
                int rawGid = gids[i];
                TmxGidSupport.DecodedGid decoded = TmxGidSupport.decode(rawGid);
                int cleanGid = decoded.cleanGid;
                if (decoded.isEmpty()) continue;
                nonEmpty++;
                hasTransformFlags |= TmxGidSupport.hasTransformFlags(rawGid);
                TmxTilesetInfo tileset = resolveTileset(cleanGid, state.tilesets);
                if (tileset == null) {
                    state.blocking("TMX_GID_UNRESOLVED", "Tile layer references a GID that does not resolve to any tileset: " + cleanGid, name);
                }
                int tilesetFirstGid = tileset != null ? tileset.firstGid() : -1;
                int localTileId = tileset != null ? cleanGid - tileset.firstGid() : -1;
                cells.add(new TmxTileCellInfo(
                        i % Math.max(width, 1),
                        i / Math.max(width, 1),
                        rawGid,
                        cleanGid,
                        tilesetFirstGid,
                        localTileId,
                        TmxGidSupport.hasTransformFlags(rawGid),
                        decoded.flipH,
                        decoded.flipV,
                        decoded.flipD,
                        decoded.hex120
                ));
            }
        }

        state.tileLayerCount++;
        state.requiredTiledCells += Math.max(0, width) * (long) Math.max(0, height);
        state.nonEmptyTileCount += nonEmpty;
        ParsedProperties properties = readPropertiesWithPaths(layer, state, "Tile Layer '" + name + "'");
        state.layers.add(new TmxTileLayerInfo(
                name,
                layer.getAttribute("name", layer.getName()),
                visible,
                opacity,
                offsetX,
                offsetY,
                parallaxX,
                parallaxY,
                width,
                height,
                encoding,
                compression,
                nonEmpty,
                hasTransformFlags,
                cells,
                properties.properties(),
                properties.objectReferences()
        ));
        warnIgnoredLayerPresentationAttributes(layer, state, name, opacity);
    }

    private int[] decodeLayerData(XmlReader.Element data, int width, int height) throws LayerDataException {
        String encoding = data.getAttribute("encoding", null);
        String compression = data.getAttribute("compression", null);
        int expected = width * height;

        if (encoding == null || encoding.isBlank()) {
            throw new LayerDataException("TMX_XML_TILE_DATA_UNSUPPORTED", "XML/unencoded tile data is not supported.");
        }

        if ("csv".equals(encoding)) {
            if (compression != null && !compression.isBlank()) {
                throw new LayerDataException("TMX_LAYER_COMPRESSION_UNSUPPORTED", "CSV tile data must not declare compression.");
            }
            return decodeCsv(data.getText(), expected);
        }

        if (!"base64".equals(encoding)) {
            throw new LayerDataException("TMX_LAYER_ENCODING_UNSUPPORTED", "Unsupported tile data encoding: " + encoding);
        }

        if (compression != null && !compression.isBlank()
                && !"gzip".equals(compression)
                && !"zlib".equals(compression)) {
            throw new LayerDataException("TMX_LAYER_COMPRESSION_UNSUPPORTED", "Unsupported tile data compression: " + compression);
        }

        try {
            byte[] bytes = Base64.getMimeDecoder().decode(data.getText() == null ? "" : data.getText());
            if ("gzip".equals(compression)) {
                bytes = readAll(new GZIPInputStream(new ByteArrayInputStream(bytes)));
            } else if ("zlib".equals(compression)) {
                bytes = readAll(new InflaterInputStream(new ByteArrayInputStream(bytes)));
            }
            if (bytes.length < expected * 4) {
                throw new LayerDataException("TMX_LAYER_DATA_MALFORMED", "Tile data has fewer GIDs than expected.");
            }
            int[] gids = new int[expected];
            ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < expected; i++) {
                gids[i] = buffer.getInt();
            }
            return gids;
        } catch (IllegalArgumentException | IOException ex) {
            throw new LayerDataException("TMX_LAYER_DATA_MALFORMED", "Malformed tile data: " + ex.getMessage());
        }
    }

    private int[] decodeCsv(String text, int expected) throws LayerDataException {
        String[] raw = (text == null ? "" : text.trim()).split("\\s*,\\s*");
        if (raw.length != expected) {
            throw new LayerDataException("TMX_LAYER_DATA_MALFORMED", "CSV tile data cell count does not match layer dimensions.");
        }
        int[] gids = new int[expected];
        for (int i = 0; i < raw.length; i++) {
            try {
                gids[i] = (int) Long.parseLong(raw[i].trim());
            } catch (NumberFormatException ex) {
                throw new LayerDataException("TMX_LAYER_DATA_MALFORMED", "CSV tile data contains a non-numeric GID.");
            }
        }
        return gids;
    }

    private static byte[] readAll(java.io.InputStream input) throws IOException {
        try (input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        }
    }

    private static TmxTilesetInfo resolveTileset(int cleanGid, List<TmxTilesetInfo> tilesets) {
        return TmxGidSupport.resolveTileset(
                cleanGid, tilesets, TmxTilesetInfo::firstGid, TmxTilesetInfo::tileCount);
    }

    private static int imageCollectionTileCount(List<TsxTilesetDescriptor.ImageCollectionTile> tiles) {
        int max = 0;
        if (tiles == null) return max;
        for (TsxTilesetDescriptor.ImageCollectionTile tile : tiles) {
            if (tile == null) continue;
            max = Math.max(max, tile.localTileId() + 1);
        }
        return max;
    }

    private static boolean hasPerTileImages(XmlReader.Element tileset) {
        if (tileset == null) return false;
        for (int i = 0; i < tileset.getChildCount(); i++) {
            XmlReader.Element child = tileset.getChild(i);
            if ("tile".equals(child.getName()) && child.getChildByName("image") != null) {
                return true;
            }
        }
        return false;
    }

    private void warnIgnoredLayerPresentationAttributes(XmlReader.Element layer,
                                                        AnalysisState state,
                                                        String location,
                                                        float opacity) {
        if (Math.abs(opacity - 1f) > 0.0001f) {
            state.warning("TMX_LAYER_OPACITY_IGNORED", "Layer opacity differs from 1.0 and may be ignored by the first import scope.", location);
        }
        if (layer.hasAttribute("tintcolor")) {
            state.warning("TMX_LAYER_TINT_IGNORED", "Layer tint color is detected but ignored by preflight.", location);
        }
        if (layer.hasAttribute("blendmode")) {
            state.warning("TMX_LAYER_BLENDMODE_IGNORED", "Layer blend mode is detected but ignored by preflight.", location);
        }
    }

    private static void warnIgnoredProperties(XmlReader.Element element,
                                              Consumer<TmxDiagnostic> diagnostics,
                                              String ownerKind,
                                              String location) {
        if (element == null) {
            return;
        }
        XmlReader.Element properties = element.getChildByName("properties");
        if (properties == null) {
            return;
        }
        for (int i = 0; i < properties.getChildCount(); i++) {
            XmlReader.Element property = properties.getChild(i);
            if (!"property".equals(property.getName())) {
                continue;
            }
            String name = property.getAttribute("name", "<unnamed>");
            String type = property.getAttribute("type", "string");
            diagnostics.accept(new TmxDiagnostic(TmxDiagnosticSeverity.WARNING,
                    isSupportedPropertyType(type) ? "TMX_CUSTOM_PROPERTIES_IGNORED" : "TMX_PROPERTY_TYPE_UNSUPPORTED",
                    "Property '" + name + "' of Tiled type '" + type + "' was ignored: custom properties on "
                            + ownerKind + " are not imported into Pixscape.", location + " / property '" + name + "'"));
        }
    }

    private static int intAttribute(XmlReader.Element element, String name, int defaultValue) {
        try {
            return element.getIntAttribute(name, defaultValue);
        } catch (RuntimeException ex) {
            return defaultValue;
        }
    }

    private static float floatAttribute(XmlReader.Element element, String name, float defaultValue) {
        try {
            return element.getFloatAttribute(name, defaultValue);
        } catch (RuntimeException ex) {
            return defaultValue;
        }
    }

    private List<TsxTilesetDescriptor.ImageCollectionTile> readImageCollectionTiles(XmlReader.Element tileset,
                                                                                    FileHandle declaringFile,
                                                                                    int declaredTileCount,
                                                                                    AnalysisState state) {
        List<TsxTilesetDescriptor.ImageCollectionTile> tiles = new ArrayList<>();
        if (tileset == null) {
            return tiles;
        }

        for (int i = 0; i < tileset.getChildCount(); i++) {
            XmlReader.Element tile = tileset.getChild(i);
            if (!"tile".equals(tile.getName())) continue;

            int localTileId = intAttribute(tile, "id", -1);
            String location = localTileId >= 0 ? "tile " + localTileId : "tile";

            XmlReader.Element image = tile.getChildByName("image");
            if (image == null) continue;

            // Image collections may contain gaps and IDs above tilecount (a count, not a bound).
            if (localTileId < 0) {
                state.blocking(
                        "TMX_IMAGE_COLLECTION_TILE_ID_INVALID",
                        "Image collection tile id is outside the tileset tile range: " + localTileId,
                        location
                );
            }

            String imageSource = image.getAttribute("source", null);
            int imageWidth = intAttribute(image, "width", 0);
            int imageHeight = intAttribute(image, "height", 0);
            FileHandle resolvedImage = imageSource != null ? fileResolver.resolveRelative(declaringFile, imageSource) : null;
            boolean imageExists = resolvedImage != null && resolvedImage.exists() && !resolvedImage.isDirectory();

            if (imageSource == null || imageSource.isBlank()) {
                state.blocking(
                        "TMX_IMAGE_COLLECTION_TILE_IMAGE_MISSING",
                        "missing image collection tile image: " + location,
                        location
                );
                continue;
            }
            if (!imageExists) {
                state.blocking(
                        "TMX_IMAGE_COLLECTION_TILE_IMAGE_MISSING",
                        "missing image collection tile image: " + imageSource,
                        imageSource
                );
                continue;
            }
            if (!StudioFs.isImageFile(imageSource)) {
                state.blocking(
                        "TMX_IMAGE_COLLECTION_TILE_IMAGE_UNSUPPORTED",
                        "Image collection tile image format is not supported: " + imageSource,
                        imageSource
                );
                continue;
            }

            tiles.add(new TsxTilesetDescriptor.ImageCollectionTile(
                    localTileId,
                    resolvedImage,
                    imageSource,
                    imageWidth,
                    imageHeight
            ));
        }

        return tiles;
    }

    private static boolean booleanAttribute(XmlReader.Element element, String name, boolean defaultValue) {
        String value = element.getAttribute(name, null);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if ("1".equals(normalized) || "true".equals(normalized)) {
            return true;
        }
        if ("0".equals(normalized) || "false".equals(normalized)) {
            return false;
        }
        return defaultValue;
    }

    private static String layerName(XmlReader.Element layer, LayerContext context) {
        String rawName = layer.getAttribute("name", layer.getName());
        return context.namePrefix().isBlank() ? rawName : context.namePrefix() + "/" + rawName;
    }

    private static String pathOf(FileHandle file) {
        if (file == null) return null;
        try {
            return file.file().toPath().toAbsolutePath().normalize().toString();
        } catch (RuntimeException ex) {
            return file.path();
        }
    }

    private record LayerContext(String namePrefix,
                                boolean visible,
                                float opacity,
                                float offsetX,
                                float offsetY,
                                float parallaxX,
                                float parallaxY) {
    }

    private static final class AnalysisState {
        private final String sourcePath;
        private TmxMapInfo mapInfo = new TmxMapInfo("", 0, 0, 0, 0, false, new PropertySet(), List.of());
        private final List<TmxTilesetInfo> tilesets = new ArrayList<>();
        private final List<TmxLayerInfo> layers = new ArrayList<>();
        private final List<TmxDiagnostic> diagnostics = new ArrayList<>();
        private final Map<Integer, String> objectIdLocations = new HashMap<>();
        private boolean assetDefinitionScope;
        private TiledPropertyTypes types = TiledPropertyTypes.load(null);
        private int tileLayerCount;
        private long requiredTiledCells;
        private long nonEmptyTileCount;

        private AnalysisState(String sourcePath) {
            this.sourcePath = sourcePath;
        }

        private void blocking(String code, String message, String location) {
            diagnostics.add(new TmxDiagnostic(TmxDiagnosticSeverity.BLOCKING, code, message, location));
        }

        private void warning(String code, String message, String location) {
            diagnostics.add(new TmxDiagnostic(TmxDiagnosticSeverity.WARNING, code, message, location));
        }

        private TmxPreflightReport toReport() {
            return new TmxPreflightReport(
                    sourcePath,
                    mapInfo,
                    tilesets,
                    layers,
                    diagnostics,
                    tileLayerCount,
                    requiredTiledCells,
                    nonEmptyTileCount
            );
        }
    }

    private static final class LayerDataException extends Exception {
        private final String code;

        private LayerDataException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    private record ParsedProperties(PropertySet properties,
                                    List<List<String>> paths,
                                    List<TmxObjectPropertyReference> objectReferences) {
    }

    private static final class InvalidPropertyValueException extends Exception {
    }
}
