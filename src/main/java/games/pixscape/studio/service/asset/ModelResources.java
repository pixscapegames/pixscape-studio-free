package games.pixscape.studio.service.asset;

import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetDisplayInfo;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.gameobject.GameObjectInspection;
import games.pixscape.studio.service.gameobject.GameObjectModel;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Authored dependencies only. The worker receives no database or mutable metadata. */
public record ModelResources(String tag, List<Source> sources) {
    public record Source(int id, String label, String path, int frames, String animation) {}
    public record FileProof(String hash, Object identity) {}

    public static ModelResources capture(AssetMetaDatabase db, GameObjectModel model, String tag) {
        var ids = new java.util.LinkedHashSet<Integer>();
        for (var item : model.items()) {
            ids.addAll(item.resources());
        }
        if (ids.size() > 100) {
            throw new GameObjectInspection.Limit();
        }
        var result = new ArrayList<Source>();
        for (int id : ids) {
            var meta = db.findById(id);
            if (meta == null || db.sourceOwnerCount(meta.sourceRelPath()) != 1
                    || db.findUniqueBySourceRelPath(meta.sourceRelPath(), meta.type()) != meta) {
                throw new IllegalArgumentException("Unresolved dependency.");
            }
            String label = AssetDisplayInfo.from(meta).displayName();
            if (label == null || label.length() > 256) {
                throw new GameObjectInspection.Limit();
            }
            String path = meta.sourceRelPath();
            if (meta instanceof AnimationAssetMeta animation && path.startsWith(StudioFs.DIR_ORIG_ANIMATIONS + "/")) {
                StudioAnimationAssets.validate(animation);
                if (animation.frameCount < 1 || animation.frameCount > 4096) {
                    throw new GameObjectInspection.Limit();
                }
                result.add(new Source(id, label, path, animation.frameCount,
                        new com.badlogic.gdx.utils.Json().toJson(StudioAnimationAssets.toRuntimeData(animation))));
            } else if (meta.type() == AssetType.IMAGE && path.startsWith(StudioFs.DIR_ORIG_IMAGES + "/")
                    && path.toLowerCase(Locale.ROOT).matches(".+\\.(png|jpe?g)")) {
                result.add(new Source(id, label, path, 0, ""));
            } else {
                throw new IllegalArgumentException("Invalid dependency.");
            }
        }
        return new ModelResources(tag, List.copyOf(result));
    }

    private static Path resolve(Path root, String relative) throws IOException {
        var path = root;
        for (String part : relative.split("/", -1)) {
            if (part.isBlank() || part.equals(".") || part.equals("..") || part.contains("\\") || part.contains(":")) {
                throw new IOException("Indirect dependency.");
            }
            path = path.resolve(part);
            if (Files.isSymbolicLink(path) || !path.equals(path.toRealPath())) {
                throw new IOException("Indirect dependency.");
            }
        }
        return path;
    }

    /** Decode off Studio. The final publication fence checks the same file set and hashes without decoding. */
    public Map<String, FileProof> check(Path project, boolean decode) throws IOException {
        Path root = project.toRealPath();
        var result = new HashMap<String, FileProof>();
        long remaining = 32L * 1024 * 1024;
        for (var source : sources) {
            var files = new ArrayList<Path>();
            Path asset = resolve(root, source.path);
            if (source.frames > 0) {
                var names = new HashSet<String>();
                int count = 0;
                try (var frames = Files.newDirectoryStream(asset)) {
                    for (var frame : frames) {
                        if (++count > 4096) {
                            throw new GameObjectInspection.Limit();
                        }
                        String name = frame.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (name.endsWith(".png")) {
                            if (!names.add(name)) {
                                throw new IOException("Ambiguous frame.");
                            }
                            files.add(frame);
                        }
                    }
                }
                if (files.size() != source.frames) {
                    throw new IOException("Missing frame.");
                }
            } else {
                files.add(asset);
            }
            for (var file : files) {
                var stat = ImageImportSource.attributes(file);
                remaining -= stat.size();
                if (remaining < 0 || result.size() >= 4096) {
                    throw new GameObjectInspection.Limit();
                }
                String name = file.getFileName().toString();
                String hash = decode ? ImageImportSource.decode(file, name, source.label).image().hash()
                        : ImageImportSource.digest(ImageImportSource.bounded(file, (int) stat.size()));
                result.put(root.relativize(file).toString(), new FileProof(hash, ImageImportSource.identity(stat)));
            }
        }
        return Map.copyOf(result);
    }
}
