package games.pixscape.studio.service.asset;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Pixmap;
import games.pixscape.runtime.property.PropertySet;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.asset.TilesetAssetMeta;
import games.pixscape.studio.importer.tmx.TmxTilesetPlan;
import games.pixscape.studio.service.asset.TilesetAssetImportService.TilesetImportResult;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static games.pixscape.studio.service.asset.TilesetReimportService.*;

/** Cold, import-local provenance index. GIDs belong to a map and never identify project assets. */
public final class TmxTilesetReuse {
    private final AssetMetaDatabase catalog;
    private final FileHandle project;
    private final FileHandle output;
    private final Map<Integer, Map<Integer, TileAssetMeta>> tiles = new HashMap<>();
    private final Set<String> ambiguousSources = new HashSet<>();
    private final Set<Map<Integer, String>> ambiguousCollections = new HashSet<>();
    private final Map<String, TilesetAssetMeta> sources = new HashMap<>();
    private final Map<Map<Integer, String>, TilesetAssetMeta> collections = new HashMap<>();

    public TmxTilesetReuse(AssetMetaDatabase catalog, FileHandle project, FileHandle output) {
        this.catalog = catalog;
        this.project = project;
        this.output = output;
        for (int i = 0; i < catalog.size(); i++) {
            if (catalog.assetAt(i) instanceof TileAssetMeta tile) {
                indexTile(tile);
            }
        }
        for (int i = 0; i < catalog.size(); i++) {
            if (catalog.assetAt(i) instanceof TilesetAssetMeta set && set.importSourceUri != null) {
                indexSet(set);
            }
        }
    }

    private void indexTile(TileAssetMeta tile) {
        if (tiles.computeIfAbsent(tile.tilesetId, ignored -> new HashMap<>())
                .putIfAbsent(tile.sheetIndex, tile) != null) {
            throw new IllegalArgumentException("Ambiguous tile ID in tileset #" + tile.tilesetId);
        }
    }

    private void indexSet(TilesetAssetMeta set) {
        FileHandle root = new FileHandle(new File(URI.create(set.importSourceUri)));
        boolean tsx = root.extension().equalsIgnoreCase("tsx");
        if (tsx || "grid".equals(set.importKind)) {
            if (sources.putIfAbsent(set.importSourceUri, set) != null) {
                ambiguousSources.add(set.importSourceUri);
            }
        }
        if ("collection".equals(set.importKind)) {
            var images = new HashMap<Integer, String>();
            for (var tile : tiles.getOrDefault(set.id(), Map.of()).values()) {
                if (tile.importSourceKey == null) {
                    return;
                }
                images.put(tile.sheetIndex, sourceUri((tsx ? root.parent() : root).child(tile.importSourceKey)));
            }
            if (collections.putIfAbsent(images, set) != null) {
                ambiguousCollections.add(images);
            }
        }
    }

    public TilesetImportResult find(TmxTilesetPlan plan) {
        TilesetAssetMeta set = plan.external() ? sources.get(sourceUri(new FileHandle(plan.sourceTsxPath()))) : null;
        var images = new HashMap<Integer, String>();
        if (plan.imageCollection()) {
            for (var tile : plan.imageCollectionTiles()) {
                if (images.put(tile.localTileId(), sourceUri(tile.imageFile())) != null) {
                    throw incompatible(plan);
                }
            }
            if (set == null) {
                if (ambiguousCollections.contains(images)) {
                    throw incompatible(plan);
                }
                set = collections.get(images);
            }
        } else if (set == null) {
            set = sources.get(sourceUri(new FileHandle(plan.resolvedImagePath())));
        }
        if (set == null) {
            return null;
        }
        var members = tiles.getOrDefault(set.id(), Map.of());
        if (ambiguousSources.contains(set.importSourceUri) || set.tileWidth != plan.tileWidth() || set.tileHeight != plan.tileHeight()
                || !set.properties.contentEquals(plan.properties())
                || !(plan.imageCollection() ? "collection" : "grid").equals(set.importKind)) {
            throw incompatible(plan);
        }
        if (plan.imageCollection()) {
            if (members.size() != images.size()) {
                throw incompatible(plan);
            }
            FileHandle root = new FileHandle(new File(URI.create(set.importSourceUri)));
            if (root.extension().equalsIgnoreCase("tsx")) {
                root = root.parent();
            }
            for (var item : plan.imageCollectionTiles()) {
                var tile = members.get(item.localTileId());
                if (tile == null || tile.importSourceKey == null
                        || !sourceUri(root.child(tile.importSourceKey)).equals(images.get(item.localTileId()))) {
                    throw incompatible(plan);
                }
                requireSameImage(item.imageFile(), stored(tile.sourceRelPath()));
                var normal = companion(item.imageFile());
                if (normal.exists() != (tile.normalSourceRelPath != null)) {
                    throw incompatible(plan);
                }
                if (normal.exists()) {
                    requireSameImage(normal, stored(tile.normalSourceRelPath));
                }
            }
        } else {
            checkGrid(plan, set, members);
        }
        var ids = new HashMap<Integer, Integer>();
        var properties = new HashMap<Integer, PropertySet>();
        for (var definition : plan.tileDefinitions()) {
            properties.put(definition.localTileId(), definition.properties());
        }
        for (var tile : members.values()) {
            PropertySet expected = properties.remove(tile.sheetIndex);
            if (expected == null ? !tile.properties.isEmpty() : !tile.properties.contentEquals(expected)) {
                throw incompatible(plan);
            }
            ids.put(tile.sheetIndex, tile.id());
        }
        if (!properties.isEmpty()) {
            throw incompatible(plan);
        }
        return new TilesetImportResult(0, set.id(), set.logicalPath(), ids);
    }

    private void checkGrid(TmxTilesetPlan plan, TilesetAssetMeta set, Map<Integer, TileAssetMeta> members) {
        FileHandle image = new FileHandle(plan.resolvedImagePath());
        requireSameImage(image, stored(set.sourceRelPath()));
        var layout = TilesetSliceLayout.calculate(set.imageWidth, set.imageHeight, plan.tileWidth(),
                plan.tileHeight(), plan.spacing(), plan.margin());
        if (set.spacing != plan.spacing() || set.margin != plan.margin() || layout.columns() != set.columns
                || layout.rows() != set.rows || members.size() != layout.tileCount()) {
            throw incompatible(plan);
        }
        checkSlices(plan, members, layout, image, false);
        checkSlices(plan, members, layout, companion(image), true);
    }

    private void checkSlices(TmxTilesetPlan plan, Map<Integer, TileAssetMeta> members,
                             TilesetSliceLayout.Layout layout, FileHandle source, boolean normal) {
        Pixmap sheet = source.exists() ? new Pixmap(source) : null;
        try {
            if (sheet != null && (sheet.getWidth() != layout.imageWidth() || sheet.getHeight() != layout.imageHeight())) {
                throw incompatible(plan);
            }
            for (int index = 0; index < layout.tileCount(); index++) {
                var tile = members.get(index);
                if (tile == null || !("cell:" + index % layout.columns() + ":" + index / layout.columns())
                        .equals(tile.importSourceKey)) {
                    throw incompatible(plan);
                }
                String path = normal ? tile.normalSourceRelPath : tile.sourceRelPath();
                if ((sheet == null) != (path == null)) {
                    throw incompatible(plan);
                }
                if (sheet == null) {
                    continue;
                }
                var rect = layout.sourceRect(index);
                Pixmap saved = new Pixmap(stored(path));
                try {
                    if (saved.getWidth() != rect.width() || saved.getHeight() != rect.height()) {
                        throw incompatible(plan);
                    }
                    for (int y = 0; y < rect.height(); y++) {
                        for (int x = 0; x < rect.width(); x++) {
                            if (saved.getPixel(x, y) != sheet.getPixel(x + rect.x(), y + rect.y())) {
                                throw incompatible(plan);
                            }
                        }
                    }
                } finally {
                    saved.dispose();
                }
            }
        } finally {
            if (sheet != null) {
                sheet.dispose();
            }
        }
    }

    public void register(TmxTilesetPlan plan, TilesetImportResult result) {
        var set = (TilesetAssetMeta) catalog.findById(result.tilesetAssetId());
        set.properties = plan.properties();
        var properties = new HashMap<Integer, PropertySet>();
        for (var definition : plan.tileDefinitions()) {
            properties.put(definition.localTileId(), definition.properties());
        }
        TilePropertiesImportSupport.apply(catalog, result.localTileAssetIds(), properties);
        if (plan.external()) {
            var file = new FileHandle(plan.sourceTsxPath());
            set.importSourceUri = sourceUri(file);
            for (var item : plan.imageCollectionTiles()) {
                var tile = (TileAssetMeta) catalog.findById(result.localTileAssetIds().get(item.localTileId()));
                tile.importSourceKey = relative(file.parent(), item.imageFile());
            }
        }
        for (int id : result.localTileAssetIds().values()) {
            indexTile((TileAssetMeta) catalog.findById(id));
        }
        indexSet(set);
    }

    private FileHandle stored(String path) {
        return project.child(path).exists() ? project.child(path) : output.child(path);
    }

    public static void requireSameImage(FileHandle source, FileHandle stored) {
        try {
            if (Files.mismatch(source.file().toPath(), stored.file().toPath()) != -1) {
                throw new IllegalArgumentException("Image differs from the project resource: " + source);
            }
        } catch (IOException failure) {
            throw new IllegalArgumentException("Cannot verify image: " + source, failure);
        }
    }

    private static IllegalArgumentException incompatible(TmxTilesetPlan plan) {
        return new IllegalArgumentException("Incompatible tileset data, properties or normals: " + plan.name());
    }
}
