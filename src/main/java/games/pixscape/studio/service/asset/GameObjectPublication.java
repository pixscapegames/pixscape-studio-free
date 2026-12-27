package games.pixscape.studio.service.asset;

import games.pixscape.runtime.gameobject.GameObjectAsset;
import games.pixscape.runtime.gameobject.GameObjectAssetId;
import games.pixscape.studio.service.gameobject.GameObjectCatalog;
import games.pixscape.studio.service.gameobject.GameObjectInspection;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.text.Normalizer;
import java.util.Map;
import java.util.Objects;

import static games.pixscape.studio.service.asset.ImageImportSource.*;

/** Worker-only publication of one complete native file. No asset database allocation or replacement. */
public final class GameObjectPublication implements AutoCloseable {
    public record Proof(Path project, Object projectKey, Object directoryKey, String name, String digest,
                        ModelResources resources, Map<String, ModelResources.FileProof> files) {
        private Path folder() {
            return project.resolve(GameObjectAssetId.DIRECTORY);
        }

        public Path target() {
            return folder().resolve(name + GameObjectAsset.EXTENSION);
        }
    }

    private final Proof proof;
    private final Path temporary;
    private final Object key;
    private boolean committed;
    private boolean closed;
    private boolean attempted;

    private static Object directoryIdentity(Path path) throws IOException {
        return GameObjectCatalog.publicationKey(path, directoryKey(path));
    }

    private static Object fileIdentity(Path path) throws IOException {
        return GameObjectCatalog.publicationKey(path, identity(attributes(path)));
    }

    public static void validateName(String value) {
        try {
            ImageImportSource.name(value);
        } catch (Rejected invalid) {
            throw new IllegalArgumentException("Invalid Game Object name.");
        }
        if (value.length() > 120 || !Normalizer.isNormalized(value, Normalizer.Form.NFKC)
                || !GameObjectAssetId.assetName(value).equals(value)) {
            throw new IllegalArgumentException("Ambiguous Game Object name.");
        }
    }

    public static Proof preview(Path project, String name, GameObjectCatalog.Encoded encoded,
                                ModelResources resources) throws IOException {
        validateName(name);
        var root = project.toAbsolutePath().normalize();
        Object key = directoryIdentity(root);
        var dir = root.resolve(GameObjectAssetId.DIRECTORY);
        var folder = Files.notExists(dir, LinkOption.NOFOLLOW_LINKS) ? null : directoryIdentity(dir);
        new GameObjectCatalog(root).requireRoom(name, encoded.bytes().length);
        var model = encoded.model();
        if (model.items().size() + model.joints().size() > 100
                || model.items().stream().mapToInt(item -> item.shapes().size()).sum() > 100) {
            throw new GameObjectInspection.Limit();
        }
        for (var item : model.items()) {
            String label = Objects.toString(item.name(), "");
            if (label.length() > 256 || label.contains("/") || label.contains("\\") || label.contains(":")) {
                throw new IllegalArgumentException("Unsupported entity label.");
            }
        }
        var files = resources.check(root, true);
        return new Proof(root, key, folder, name, digest(encoded.bytes()), resources, files);
    }

    private static void check(Proof proof, byte[] bytes) throws IOException {
        if (!proof.projectKey.equals(directoryIdentity(proof.project))
                || !Objects.equals(proof.directoryKey, Files.notExists(proof.folder(), LinkOption.NOFOLLOW_LINKS)
                        ? null : directoryIdentity(proof.folder()))
                || !proof.digest.equals(digest(bytes))) {
            throw new Rejected("IMPACT_MISMATCH");
        }
        new GameObjectCatalog(proof.project).requireRoom(proof.name, bytes.length);
    }

    public GameObjectPublication(Proof proof, byte[] bytes) throws IOException {
        validateName(proof.name);
        this.proof = proof;
        check(proof, bytes);
        temporary = proof.project.resolve(".gameobject-" + java.util.UUID.randomUUID() + ".tmp");
        var buffer = ByteBuffer.wrap(bytes);
        Object owner = null;
        try (var output = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            owner = fileIdentity(temporary);
            while (buffer.hasRemaining()) {
                output.write(buffer);
            }
            output.force(true);
        } catch (IOException | RuntimeException failure) {
            if (owner != null) {
                remove(owner, digest(java.util.Arrays.copyOf(bytes, buffer.position())));
            }
            throw failure;
        }
        key = owner;
    }

    /** The caller rechecks its document and authorization on the last Studio turn before acquisition. */
    public GameObjectCatalog.Entry publish(Runnable authorize, Runnable claim) throws IOException {
        if (closed || attempted) {
            throw new IllegalStateException("Publication already consumed.");
        }
        attempted = true;
        var payload = bounded(temporary, 4 * 1024 * 1024);
        check(proof, payload);
        if (!proof.files.equals(proof.resources.check(proof.project, false))) {
            throw new Rejected("IMPACT_MISMATCH");
        }
        authorize.run();
        try (var project = GameObjectCatalog.pinDirectory(proof.project)) {
            check(proof, payload);
            if (!proof.files.equals(proof.resources.check(proof.project, false))) {
                throw new Rejected("IMPACT_MISMATCH");
            }
            return acquire(claim);
        }
    }

    private GameObjectCatalog.Entry acquire(Runnable claim) throws IOException {
        Object created = null;
        try {
            if (proof.directoryKey == null) {
                Files.createDirectory(proof.folder());
                created = directoryIdentity(proof.folder());
            }
            try (var folder = GameObjectCatalog.pinDirectory(proof.folder())) {
                Object expected = created == null ? proof.directoryKey : created;
                if (!expected.equals(directoryIdentity(proof.folder()))
                        || !Files.notExists(proof.folder().resolve(proof.name + ".preview.png"), LinkOption.NOFOLLOW_LINKS)) {
                    throw new Rejected("IMPACT_MISMATCH");
                }
                verify(key, proof.digest);
                claim.run();
                // The hard link is the commit point. Never roll back the public name.
                Files.createLink(proof.target(), temporary);
                committed = true;
            }
            if (!Files.isSameFile(temporary, proof.target())) {
                throw new IOException("Model identity changed after acquisition.");
            }
            return new GameObjectCatalog(proof.project).published(proof.name, proof.digest);
        } finally {
            if (!committed && created != null && created.equals(directoryIdentity(proof.folder()))) {
                try {
                    Files.delete(proof.folder());
                } catch (java.nio.file.DirectoryNotEmptyException concurrent) {
                    // Another creator now uses this directory.
                }
            }
        }
    }

    public boolean committed() {
        return committed;
    }

    private void verify(Object owner, String hash) throws IOException {
        if (!proof.projectKey.equals(directoryIdentity(proof.project))
                || !owner.equals(fileIdentity(temporary)) || !matches(temporary, hash)) {
            throw new Rejected("OUTCOME_UNKNOWN");
        }
    }

    private void remove(Object owner, String hash) throws IOException {
        verify(owner, hash);
        Files.delete(temporary);
    }

    @Override
    public void close() throws IOException {
        if (!closed) {
            closed = true;
            remove(key, proof.digest);
        }
    }
}
