package games.pixscape.studio.automation;

import games.pixscape.studio.asset.AssetDisplayInfo;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.configuration.ProjectConfig;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.SceneService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Only enumerate registered drop sources. Recheck issued handles against the live metadata indexes. */
final class StudioImages {
    record Image(int id, String relative, String name) {}

    private final SceneService scenes;
    private final Map<String, Image> issued = new HashMap<>();
    private final Map<Integer, String> refs = new HashMap<>();

    StudioImages(SceneService scenes) {
        this.scenes = scenes;
    }

    void clear() {
        issued.clear();
        refs.clear();
    }

    StudioAutomation.Assets list(StudioAutomation.Page page) {
        var result = new ArrayList<StudioAutomation.Asset>();
        int total = 0;
        for (var meta : scenes.getImageAssetMetas()) {
            Image image = image(meta);
            if (image == null || !page.includes(total++)) {
                continue;
            }
            result.add(new StudioAutomation.Asset(issue(image), image.name));
        }
        return new StudioAutomation.Assets(List.copyOf(result), page.offset(), page.limit(), total);
    }

    private String issue(Image image) {
        String ref = refs.get(image.id());
        if (!image.equals(issued.get(ref))) {
            issued.remove(ref);
            ref = StudioAutomation.reference();
            issued.put(ref, image);
            refs.put(image.id(), ref);
        }
        return ref;
    }

    void describe(int assetId, Map<String, Object> out) {
        var meta = scenes == null ? null : scenes.getAssetMeta(assetId);
        if (meta != null && meta.isUserVisible()) {
            out.put("assetType", meta.type().name());
            String name = AssetDisplayInfo.from(meta).displayName();
            if (name != null) {
                out.put("assetName", SceneInspection.label(name));
            }
            var source = image(meta);
            if (source != null) {
                out.put("assetRef", issue(source));
            }
        }
    }

    Image resolve(String ref) {
        var expected = issued.get(ref);
        StudioAutomation.require(expected != null && expected.equals(image(scenes.getAssetMeta(expected.id))),
                "INVALID_REFERENCE");
        return expected;
    }

    private Image image(AssetMeta meta) {
        if (meta == null || meta.type() != AssetType.IMAGE || !meta.isUserVisible()) {
            return null;
        }
        String source = meta.sourceRelPath();
        String prefix = StudioFs.DIR_ORIG_IMAGES + "/";
        if (source == null || !source.startsWith(prefix) || source.contains("\\") || source.contains(":")
                || !StudioFs.isImageFile(source) || source.toLowerCase(Locale.ROOT).endsWith(StudioFs.EXT_WEBP)
                || scenes.getAssetMetaDatabase().sourceOwnerCount(source) != 1
                || scenes.findAssetMetaBySourceRelPath(source, AssetType.IMAGE) != meta) {
            return null;
        }
        String relative = source.substring(prefix.length());
        try {
            var root = StudioFs.requireStudioProjectDir(ProjectConfig.getInstance()).file().toPath().toRealPath();
            var images = root.resolve(StudioFs.DIR_ORIG_IMAGES);
            var file = images.resolve(relative);
            if (!file.normalize().equals(file) || !file.startsWith(images) || !file.toRealPath().startsWith(images)
                    || !Files.isRegularFile(file) || !Files.isReadable(file)) {
                return null;
            }
            return new Image(meta.id(), relative, AssetDisplayInfo.from(meta).displayName());
        } catch (IOException | InvalidPathException inaccessible) {
            return null;
        }
    }
}
