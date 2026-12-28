package games.pixscape.studio.service.hud;

import com.badlogic.gdx.utils.Json;
import games.pixscape.runtime.hud.HudScreenAsset;
import games.pixscape.runtime.hud.HudScreenAssetId;
import games.pixscape.runtime.hud.document.HudDocumentCodec;
import games.pixscape.runtime.hud.document.HudDocumentValidator;
import games.pixscape.studio.document.OpenEditorDocument;
import games.pixscape.studio.document.HudScreenEditorDocument;
import games.pixscape.studio.service.gameobject.GameObjectCatalog;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/** Creation only. The descriptor is the visibility boundary, never a replaceable save target. */
public final class HudScreenPublication {
    private static final AtomicBoolean CREATING = new AtomicBoolean();
    private static final String DIRECTORY = HudScreenAssetId.DIRECTORY;

    private HudScreenPublication() {
    }

    public enum Issue {
        NAME_TAKEN, INCOMPLETE_PAIR, SOURCE_CHANGED, PUBLICATION_UNAVAILABLE, VERIFICATION_UNCERTAIN
    }

    public static final class Conflict extends IllegalArgumentException {
        private final Issue issue;

        private Conflict(Issue issue) {
            super(switch (issue) {
                case NAME_TAKEN -> "A HUD screen with that name already exists or is open.";
                case INCOMPLETE_PAIR -> "An incomplete or shared HUD pair occupies this name. Check both files.";
                case SOURCE_CHANGED -> "The project or HUD folder changed during creation.";
                case PUBLICATION_UNAVAILABLE -> "Exclusive HUD creation is unavailable.";
                case VERIFICATION_UNCERTAIN -> "HUD publication could not be verified. Check both files before retrying.";
            });
            this.issue = issue;
        }

        public Issue issue() {
            return issue;
        }
    }

    public record Plan(Path root, Object projectKey, Object folderKey, String name, String json, String descriptor) {
        public String id() {
            return DIRECTORY + "/" + name;
        }

        private Path folder() {
            return root.resolve(DIRECTORY);
        }

        private Path document() {
            return root.resolve(id() + ".json");
        }

        private Path asset() {
            return root.resolve(id() + HudScreenAsset.EXTENSION);
        }
    }

    private static String alias(String value) {
        return Normalizer.normalize(value.replace('\\', '/'), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    public static String simpleName(String name) {
        if (name == null || name.length() > 120 || !name.matches("[\\p{L}\\p{N}_-][\\p{L}\\p{N}_ -]{0,119}") || name.endsWith(" ")
                || !Normalizer.isNormalized(name, Normalizer.Form.NFKC)
                || name.matches("(?i)CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9]")) {
            throw new IllegalArgumentException("Expected a simple HUD name without a path or extension.");
        }
        return name;
    }

    /** Explicit creation is a cold mutation. Inactive documents may outlive both files. */
    public static void checkOpen(String name, Iterable<? extends OpenEditorDocument> documents) {
        String id = alias(DIRECTORY + "/" + name);
        for (var document : documents) {
            if (document instanceof HudScreenEditorDocument hud && (alias(hud.screenId()).equals(id)
                    || alias(hud.asset().documentId).equals(id + ".json"))) {
                throw new Conflict(Issue.NAME_TAKEN);
            }
        }
    }

    static Plan prepare(Path project, String name, boolean strict, Runnable check) throws IOException {
        String id = HudScreenAssetId.normalize(name);
        String local = HudScreenAssetId.assetName(id);
        if (strict) {
            simpleName(name);
        } else if (local.endsWith(".") || alias(local).endsWith(".json") || alias(local).endsWith(HudScreenAsset.EXTENSION)
                || local.matches("(?i)CON|PRN|AUX|NUL|COM[0-9¹²³]|LPT[0-9¹²³]")) {
            throw new IllegalArgumentException("Invalid HUD screen name or extension.");
        }
        var root = project.toAbsolutePath().normalize();
        var key = identity(root, true, strict);
        var folder = root.resolve(DIRECTORY);
        var folderKey = absent(folder) ? null : identity(folder, true, strict);
        var asset = new HudScreenAsset();
        asset.documentId = id + ".json";
        String descriptor = HudDocumentPersistenceService.serializeAsset(asset);
        new Json().fromJson(HudScreenAsset.class, descriptor).validate();
        var codec = new HudDocumentCodec();
        String json = codec.write(HudLayoutAuthoring.newScreenDocument());
        if (!new HudDocumentValidator().validate(codec.read(json)).isValid()) {
            throw new IllegalStateException("Invalid initial HUD layout.");
        }
        var plan = new Plan(root, key, folderKey, local, json, descriptor);
        if (folderKey != null) {
            available(plan, false, check);
        }
        return plan;
    }

    public static Plan preview(Path project, String name, Runnable check) throws IOException {
        return prepare(project, name, true, check);
    }

    private static boolean absent(Path file) {
        return Files.notExists(file, LinkOption.NOFOLLOW_LINKS);
    }

    // Only creation scans descriptors. Discovery stays metadata-only. A missing shared JSON still has an owner.
    private static void available(Plan plan, boolean ownsJson, Runnable check) throws IOException {
        boolean descriptor = !absent(plan.asset());
        boolean json = !absent(plan.document());
        String target = alias(plan.document().getFileName().toString());
        String screen = alias(plan.asset().getFileName().toString());
        var persistence = new HudDocumentPersistenceService();
        try (var files = Files.newDirectoryStream(plan.folder())) {
            for (var file : files) {
                check.run();
                String name = file.getFileName().toString();
                String key = alias(name);
                if (key.equals(screen)) {
                    descriptor = true;
                } else if (key.equals(target)) {
                    if (ownsJson && !file.equals(plan.document())) {
                        throw new Conflict(Issue.INCOMPLETE_PAIR);
                    }
                    json = true;
                } else if (key.endsWith(HudScreenAsset.EXTENSION)) {
                    String other = name.substring(0, name.length() - HudScreenAsset.EXTENSION.length());
                    String id = HudScreenAssetId.normalize(other);
                    if (!file.equals(plan.root.resolve(id + HudScreenAsset.EXTENSION))) {
                        throw new Conflict(Issue.SOURCE_CHANGED);
                    }
                    var asset = persistence.loadAsset(SceneHudSource.confined(plan.root), id);
                    Path referenced = plan.root.resolve(asset.documentId.trim().replace('\\', '/')).normalize();
                    if (alias(referenced.toString()).equals(alias(plan.document().toString()))) {
                        throw new Conflict(Issue.INCOMPLETE_PAIR);
                    }
                }
            }
        }
        if (descriptor || json != ownsJson) {
            throw new Conflict(descriptor && json && !ownsJson ? Issue.NAME_TAKEN : Issue.INCOMPLETE_PAIR);
        }
    }

    private static Object identity(Path file, boolean directory, boolean strict) throws IOException {
        var info = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!(directory ? info.isDirectory() : info.isRegularFile()) || !file.equals(file.toRealPath())) {
            throw new Conflict(Issue.SOURCE_CHANGED);
        }
        Object key = Objects.toString(info.fileKey(), "") + "/" + info.creationTime();
        try {
            if (strict && info.fileKey() == null && java.io.File.separatorChar != '\\') {
                throw new Conflict(Issue.PUBLICATION_UNAVAILABLE);
            }
            return GameObjectCatalog.publicationKey(file, key);
        } catch (IOException unsupported) {
            if (strict) {
                throw unsupported;
            }
            return key;
        }
    }

    private static Closeable pin(Path path, boolean strict) throws IOException {
        try {
            return GameObjectCatalog.pinDirectory(path);
        } catch (IOException unsupported) {
            if (strict) {
                throw unsupported;
            }
            return () -> {};
        }
    }

    private static void requireKey(Path folder, Object expected, boolean strict) throws IOException {
        if (!Objects.equals(expected, identity(folder, true, strict))) {
            throw new Conflict(Issue.SOURCE_CHANGED);
        }
    }

    public static void publish(Plan plan, Runnable authorize, Runnable check) throws IOException {
        publish(plan, true, authorize, check);
    }

    static void publish(Plan plan, boolean strict, Runnable authorize, Runnable check) throws IOException {
        if (!CREATING.compareAndSet(false, true)) {
            throw new Conflict(Issue.PUBLICATION_UNAVAILABLE);
        }
        boolean committed = false;
        try (var project = pin(plan.root, strict)) {
            requireKey(plan.root, plan.projectKey, strict);
            authorize.run();
            if (plan.folderKey == null) {
                Files.createDirectory(plan.folder());
            }
            Object key = plan.folderKey == null ? identity(plan.folder(), true, strict) : plan.folderKey;
            try (var directory = pin(plan.folder(), strict)) {
                requireKey(plan.folder(), key, strict);
                available(plan, false, check);
                try (var json = new Pending(plan.document(), plan.json, strict);
                     var descriptor = new Pending(plan.asset(), plan.descriptor, strict)) {
                    json.stage();
                    descriptor.stage();
                    authorize.run();
                    requireKey(plan.root, plan.projectKey, strict);
                    requireKey(plan.folder(), key, strict);
                    try {
                        check.run();
                        json.link();
                        available(plan, true, check);
                        authorize.run();
                        requireKey(plan.root, plan.projectKey, strict);
                        requireKey(plan.folder(), key, strict);
                        json.verify();
                        check.run();
                        descriptor.link();
                        committed = true;
                    } catch (IOException | RuntimeException failure) {
                        if (committed || descriptor.acquired) {
                            throw new Conflict(Issue.VERIFICATION_UNCERTAIN);
                        }
                        if (json.acquired) {
                            compensate(plan, key, json);
                        }
                        throw failure;
                    }
                    new HudDocumentPersistenceService().load(SceneHudSource.confined(plan.root), plan.id());
                    json.verify();
                    descriptor.verify();
                }
            }
        } catch (IOException | RuntimeException failure) {
            if (committed) {
                throw new Conflict(Issue.VERIFICATION_UNCERTAIN);
            }
            throw failure;
        } finally {
            CREATING.set(false);
        }
    }

    private static void compensate(Plan plan, Object key, Pending json) {
        try {
            requireKey(plan.root, plan.projectKey, json.strict);
            requireKey(plan.folder(), key, json.strict);
            available(plan, true, () -> {});
            json.verify();
            if (!json.linked || !Files.isSameFile(json.target, json.temp)) {
                throw new Conflict(Issue.INCOMPLETE_PAIR);
            }
            Files.delete(json.target);
        } catch (IOException | RuntimeException uncertain) {
            throw new Conflict(Issue.INCOMPLETE_PAIR);
        }
    }

    private static final class Pending implements Closeable {
        private final Path target;
        private final byte[] bytes;
        private final boolean strict;
        private Path temp;
        private Object key;
        private boolean linked;
        private boolean acquired;

        Pending(Path target, String contents, boolean strict) {
            this.target = target;
            this.bytes = contents.getBytes(StandardCharsets.UTF_8);
            this.strict = strict;
        }

        void stage() throws IOException {
            temp = Files.createTempFile(target.getParent(), ".hud-", ".tmp");
            key = identity(temp, false, strict);
            try (var channel = FileChannel.open(temp, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                write(channel);
            }
        }

        private void write(FileChannel channel) throws IOException {
            var buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        }

        void link() throws IOException {
            verify(temp);
            try {
                Files.createLink(target, temp);
                acquired = true;
                linked = true;
            } catch (UnsupportedOperationException | IOException unsupported) {
                if (strict || !absent(target)) {
                    throw new Conflict(Issue.PUBLICATION_UNAVAILABLE);
                }
                // Native menu on volumes without hard links. Acquire the name exclusively even here.
                try (var channel = FileChannel.open(target, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)) {
                    acquired = true;
                    write(channel);
                }
            }
        }

        private void verify(Path path) throws IOException {
            if (!key.equals(identity(path, false, strict)) || !matches(path)) {
                throw new Conflict(Issue.SOURCE_CHANGED);
            }
        }

        private boolean matches(Path path) throws IOException {
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                return Arrays.equals(bytes, input.readNBytes(bytes.length + 1));
            }
        }

        void verify() throws IOException {
            if (linked) {
                verify(target);
                if (!Files.isSameFile(target, temp)) {
                    throw new Conflict(Issue.SOURCE_CHANGED);
                }
            } else if (!matches(target)) {
                throw new Conflict(Issue.SOURCE_CHANGED);
            }
        }

        @Override
        public void close() throws IOException {
            if (key != null && !absent(temp) && key.equals(identity(temp, false, strict))) {
                Files.delete(temp);
            }
        }
    }
}
