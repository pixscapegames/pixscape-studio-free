package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;

/**
 * Validates a scene atlas against its detached requirements.
 */
public final class SceneAtlasCoverage {
    private SceneAtlasCoverage() {
    }

    /** The producer has already parsed the descriptor and checked its logical identities. */
    static WorldAtlasPacker.Result validate(SceneAtlasInputService.InputRequest request, WorldAtlasPacker.Result result) {
        var plan = result.plan();
        if (!plan.covers(request.sources())) {
            throw new IllegalStateException("Incomplete WORLD candidate for scene " + request.tag());
        }
        checkFiles(plan, plan.descriptor().getParent());
        return result;
    }

    static void checkFiles(WorldAtlasPacker.Plan plan, Path directory) {
        for (var page : plan.pages().values()) {
            requireFile(directory.resolve(page.getFileName()));
        }
        requireFile(directory.resolve(plan.descriptor().getFileName()));
    }

    private static void requireFile(Path path) {
        if (!path.toFile().isFile() || path.toFile().length() == 0) {
            throw new IllegalStateException("Missing or empty WORLD output: " + path);
        }
    }

    public static boolean covers(FileHandle atlas, List<WorldAtlasPacker.Source> sources) {
        if (sources.isEmpty()) {
            return true;
        }
        var missing = new HashSet<WorldAtlasPacker.Key>();
        for (var source : sources) {
            missing.add(source.key());
        }
        for (var region : new TextureAtlasData(atlas, atlas.parent(), false).getRegions()) {
            missing.remove(new WorldAtlasPacker.Key(region.name, region.index));
        }
        return missing.isEmpty();
    }

    public static boolean matches(TextureAtlasData data, List<WorldAtlasPacker.Source> sources) {
        var keys = new HashSet<WorldAtlasPacker.Key>();
        keys.add(new WorldAtlasPacker.Key(games.pixscape.studio.helper.InternalAssets.WHITE_PIXEL_REGION, -1));
        for (var source : sources) {
            if (!keys.add(source.key())) {
                throw new IllegalArgumentException("Conflicting WORLD sources for " + source.key());
            }
        }
        for (var region : data.getRegions()) {
            if (!keys.remove(new WorldAtlasPacker.Key(region.name, region.index))) {
                return false;
            }
        }
        return keys.isEmpty() && data.getPages().size > 0;
    }
}
