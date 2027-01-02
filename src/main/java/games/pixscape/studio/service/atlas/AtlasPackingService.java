package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;
import com.badlogic.gdx.tools.texturepacker.TexturePacker;
import games.pixscape.runtime.hud.HudTextureProfile;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Source;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Set;

/**
 * Packing policy for prepared WORLD and HUD inputs.
 */
public final class AtlasPackingService {
    private AtlasPackingService() {
    }

    static final WorldAtlasPacker.Format WORLD = new WorldAtlasPacker.Format(2048, 2048, Integer.MAX_VALUE);

    static WorldAtlasPacker worldProducer(String tag) {
        return new WorldAtlasPacker(tag, WORLD);
    }

    /** A tileset is not a scene. With unlimited pages only the bordered size of each tile matters. */
    public static void validateTileColor(Path file, int tileId, Set<WorldAtlasPacker.Key> keys,
                                         int width, int height, boolean sliced) {
        games.pixscape.studio.io.AtomicDirectoryPublication.rejectSymlinks(file);
        WorldAtlasPacker.checkInterrupted();
        var key = WorldAtlasPacker.tileColorKey(file, tileId);
        if (!keys.add(key)) {
            throw new IllegalArgumentException("Duplicate WORLD region: " + key);
        }
        if (!sliced) {
            // Collections can change after confirmation. Decode the acquired bytes with the WORLD reader.
            try {
                var image = WorldAtlasImages.decode(file, java.nio.file.Files.readAllBytes(file));
                if (width > 0 && (width != image.getWidth() || height != image.getHeight())) {
                    throw new IllegalArgumentException("Tile dimensions changed after preparation: " + file);
                }
                width = image.getWidth();
                height = image.getHeight();
            } catch (IOException failure) {
                throw new IllegalArgumentException("Cannot read WORLD tile " + tileId + ": " + file, failure);
            }
        }
        WorldAtlasLayout.bordered(key, width, WORLD.width());
        WorldAtlasLayout.bordered(key, height, WORLD.height());
    }

    public static WorldAtlasPacker.Result packScene(FileHandle project, java.util.Collection<Source> sources,
                                                    FileHandle output, String tag, AtlasPackProgress progress,
                                                    WorldAtlasPacker.Plan previous, Set<Path> changed) {
        if (tag.isBlank() || tag.contains("/") || tag.contains("\\") || tag.contains(":")) {
            throw new IllegalArgumentException("Invalid WORLD atlas name: " + tag);
        }
        games.pixscape.studio.io.AtomicDirectoryPublication.rejectSymlinks(output.file().toPath());
        output.mkdirs();
        var producer = previous == null ? worldProducer(tag) : previous.producer();
        try {
            var root = project.file().toPath().toRealPath();
            var target = new WorldAtlasPacker.Target(output.file().toPath().toRealPath(), source -> {
                var path = root.resolve(source.path());
                games.pixscape.studio.io.AtomicDirectoryPublication.rejectSymlinks(path);
                return path;
            }, progress);
            return producer.pack(sources, changed, previous, target);
        } catch (IOException | RuntimeException failure) {
            throw new IllegalStateException("Cannot pack WORLD scene " + tag + ": " + failure.getMessage(), failure);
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
