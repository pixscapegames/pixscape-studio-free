package games.pixscape.studio.service.hud;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.BitmapFont;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;
import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import games.pixscape.studio.service.asset.ImageImportSource;
import games.pixscape.studio.service.asset.ImageImportSource.VerifiedImage;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

/** Studio resolves IDs once. The worker only sees paths and returns immutable evidence, never GL objects. */
public record HudEditSources(Path root, Map<String, Path> regions, Map<Integer, Path> fonts,
                             String skin, String replacement, Map<String, String> assignments) {
    public HudEditSources {
        assignments = Map.copyOf(assignments);
        regions = Map.copyOf(regions);
        fonts = Map.copyOf(fonts);
    }

    private record Stamp(Object key, long length, FileTime modified, String hash) {
        boolean current(Path path) throws IOException {
            var a = Files.readAttributes(path, BasicFileAttributes.class);
            return a.isRegularFile() && Objects.equals(key, a.fileKey()) && length == a.size()
                    && modified.equals(a.lastModifiedTime());
        }
    }

    public record Proof(HudEditSources sources, Map<Path, VerifiedImage> images, Map<Path, Stamp> files) {
        public VerifiedImage image(String region) {
            return images.get(sources.regions.get(region));
        }

        public boolean current() {
            try {
                for (var entry : files.entrySet()) {
                    if (!entry.getValue().current(entry.getKey())) {
                        return false;
                    }
                }
                for (var image : images.values()) {
                    if (!image.current(image.source())) {
                        return false;
                    }
                }
                return true;
            } catch (IOException unavailable) {
                return false;
            }
        }
    }

    public Proof verify(Runnable check) {
        try {
            var batch = new Batch(root.toRealPath(), check);
            for (var entry : regions.entrySet()) {
                batch.image(entry.getValue(), entry.getKey());
            }
            for (var descriptor : fonts.values()) {
                batch.font(descriptor);
            }
            if (skin != null && !skin.isBlank()) {
                batch.skin(root.resolve(skin).normalize());
            }
            if (replacement != null && !replacement.equals(skin)) {
                batch.skin(root.resolve(replacement).normalize());
            }
            return new Proof(this, Map.copyOf(batch.images), Map.copyOf(batch.files));
        } catch (IOException | java.security.NoSuchAlgorithmException | com.badlogic.gdx.utils.GdxRuntimeException invalid) {
            throw new IllegalArgumentException("Invalid HUD source.");
        }
    }

    private static final class Batch {
        final Path root;
        final Runnable check;
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        final Map<Path, VerifiedImage> images = new HashMap<>();
        final Map<Path, Stamp> files = new HashMap<>();

        Batch(Path root, Runnable check) throws java.security.NoSuchAlgorithmException {
            this.root = root;
            this.check = check;
        }

        void inside(Path path) throws IOException {
            check.run();
            if (!path.toRealPath().startsWith(root)) {
                throw new IOException();
            }
        }

        void image(Path path, String name) throws IOException {
            if (!images.containsKey(path)) {
                inside(path);
                images.put(path, ImageImportSource.verifyImage(path, name));
            }
        }

        void descriptor(Path path) throws IOException {
            inside(path);
            var stat = Files.readAttributes(path, BasicFileAttributes.class);
            if (!stat.isRegularFile()) {
                throw new IOException();
            }
            digest.reset();
            try (var stream = Files.newInputStream(path)) {
                byte[] buffer = new byte[16384];
                for (int n; (n = stream.read(buffer)) != -1;) {
                    check.run();
                    digest.update(buffer, 0, n);
                }
            }
            var stamp = new Stamp(stat.fileKey(), stat.size(), stat.lastModifiedTime(),
                    HexFormat.of().formatHex(digest.digest()));
            if (!stamp.current(path)) {
                throw new IOException();
            }
            files.put(path, stamp);
        }

        void font(Path path) throws IOException {
            if (!files.containsKey(path)) {
                descriptor(path);
                var data = new BitmapFont.BitmapFontData(new FileHandle(path.toFile()), false);
                for (String page : data.getImagePaths()) {
                    image(Path.of(page).toAbsolutePath().normalize(), "font");
                }
            }
        }

        void skin(Path path) throws IOException {
            descriptor(path);
            var file = new FileHandle(path.toFile());
            var atlas = file.sibling(file.nameWithoutExtension() + ".atlas");
            if (atlas.exists()) {
                descriptor(atlas.file().toPath());
                for (var page : new TextureAtlasData(atlas, file.parent(), false).getPages()) {
                    image(page.textureFile.file().toPath().normalize(), "skin");
                }
            }
            var json = new JsonReader().parse(file);
            for (JsonValue type : json) {
                if (type.name == null || !type.name.endsWith("BitmapFont")) {
                    continue;
                }
                for (JsonValue entry : type) {
                    var name = entry.getString("file", null);
                    if (name != null) {
                        font(path.resolveSibling(name).normalize());
                    }
                }
            }
        }
    }
}
