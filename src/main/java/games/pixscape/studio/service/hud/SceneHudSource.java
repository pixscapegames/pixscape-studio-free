package games.pixscape.studio.service.hud;

import com.badlogic.gdx.files.FileHandle;
import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.hud.HudScreenAssetId;
import games.pixscape.runtime.hud.document.HudDocumentValidator;
import games.pixscape.studio.document.HudScreenEditorDocument;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/** Detached input for checking just the requested Scene HUD, independently of atlas preparation. */
public record SceneHudSource(Path directory, String screenId, long publication) {
    public static SceneHudSource capture(Path directory, String screenId, HudScreenEditorDocument open) {
        String canonical = HudScreenAssetId.normalize(screenId);
        if (open != null) {
            if (!canonical.equals(open.screenId()) || open.editSession().isClosed()
                    || !new HudDocumentValidator().validate(open.document()).isValid()) {
                throw new IllegalArgumentException("Invalid open HUD document.");
            }
            open.asset().validate();
        }
        return new SceneHudSource(directory.toAbsolutePath().normalize(), canonical, open == null ? -1 : open.editSession().publicationGeneration());
    }

    /** Verification is worker-only. No tab, session or graphics resource crosses this boundary. */
    public Proof verify(Runnable check) throws IOException {
        return verified(check).proof();
    }

    public record Verified(Proof proof, HudDocumentPersistenceService.Loaded loaded) {
    }

    /** Keep the exact validated document for installation without a second disk read. */
    public Verified verified(Runnable check) throws IOException {
        check.run();
        Path root = directory.toRealPath();
        Path descriptor = root.resolve(screenId + HudScreenAsset.EXTENSION);
        var persistence = new HudDocumentPersistenceService();
        var snapshot = new Snapshot(root);
        HudScreenAsset asset = persistence.loadAsset(snapshot, screenId);
        check.run();
        var loaded = publication < 0 ? new HudDocumentPersistenceService.Loaded(
                asset, persistence.loadDocument(snapshot, asset)) : null;
        check.run();
        var proof = new Proof(this, root, Map.copyOf(snapshot.files));
        if (!proof.files.containsKey(descriptor) || !proof.current()) {
            throw new IOException("HUD source changed during validation.");
        }
        return new Verified(proof, loaded);
    }

    public record Proof(SceneHudSource source, Path root, Map<Path, Stamp> files) {
        public boolean current() {
            try {
                if (!source.directory.toRealPath().equals(root)) {
                    return false;
                }
                for (var entry : files.entrySet()) {
                    if (!entry.getValue().equals(stamp(root, entry.getKey(), entry.getValue().hash))) {
                        return false;
                    }
                }
                return true;
            } catch (IOException unavailable) {
                return false;
            }
        }
    }

    private record Stamp(Object key, long length, FileTime modified, String hash) {
    }

    private static Stamp stamp(Path root, Path path, String hash) throws IOException {
        if (!path.startsWith(root) || !path.equals(path.toRealPath())) {
            throw new IOException("HUD source outside the project or redirected.");
        }
        var a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!a.isRegularFile()) {
            throw new IOException("HUD source must be a regular file.");
        }
        Object key = java.util.Objects.toString(a.fileKey(), "") + "/" + a.creationTime();
        if (a.fileKey() == null) {
            key = games.pixscape.studio.service.gameobject.GameObjectCatalog.publicationKey(path, key);
        }
        return new Stamp(key, a.size(), a.lastModifiedTime(), hash);
    }

    /** The native loader and the evidence consume exactly the same bytes. */
    static FileHandle confined(Path root) {
        return new Snapshot(root);
    }

    private static final class Snapshot extends FileHandle {
        private final Path root;
        private final Map<Path, Stamp> files;

        Snapshot(Path root) {
            this(root, root, new HashMap<>());
        }

        Snapshot(Path root, Path path, Map<Path, Stamp> files) {
            super(path.toFile());
            this.root = root;
            this.files = files;
        }

        @Override
        public FileHandle child(String name) {
            Path child = file().toPath().resolve(name).normalize();
            if (!child.startsWith(root)) {
                throw new IllegalArgumentException("Invalid HUD source.");
            }
            return new Snapshot(root, child, files);
        }

        @Override
        public boolean exists() {
            try {
                stamp(root, file().toPath(), "");
                return true;
            } catch (IOException missing) {
                return false;
            }
        }

        @Override
        public String readString(String charset) {
            Path path = file().toPath();
            try {
                Stamp before = stamp(root, path, "");
                byte[] bytes;
                try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                    bytes = stream.readAllBytes();
                }
                if (!before.equals(stamp(root, path, ""))) {
                    throw new IOException("HUD source changed.");
                }
                String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                files.put(path, new Stamp(before.key, before.length, before.modified, hash));
                return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            } catch (IOException | NoSuchAlgorithmException failure) {
                throw new IllegalArgumentException("Invalid HUD source.", failure);
            }
        }
    }
}
