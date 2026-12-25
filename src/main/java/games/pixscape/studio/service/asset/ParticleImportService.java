package games.pixscape.studio.service.asset;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.utils.Array;
import games.pixscape.runtime.particle.ParticleEffect;
import games.pixscape.runtime.particle.ParticleEmitter;
import games.pixscape.runtime.particle.ParticleEmitter.IndependentScaledNumericValue;
import games.pixscape.runtime.particle.ParticleEmitter.ScaledNumericValue;
import games.pixscape.runtime.particle.ParticleEmitter.SpawnShape;
import games.pixscape.studio.asset.AssetMeta;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.io.StudioFs;
import games.pixscape.studio.service.asset.ImageImportService.Snapshot;
import games.pixscape.studio.service.asset.ImageImportService.Staged;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static games.pixscape.studio.service.asset.ImageImportSource.*;

/** One native emitter and one existing project PNG. No textures or scene state. */
public final class ParticleImportService {
    private ParticleImportService() {
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new Rejected("INVALID_PARTICLE");
        }
    }

    public record Life(int min, int max) {}

    public record Range(float min, float max) {}

    public record Point(float time, float value) {}

    public record Emitter(boolean continuous, int durationMs, int emissionPerSecond, int maxParticles,
                          Life lifeMs, float spawnWidth, float spawnHeight, Range speed, Range angleDeg,
                          float size, String tint, List<Point> alpha, boolean additive) {
        public Emitter {
            require(durationMs >= 1 && durationMs <= 60_000 && emissionPerSecond >= 1 && emissionPerSecond <= 256
                    && maxParticles >= 1 && maxParticles <= 512 && lifeMs != null && lifeMs.min >= 1
                    && lifeMs.min <= lifeMs.max && lifeMs.max <= 60_000);
            require(spawnWidth >= 0 && spawnWidth <= 4096 && spawnHeight >= 0 && spawnHeight <= 4096
                    && size > 0 && size <= 4096 && speed != null && speed.min >= 0 && speed.min <= speed.max
                    && speed.max <= 4096 && angleDeg != null && angleDeg.min >= -360
                    && angleDeg.min <= angleDeg.max && angleDeg.max <= 360);
            require(tint != null && tint.matches("#[0-9A-Fa-f]{6}"));
            tint = tint.toUpperCase(Locale.ROOT);
            require(alpha != null && alpha.size() >= 2 && alpha.size() <= 8);
            float previous = -1;
            boolean visible = false;
            for (var point : alpha) {
                require(point != null && point.time > previous && point.value >= 0 && point.value <= 1);
                previous = point.time;
                visible |= point.value > 0;
            }
            require(visible && alpha.getFirst().time == 0 && previous == 1);
            alpha = List.copyOf(alpha);
        }

        public boolean saturationLikely() {
            return (long) emissionPerSecond * lifeMs.max > 1000L * maxParticles;
        }
    }

    public record Approval(Path project, Object projectKey, Object effectsKey, Object imagesKey,
                           String catalogHash, String diskHash, String name, int imageId, Image image,
                           Emitter emitter, String effectHash) {}

    public static void validateName(String name) {
        ImageImportSource.name(name);
    }

    // Only the high value is sampled, with constant scaling over the particle's life.
    private static void range(ScaledNumericValue value, float min, float max) {
        value.setActive(true);
        value.setRelative(false);
        value.setLow(0);
        value.setHigh(min, max);
        value.setTimeline(new float[]{0});
        value.setScaling(new float[]{1});
    }

    private static byte[] encode(String name, String file, Emitter spec) throws IOException {
        var emitter = new ParticleEmitter();
        emitter.setName(name);
        emitter.setImagePaths(Array.with(file));
        emitter.setMinParticleCount(0);
        emitter.setMaxParticleCount(spec.maxParticles);
        emitter.setContinuous(spec.continuous);
        emitter.setAdditive(spec.additive);
        emitter.setAligned(false);
        emitter.setAttached(false);
        emitter.setBehind(false);
        emitter.setPremultipliedAlpha(false);
        emitter.getDuration().setLow(spec.durationMs);
        range(emitter.getEmission(), spec.emissionPerSecond, spec.emissionPerSecond);
        range(emitter.getLife(), spec.lifeMs.min, spec.lifeMs.max);
        if (!(emitter.getLife() instanceof IndependentScaledNumericValue life)) {
            throw new Rejected("INVALID_PARTICLE");
        }
        life.setIndependent(true);
        emitter.getSpawnShape().setShape(spec.spawnWidth == 0 && spec.spawnHeight == 0
                ? SpawnShape.point : SpawnShape.square);
        range(emitter.getSpawnWidth(), spec.spawnWidth, spec.spawnWidth);
        range(emitter.getSpawnHeight(), spec.spawnHeight, spec.spawnHeight);
        range(emitter.getVelocity(), spec.speed.min, spec.speed.max);
        range(emitter.getAngle(), spec.angleDeg.min, spec.angleDeg.max);
        range(emitter.getXScale(), spec.size, spec.size);
        emitter.getYScale().setActive(false);
        int rgb = Integer.parseInt(spec.tint.substring(1), 16);
        emitter.getTint().setTimeline(new float[]{0});
        emitter.getTint().setColors(new float[]{(rgb >> 16) / 255f, (rgb >> 8 & 255) / 255f, (rgb & 255) / 255f});
        float[] times = new float[spec.alpha.size()];
        float[] values = new float[times.length];
        for (int i = 0; i < times.length; i++) {
            times[i] = spec.alpha.get(i).time;
            values[i] = spec.alpha.get(i).value;
        }
        var alpha = emitter.getTransparency();
        range(alpha, 1, 1);
        alpha.setTimeline(times);
        alpha.setScaling(values);

        var effect = new ParticleEffect();
        effect.getEmitters().add(emitter);
        var writer = new StringWriter();
        effect.save(writer);
        String serialized = writer.toString();
        byte[] bytes = serialized.getBytes(StandardCharsets.UTF_8);
        var handle = new FileHandle("candidate.p") {
            @Override
            public InputStream read() {
                return new ByteArrayInputStream(bytes);
            }
        };
        var runtime = new ParticleEffect();
        var standard = new com.badlogic.gdx.graphics.g2d.ParticleEffect();
        runtime.loadEmitters(handle);
        standard.loadEmitters(handle);
        // Both readers must preserve all serialized values, including image paths and independent life.
        var first = new StringWriter();
        var second = new StringWriter();
        runtime.save(first);
        standard.save(second);
        require(runtime.getEmitters().size == 1 && standard.getEmitters().size == 1
                && serialized.equals(first.toString()) && serialized.equals(second.toString()));
        return bytes;
    }

    private static void checkResolution(Path project, Path target, String image) {
        // Placement looks beside the effect first. Atlas collection tries the project root first.
        if (!Files.notExists(project.resolve(image), LinkOption.NOFOLLOW_LINKS)
                || !Files.notExists(target.resolveSibling(image), LinkOption.NOFOLLOW_LINKS)) {
            throw new Rejected("INVALID_IMAGE");
        }
    }

    private static void checkVacant(Path target) throws IOException {
        try (var entries = Files.newDirectoryStream(target.getParent())) {
            for (var entry : entries) {
                if (entry.getFileName().toString().equalsIgnoreCase(target.getFileName().toString())) {
                    throw new Rejected("ASSET_EXISTS");
                }
            }
        }
    }

    private record Candidate(Approval approval, Path target, AssetMetaDatabase database, AssetMeta meta,
                             byte[] disk, byte[] bytes) {}

    private static Candidate prepare(ImageImportSource input, Snapshot snapshot, String name, int imageId,
                                     Emitter emitter) throws IOException {
        validateName(name);
        require(emitter != null);
        Path project = snapshot.project();
        input.checkProject(project);
        Object projectKey = directoryKey(project);
        Path effects = project.resolve(StudioFs.DIR_ORIG_EFFECTS);
        Object effectsKey = directoryKey(effects);
        byte[] disk = ImageImportService.catalog(project.resolve(StudioFs.FILE_ASSETS_JSON));
        ImageImportService.validateDisk(disk, snapshot.catalog());
        var db = AssetMetaDatabase.fromSnapshotJson(snapshot.catalog());
        Path png = catalogPng(project, db, imageId, "INVALID_IMAGE");
        String texture = png.getFileName().toString();
        String source = StudioFs.sourceImage(texture);
        require(source.equals(db.findById(imageId).sourceRelPath()) && texture.equals(texture.strip())
                && texture.length() <= 255 && !texture.matches("(?s).*[\\p{Cc}\\p{Zl}\\p{Zp}].*"));
        Object imagesKey = directoryKey(png.getParent());
        String file = name + StudioFs.EXT_PARTICLE;
        Path target = effects.resolve(file);
        String logical = StudioFs.logicalEffect(file);
        String relative = StudioFs.sourceEffect(file);
        for (int i = 0; i < db.size(); i++) {
            var asset = db.assetAt(i);
            if (logical.equalsIgnoreCase(asset.logicalPath()) || relative.equalsIgnoreCase(asset.sourceRelPath())) {
                throw new Rejected("ASSET_EXISTS");
            }
            if (asset.id() != imageId && source.equalsIgnoreCase(asset.sourceRelPath())) {
                throw new Rejected("INVALID_IMAGE");
            }
        }
        checkResolution(project, target, texture);
        checkVacant(target);
        var image = decode(png, texture, source).image();
        require(emitter.size / image.width() > 0);
        byte[] bytes = encode(name, texture, emitter);
        var meta = db.registerIfAbsent(AssetType.PARTICLE, logical, relative, AssetMeta.AssetScope.USER);
        var approval = new Approval(project, projectKey, effectsKey, imagesKey, ImageImportService.hash(snapshot.catalog()),
                disk == null ? "" : digest(disk), name, imageId, image, emitter, digest(bytes));
        return new Candidate(approval, target, db, meta, disk, bytes);
    }

    public static Approval preview(ImageImportSource input, Snapshot snapshot, String name, int imageId,
                                   Emitter emitter) throws IOException {
        return prepare(input, snapshot, name, imageId, emitter).approval;
    }

    public static Staged stage(ImageImportSource input, Snapshot snapshot, Approval approval) throws IOException {
        if (!approval.project.equals(snapshot.project())
                || !approval.catalogHash.equals(ImageImportService.hash(snapshot.catalog()))) {
            throw new Rejected("STALE_IMPORT");
        }
        var candidate = prepare(input, snapshot, approval.name, approval.imageId, approval.emitter);
        if (!approval.equals(candidate.approval)) {
            throw new Rejected("STALE_IMPORT");
        }
        var staged = new Staged(snapshot, approval.projectKey, approval.effectHash, candidate.target,
                candidate.database, candidate.meta, candidate.disk, ImageImportService.catalogBytes(candidate.database)) {
            @Override
            void checkSource() throws IOException {
                super.checkSource();
                input.checkProject(approval.project);
                checkDependency();
                checkVacant(target);
            }

            private void checkDependency() throws IOException {
                Path png = approval.project.resolve(approval.image.name());
                if (!approval.effectsKey.equals(directoryKey(target.getParent()))
                        || !approval.imagesKey.equals(directoryKey(png.getParent()))
                        || !approval.image.fileKey().equals(identity(attributes(png)))
                        || !matches(png, approval.image.hash())) {
                    throw new Rejected("STALE_IMPORT");
                }
                checkResolution(approval.project, target, approval.image.file());
            }

            @Override
            boolean owned() throws IOException {
                checkDependency();
                return super.owned();
            }
        };
        return ImageImportService.stageFile(staged, candidate.bytes);
    }
}
