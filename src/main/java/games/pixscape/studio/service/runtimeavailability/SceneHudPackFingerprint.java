package games.pixscape.studio.service.runtimeavailability;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.GdxRuntimeException;
import games.pixscape.runtime.hud.HudTextureProfile;
import games.pixscape.studio.io.AtomicDirectoryPublication;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * Physical pack identity. Authored layout, Skin styles, and provenance do not affect these inputs.
 */
final class SceneHudPackFingerprint {
    private SceneHudPackFingerprint() {
    }

    // Session shortcut only. Explicit reimports always require a fresh content comparison.
    record Version(Object file, FileTime modified, long size) {
        static Version of(FileHandle file) {
            var path = file.file().toPath();
            AtomicDirectoryPublication.rejectSymlinks(path);
            try {
                var attributes = Files.readAttributes(path, BasicFileAttributes.class);
                return new Version(attributes.fileKey(), attributes.lastModifiedTime(), attributes.size());
            } catch (NoSuchFileException missing) {
                return null;
            } catch (IOException failure) {
                throw new GdxRuntimeException("Cannot inspect Scene HUD file " + path, failure);
            }
        }
    }

    private record Input(SceneHudPackInputPlan.AtlasKey key, SceneHudPackInputPlan.MaterialKind kind,
                         String source, SceneHudPackInputPlan.AtlasRegionMetadata region) {
    }

    record Inputs(List<Input> entries, List<SceneHudPackInputPlan.BitmapFontProjection> fonts,
                  Map<String, Version> sources) {
        static Inputs of(FileHandle root, SceneHudPackInputPlan plan) {
            var sources = new HashMap<String, Version>();
            var entries = new ArrayList<Input>();
            for (var entry : plan.entries()) {
                entries.add(new Input(entry.key(), entry.materialKind(), entry.sourcePath(), entry.atlasRegion()));
                if (entry.sourcePath() != null) {
                    sources.computeIfAbsent(entry.sourcePath(), path -> Version.of(root.child(path)));
                }
            }
            return new Inputs(entries, plan.bitmapFonts(), sources);
        }
    }

    static String of(FileHandle project, SceneHudPackInputPlan plan) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            HudTextureProfile profile = HudTextureProfile.forId(HudTextureProfile.DEFAULT_ID);
            add(digest, "scene-hud-physical-v1;fixed-page;duplicate-padding;edge-padding;combine-subdirectories");
            add(digest, profile.id());
            add(digest, profile.pageWidth());
            add(digest, profile.pageHeight());
            add(digest, profile.minFilter().name());
            add(digest, profile.magFilter().name());
            add(digest, profile.uWrap().name());
            add(digest, profile.vWrap().name());
            add(digest, profile.useMipMaps() ? 1 : 0);
            add(digest, profile.outputFormat().name());
            Map<String, byte[]> sourceBytes = new HashMap<>();
            // The materializer also uses this canonical order for its entry names.
            for (var entry : plan.entries()) {
                add(digest, entry.key().name());
                add(digest, entry.key().index());
                add(digest, entry.materialKind().name());
                if (entry.sourcePath() != null) {
                    byte[] bytes = sourceBytes.get(entry.sourcePath());
                    if (bytes == null) {
                        bytes = SceneHudBuildStamp.read(project, entry.sourcePath());
                        sourceBytes.put(entry.sourcePath(), bytes);
                    }
                    add(digest, bytes);
                }
                var region = entry.atlasRegion();
                if (region != null) {
                    add(digest, region.sourcePageName());
                    add(digest, region.pagePremultipliedAlpha() ? 1 : 0);
                    add(digest, region.left());
                    add(digest, region.top());
                    add(digest, region.width());
                    add(digest, region.height());
                    add(digest, region.degrees());
                    add(digest, region.rotate() ? 1 : 0);
                    add(digest, region.flip() ? 1 : 0);
                    add(digest, region.originalWidth());
                    add(digest, region.originalHeight());
                    add(digest, Float.floatToIntBits(region.offsetX()));
                    add(digest, Float.floatToIntBits(region.offsetY()));
                    for (var value : new TreeMap<>(region.values()).entrySet()) {
                        add(digest, value.getKey());
                        add(digest, value.getValue().size());
                        for (int number : value.getValue()) add(digest, number);
                    }
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("Unable to fingerprint Scene HUD pack inputs", failure);
        }
    }

    private static void add(MessageDigest digest, String value) {
        add(digest, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void add(MessageDigest digest, int value) {
        add(digest, ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
    }

    private static void add(MessageDigest digest, byte[] value) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value.length).array());
        digest.update(value);
    }
}
