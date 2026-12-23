package games.pixscape.studio.service.gameobject;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.gameobject.GameObjectAssetLoader;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.io.StudioFs;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Worker-owned saved inputs. No live document, atlas revision or particle dependency enters the signature. */
final class GameObjectThumbnailInputs {
    final GameObjectAsset asset;
    final AssetMetaDatabase database;
    final String signature;
    final String sourceStamp;
    final Map<String, String> files;
    final Map<String, String[]> frames;
    final Set<Integer> assetIds;

    private GameObjectThumbnailInputs(GameObjectAsset asset, AssetMetaDatabase database, String signature,
                                      String sourceStamp, Map<String, String> files,
                                      Map<String, String[]> frames, Set<Integer> assetIds) {
        this.asset = asset;
        this.database = database;
        this.signature = signature;
        this.sourceStamp = sourceStamp;
        this.files = Map.copyOf(files);
        this.frames = Map.copyOf(frames);
        this.assetIds = Set.copyOf(assetIds);
    }

    static boolean isSupported(GameObjectAsset.GameObjectEntityData data, AssetMetaDatabase database) {
        if (data.assetRef == null || data.meta != null && "particle".equalsIgnoreCase(data.meta.kind)) {
            return false;
        }
        var meta = database.findById(data.assetRef.assetId);
        // An unresolved visual must fail, rather than silently produce a permanently empty preview.
        return meta == null || meta.type() == AssetType.IMAGE || meta.type() == AssetType.TILE
                || meta.type() == AssetType.ANIMATION;
    }

    static final class Reader {
        private String databaseKey;
        private AssetMetaDatabase database;

        GameObjectThumbnailInputs read(FileHandle project, FileHandle source) throws IOException {
            FileHandle metadata = project.child(StudioFs.FILE_ASSETS_JSON);
            String key = metadata.path() + stamp(metadata.file().toPath());
            if (!key.equals(databaseKey)) {
                database = metadata.exists() ? AssetMetaDatabase.load(metadata) : new AssetMetaDatabase();
                databaseKey = key;
            }
            String before = stamp(source.file().toPath());
            byte[] saved = Files.readAllBytes(source.file().toPath());
            GameObjectAsset asset = new GameObjectAssetLoader().fromJson(new String(saved, StandardCharsets.UTF_8));
            if (!before.equals(stamp(source.file().toPath()))) {
                throw new IOException("Game Object changed while reading");
            }
            Map<String, String> files = new LinkedHashMap<>();
            Map<String, String[]> frames = new LinkedHashMap<>();
            Set<Integer> ids = new TreeSet<>();
            StringBuilder description = new StringBuilder(hash(saved));
            for (var data : asset.entities) {
                if (!isSupported(data, database)) {
                    continue;
                }
                int id = data.assetRef.assetId;
                var meta = database.findById(id);
                if (ids.add(id)) {
                    description.append('|').append(id);
                    if (meta == null) {
                        description.append(":missing");
                        continue;
                    }
                    String path = meta.sourceRelPath();
                    description.append(':').append(meta.type()).append(':').append(path);
                    if (path == null || path.isBlank()) {
                        continue;
                    }
                    if (meta instanceof AnimationAssetMeta) {
                        Path directory = project.child(path).file().toPath();
                        String[] paths;
                        if (Files.isDirectory(directory)) {
                            try (var children = Files.list(directory)) {
                                paths = children.filter(Files::isRegularFile)
                                        .filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".png"))
                                        .map(p -> path + "/" + p.getFileName())
                                        .sorted(String.CASE_INSENSITIVE_ORDER).toArray(String[]::new);
                            }
                        } else {
                            paths = new String[0];
                        }
                        frames.put(path, paths);
                        for (String frame : paths) {
                            files.put(frame, stamp(project.child(frame).file().toPath()));
                        }
                    } else {
                        files.put(path, stamp(project.child(path).file().toPath()));
                    }
                }
                if (meta instanceof AnimationAssetMeta animation) {
                    String clipName = data.animation != null ? data.animation.currentClip : animation.currentClip;
                    var clip = animation.clips != null ? animation.clips.get(clipName) : null;
                    description.append(":clip:").append(clipName);
                    if (clip != null) {
                        description.append(':').append(clip.start).append(':').append(clip.end).append(':').append(clip.flipX)
                                .append(':').append(clip.anchorX).append(':').append(clip.anchorY);
                    }
                }
            }
            files.forEach((path, stamp) -> description.append('|').append(path).append(':').append(stamp));
            frames.forEach((path, paths) -> description.append('|').append(path).append(':').append(paths.length));
            return new GameObjectThumbnailInputs(asset, database,
                    hash(description.toString().getBytes(StandardCharsets.UTF_8)), before, files, frames, ids);
        }
    }

    static String stamp(Path file) throws IOException {
        try {
            BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
            return attributes.lastModifiedTime() + ":" + attributes.size() + ":" + attributes.fileKey();
        } catch (java.nio.file.NoSuchFileException missing) {
            return "missing";
        }
    }

    static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
