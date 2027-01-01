package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;
import com.badlogic.gdx.tools.texturepacker.TexturePacker;
import games.pixscape.runtime.hud.HudTextureProfile;
import games.pixscape.runtime.service.NormalMapAtlas;
import games.pixscape.studio.helper.InternalAssets;
import games.pixscape.studio.service.ProjectFileCleanupService;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Key;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Source;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Set;

/**
 * Packing policy for prepared WORLD and HUD inputs.
 */
public final class AtlasPackingService {
    private AtlasPackingService() {
    }

    public static void packScene(FileHandle inputDir, FileHandle outputDir, String atlasName) {
        packScene(inputDir, outputDir, atlasName, null);
    }

    static void packScene(FileHandle inputDir, FileHandle outputDir, String atlasName, AtlasPackProgress progress) {
        packScene(SceneAtlasCoverage.snapshot(inputDir), outputDir, atlasName, progress, null, Set.of());
    }

    static WorldAtlasPacker worldProducer(String tag) {
        return new WorldAtlasPacker(tag, new WorldAtlasPacker.Format(2048, 2048, Integer.MAX_VALUE));
    }

    static Source colorSource(String name) {
        return new Source(SceneAtlasCoverage.InputFile.key(name), Path.of(name), null);
    }

    static Source normalSource(int id) {
        return new Source(new Key(NormalMapAtlas.PREFIX + id, -1),
                Path.of(NormalMapAtlas.PREFIX + "normal__a" + id + ".png"), null);
    }

    static WorldAtlasPacker.Result packScene(SceneAtlasCoverage.InputSnapshot input, FileHandle output,
                                             String tag, AtlasPackProgress progress,
                                             WorldAtlasPacker.Plan previous, Set<Path> changed) {
        if (tag.isBlank() || tag.contains("/") || tag.contains("\\") || tag.contains(":")) {
            throw new IllegalArgumentException("Invalid WORLD atlas name: " + tag);
        }
        var sources = new ArrayList<Source>();
        var colors = input.directory();
        for (var file : input.files()) {
            if (file.relativePath().startsWith(NormalMapAtlas.PREFIX)) {
                throw new IllegalArgumentException("Reserved normal path: " + file.relativePath());
            }
            if (!file.relativePath().equals(InternalAssets.WHITE_PIXEL_REGION + ".png")) {
                sources.add(colorSource(file.relativePath()));
            }
        }
        var normals = NormalAtlasPackingService.input(colors);
        var manifest = normals.child("sources.tsv");
        if (manifest.exists()) {
            for (String line : manifest.readString("UTF-8").lines().toList()) {
                if (!line.isBlank()) {
                    String[] pair = line.split("\t", 2);
                    int id = Integer.parseInt(pair[0]);
                    if (pair.length != 2 || !input.containsColor(pair[1])
                            || !pair[1].toLowerCase(java.util.Locale.ROOT).endsWith("__a" + id + ".png")) {
                        throw new IllegalArgumentException("Invalid WORLD normal/color pair: " + line);
                    }
                    sources.add(normalSource(id));
                }
            }
        }
        games.pixscape.studio.io.AtomicDirectoryPublication.rejectSymlinks(output.file().toPath());
        // Isolated export candidates may already contain the copied color set.
        for (FileHandle file : output.list()) {
            if (!file.isDirectory() && ProjectFileCleanupService.isSceneAtlasFile(tag, file.name()) && !file.delete()) {
                throw new IllegalStateException("Cannot replace scene atlas file " + file);
            }
        }
        output.mkdirs();
        var producer = previous == null ? worldProducer(tag)
                : previous.producer();
        try {
            var target = new WorldAtlasPacker.Target(output.file().toPath().toRealPath(),
                    source -> NormalMapAtlas.isEmbedded(source.key().name())
                            ? normals.file().toPath().resolve(source.path().getFileName())
                            : colors.file().toPath().resolve(source.path()), progress);
            return producer.pack(sources, changed, previous, target);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot pack WORLD atlas " + tag, failure);
        }
    }

    public static void packHud(FileHandle inputDir, FileHandle outputDir, String atlasName,
                               HudTextureProfile profile) {
        TexturePacker.process(hudSettings(profile), inputDir.path(), outputDir.path(), atlasName);
    }

    static TexturePacker.Settings hudSettings(HudTextureProfile profile) {
        TexturePacker.Settings settings = fixedPageSettings();
        settings.maxWidth = profile.pageWidth();
        settings.maxHeight = profile.pageHeight();
        settings.minWidth = profile.pageWidth();
        settings.minHeight = profile.pageHeight();
        settings.filterMin = profile.minFilter();
        settings.filterMag = profile.magFilter();
        settings.wrapX = profile.uWrap();
        settings.wrapY = profile.vWrap();
        settings.format = profile.outputFormat();
        return settings;
    }

    /**
     * Shared GL-free validation, independent of membership or logical region identity.
     */
    public static void validateHudPages(TextureAtlasData data, HudTextureProfile profile) {
        if (data.getPages().size == 0) throw new IllegalStateException("HUD atlas has no pages.");
        for (TextureAtlasData.Page page : data.getPages()) {
            if (page.textureFile == null || !page.textureFile.exists() || page.textureFile.length() <= 0)
                throw new IllegalStateException("HUD atlas page file is missing or empty.");
            if ((int) page.width != profile.pageWidth() || (int) page.height != profile.pageHeight())
                throw new IllegalStateException("HUD atlas page does not match profile dimensions.");
            if (page.minFilter != profile.minFilter() || page.magFilter != profile.magFilter()
                    || page.uWrap != profile.uWrap() || page.vWrap != profile.vWrap()
                    || page.useMipMaps != profile.useMipMaps())
                throw new IllegalStateException("HUD atlas page does not match profile sampler policy.");
            try {
                var image = javax.imageio.ImageIO.read(page.textureFile.file());
                if (image == null || image.getWidth() != profile.pageWidth() || image.getHeight() != profile.pageHeight())
                    throw new IllegalStateException("HUD atlas page pixels do not match profile dimensions.");
            } catch (IOException failure) {
                throw new IllegalStateException("Invalid HUD atlas page pixels", failure);
            }
        }
    }

    private static TexturePacker.Settings fixedPageSettings() {
        TexturePacker.Settings settings = new TexturePacker.Settings();
        settings.maxWidth = 2048;
        settings.maxHeight = 2048;
        settings.minWidth = 2048;
        settings.minHeight = 2048;
        settings.duplicatePadding = true;
        settings.edgePadding = true;
        settings.combineSubdirectories = true;
        settings.silent = true;
        return settings;
    }
}
