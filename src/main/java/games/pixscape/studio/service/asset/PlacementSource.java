package games.pixscape.studio.service.asset;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.Gdx2DPixmap;
import com.badlogic.gdx.utils.GdxRuntimeException;
import games.pixscape.runtime.particle.ParticleEffect;
import games.pixscape.runtime.particle.ParticleEmitter;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.io.StudioFs;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/** Required inputs for a placement. Thumbnail and render lookups remain optional. */
public final class PlacementSource {
    private PlacementSource() {}

    public enum Problem { MISSING, DENIED, IO, INVALID }

    public static final class Failure extends RuntimeException {
        public final Problem problem;
        public final String relative;

        private Failure(Problem problem, String relative, String message, Throwable cause) {
            super(message, cause);
            this.problem = problem;
            this.relative = relative;
        }
    }

    public static Failure unavailable(String relative, Exception cause) {
        if (cause instanceof NoSuchFileException) {
            return new Failure(Problem.MISSING, relative, "The required file or folder is missing.", cause);
        }
        if (cause instanceof AccessDeniedException || cause instanceof SecurityException) {
            return new Failure(Problem.DENIED, relative, "Access to the asset was denied.", cause);
        }
        return new Failure(Problem.IO, relative, "Studio could not read the required asset.", cause);
    }

    public static Failure invalid(String relative, String reason, Throwable cause) {
        return new Failure(Problem.INVALID, relative, reason, cause);
    }

    public static void image(Path project, Path file) {
        String relative = project.relativize(file).toString().replace('\\', '/');
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
        } catch (IOException | SecurityException failure) {
            throw unavailable(relative, failure);
        }
        // Decode separately from file access. Only the decoder can reject the image data.
        try {
            new Gdx2DPixmap(bytes, 0, bytes.length, 0).dispose();
        } catch (IOException invalid) {
            throw invalid(relative, "The image decoder could not read the image data.", invalid);
        }
    }

    private static String particleImagePath(String raw) {
        return StudioFs.DIR_ORIG_IMAGES + "/" + StudioFs.fileNameFromPath(StudioFs.normalizePath(raw));
    }

    /** One placement only. Each emitter path maps to its registered source, or null for a new image. */
    public static Map<String, String> registeredParticleImages(AssetMetaDatabase registry, ParticleEffect effect) {
        var sources = new HashMap<String, String>();
        var aliases = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        for (ParticleEmitter emitter : effect.getEmitters()) {
            if (emitter == null || emitter.getImagePaths() == null) continue;
            for (String raw : emitter.getImagePaths()) {
                if (raw == null || raw.isEmpty() || sources.containsKey(raw)) continue;
                String path = particleImagePath(raw);
                if (registry.sourceOwnerCount(path) != 0) {
                    sources.put(raw, path);
                } else {
                    sources.put(raw, null);
                    if (java.io.File.separatorChar == '\\') aliases.put(path, null);
                }
            }
        }
        // A missing file has no real path. Check all unresolved Windows names in a single
        // pass over the in-memory registry at drop time, never in the render or preview loop.
        if (!aliases.isEmpty()) {
            for (int i = 0; i < registry.size(); i++) {
                String registered = registry.assetAt(i).sourceRelPath();
                if (registered != null) aliases.replace(registered, null, registered);
            }
            sources.replaceAll((raw, exact) -> exact != null ? exact : aliases.get(particleImagePath(raw)));
        }
        return sources;
    }

    public static ParticleEffect effect(FileHandle file, String relative) {
        var effect = new ParticleEffect();
        try (var input = Files.newInputStream(file.file().toPath())) {
            effect.loadEmitters(file);
        } catch (IOException | SecurityException failure) {
            throw unavailable(relative, failure);
        } catch (GdxRuntimeException failure) {
            if (failure.getCause() instanceof IOException io) {
                if (io.getMessage() != null && io.getMessage().startsWith("Missing value:")) {
                    throw invalid(relative, "The particle reader reported a missing value.", failure);
                }
                throw unavailable(relative, io);
            }
            throw failure;
        } catch (RuntimeException failure) {
            // ParticleEmitter wraps field parsing failures in a plain RuntimeException.
            if (failure.getMessage() != null && failure.getMessage().startsWith("Error parsing emitter: ")) {
                if (failure.getCause() instanceof NumberFormatException) {
                    throw invalid(relative, "The particle reader encountered an invalid number.", failure);
                }
                if (failure.getCause() instanceof IllegalArgumentException cause
                        && (unknownValue(cause, ParticleEmitter.SpriteMode.class)
                        || unknownValue(cause, ParticleEmitter.SpawnShape.class)
                        || unknownValue(cause, ParticleEmitter.SpawnEllipseSide.class))) {
                    throw invalid(relative, "The particle reader encountered an unknown emitter option.", failure);
                }
            }
            throw failure;
        }
        if (effect.getEmitters().size == 0) {
            throw invalid(relative, "The effect contains no emitters.", null);
        }
        return effect;
    }

    private static boolean unknownValue(IllegalArgumentException cause, Class<? extends Enum<?>> type) {
        return cause.getMessage() != null
                && cause.getMessage().startsWith("No enum constant " + type.getCanonicalName() + ".");
    }
}
