package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Validates a scene atlas against a stable snapshot of its input files.
 */
public final class SceneAtlasCoverage {
    private SceneAtlasCoverage() {
    }

    public record FileStamp(String path, long length, long modified) {
        static FileStamp of(FileHandle file) {
            return file.exists() && !file.isDirectory()
                    ? new FileStamp(file.path(), file.length(), file.lastModified()) : null;
        }
    }

    public record InputFile(String relativePath, FileStamp stamp) {
        public static WorldAtlasPacker.Key key(String relativePath) {
            String name = relativePath.substring(0, relativePath.length() - 4);
            int index = -1;
            int separator = name.lastIndexOf('_');
            if (separator >= 0 && separator + 1 < name.length()) {
                String suffix = name.substring(separator + 1);
                if (suffix.matches("[0-9]+")) {
                    index = Integer.parseInt(suffix);
                    name = name.substring(0, separator);
                }
            }
            return new WorldAtlasPacker.Key(name, index);
        }
    }

    public record InputSnapshot(FileHandle directory, List<InputFile> files, List<FileStamp> normalFiles) {
        public InputSnapshot(FileHandle directory, List<InputFile> files) {
            this(directory, files, List.of());
        }

        boolean containsColor(String name) {
            return java.util.Collections.binarySearch(files, new InputFile(name, null),
                    java.util.Comparator.comparing(InputFile::relativePath)) >= 0;
        }

        public boolean sameFiles(InputSnapshot other) {
            return other != null && files.equals(other.files) && normalFiles.equals(other.normalFiles);
        }
    }

    /**
     * Region coverage and file stamps from one successful descriptor parse.
     */
    public record Validation(InputSnapshot input, FileStamp atlas, List<FileStamp> pages, WorldAtlasPacker.Result packing) {
        public Validation(InputSnapshot input, FileStamp atlas, List<FileStamp> pages) {
            this(input, atlas, pages, null);
        }

        public boolean stillCurrent(InputSnapshot currentInput, FileHandle currentAtlas) {
            if (!input.sameFiles(currentInput) || !atlas.equals(FileStamp.of(currentAtlas))) return false;
            for (FileStamp page : pages) {
                if (!page.equals(FileStamp.of(new FileHandle(page.path())))) return false;
            }
            return true;
        }

        public Validation at(FileHandle newAtlas) {
            List<FileStamp> copiedPages = new ArrayList<>(pages.size());
            for (FileStamp page : pages) {
                FileStamp copied = FileStamp.of(newAtlas.parent().child(new FileHandle(page.path()).name()));
                if (copied == null || copied.length() <= 0) {
                    throw new IllegalStateException("Published atlas page is missing: " + page.path());
                }
                copiedPages.add(copied);
            }
            FileStamp descriptor = FileStamp.of(newAtlas);
            if (descriptor == null || descriptor.length() <= 0) {
                throw new IllegalStateException("Published atlas descriptor is missing: " + newAtlas.path());
            }
            return new Validation(input, descriptor, copiedPages);
        }
    }

    public static InputSnapshot snapshot(FileHandle inputDir) {
        if (inputDir == null || !inputDir.exists() || !inputDir.isDirectory()) {
            throw new IllegalStateException("Scene atlas input directory is missing: "
                    + (inputDir == null ? "null" : inputDir.path()));
        }
        List<InputFile> files = new ArrayList<>();
        collect(inputDir, "", files);
        files.sort((a, b) -> a.relativePath().compareTo(b.relativePath()));
        List<FileStamp> normalFiles = new ArrayList<>();
        FileHandle normalDir = NormalAtlasPackingService.input(inputDir);
        if (normalDir.exists())
            for (FileHandle file : normalDir.list()) if (!file.isDirectory()) normalFiles.add(FileStamp.of(file));
        normalFiles.sort((a, b) -> a.path().compareTo(b.path()));
        return new InputSnapshot(inputDir, List.copyOf(files), List.copyOf(normalFiles));
    }

    private static void collect(FileHandle directory, String prefix, List<InputFile> files) {
        for (FileHandle child : directory.list()) {
            if (child.isDirectory()) collect(child, prefix + child.name() + '/', files);
            else if (child.extension().equalsIgnoreCase("png")) {
                files.add(new InputFile(prefix + child.name(), FileStamp.of(child)));
            }
        }
    }

    public static boolean coversInput(FileHandle inputDir, FileHandle atlasFile) {
        try {
            validate(snapshot(inputDir), atlasFile);
            return true;
        } catch (RuntimeException invalidAtlas) {
            return false;
        }
    }

    public static Validation validate(InputSnapshot input, FileHandle atlasFile) {
        FileStamp descriptor = FileStamp.of(atlasFile);
        if (descriptor == null || descriptor.length() <= 0) {
            throw new IllegalStateException("Scene atlas descriptor is missing: " + atlasFile.path());
        }
        TextureAtlasData data = new TextureAtlasData(atlasFile, atlasFile.parent(), false);
        List<FileStamp> pages = new ArrayList<>();
        for (TextureAtlasData.Page page : data.getPages()) {
            FileStamp stamp = FileStamp.of(page.textureFile);
            if (stamp == null || stamp.length() <= 0) {
                throw new IllegalStateException("Scene atlas page is missing: " + page.textureFile.path());
            }
            pages.add(stamp);
        }
        if (pages.isEmpty()) throw new IllegalStateException("Scene atlas has no pages: " + atlasFile.path());
        FileHandle normalDescriptor = atlasFile.sibling(atlasFile.nameWithoutExtension() + games.pixscape.runtime.service.NormalMapAtlas.SUFFIX + ".atlas");
        Set<Integer> packedNormals = new HashSet<>();
        if (normalDescriptor.exists()) {
            pages.add(FileStamp.of(normalDescriptor));
            TextureAtlasData normals = new TextureAtlasData(normalDescriptor, normalDescriptor.parent(), false);
            for (TextureAtlasData.Region region : normals.getRegions()) {
                int marker = region.name.lastIndexOf("__a");
                if (marker < 0 || !packedNormals.add(Integer.parseInt(region.name.substring(marker + 3))))
                    throw new IllegalStateException("Invalid or duplicate normal identity: " + region.name);
            }
            for (TextureAtlasData.Page page : normals.getPages()) {
                FileStamp stamp = FileStamp.of(page.textureFile);
                if (stamp == null || stamp.length() <= 0)
                    throw new IllegalStateException("Normal atlas page is missing: " + page.textureFile);
                pages.add(stamp);
            }
        }
        Set<String> packed = new HashSet<>();
        Set<Integer> colorIds = new HashSet<>();
        for (TextureAtlasData.Region region : data.getRegions()) {
            if (games.pixscape.runtime.service.NormalMapAtlas.isEmbedded(region.name)) {
                if (!packedNormals.add(Integer.parseInt(region.name.substring(games.pixscape.runtime.service.NormalMapAtlas.PREFIX.length()))))
                    throw new IllegalStateException("Duplicate normal identity: " + region.name);
                continue;
            }
            packed.add(key(region.name, region.index));
            int marker = region.name.lastIndexOf("__a");
            if (marker >= 0) colorIds.add(Integer.parseInt(region.name.substring(marker + 3)));
        }
        FileHandle normalManifest = NormalAtlasPackingService.input(input.directory()).child("sources.tsv");
        if (normalManifest.exists()) for (String line : normalManifest.readString("UTF-8").split("\n")) {
            if (line.isBlank()) continue;
            int id = Integer.parseInt(line.split("\t", 2)[0]);
            if (colorIds.contains(id) && !packedNormals.contains(id))
                throw new IllegalStateException("Scene atlas omits declared normal: asset " + id);
        }
        for (InputFile inputFile : input.files()) {
            String relative = inputFile.relativePath();
            var region = InputFile.key(relative);
            if (!packed.contains(key(region.name(), region.index()))
                    && !isFullyTransparent(input.directory().child(relative))) {
                throw new IllegalStateException("Scene atlas omits input region '" + relative
                        + "': " + atlasFile.path());
            }
        }
        return new Validation(input, descriptor, List.copyOf(pages));
    }

    private static String key(String name, int index) {
        return name + '#' + index;
    }

    static boolean isFullyTransparent(FileHandle imageFile) {
        try {
            BufferedImage image = ImageIO.read(imageFile.file());
            if (image == null || !image.getColorModel().hasAlpha()) return false;
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    if ((image.getRGB(x, y) >>> 24) != 0) return false;
                }
            }
            return true;
        } catch (IOException unreadable) {
            return false;
        }
    }
}
