package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import com.badlogic.gdx.graphics.g2d.TextureAtlas.TextureAtlasData;
import com.badlogic.gdx.graphics.glutils.FileTextureData;
import games.pixscape.runtime.service.NormalMapAtlas;
import games.pixscape.studio.asset.AnimationAssetMeta;
import games.pixscape.studio.asset.AssetMeta.AssetScope;
import games.pixscape.studio.asset.AssetMetaDatabase;
import games.pixscape.studio.asset.AssetType;
import games.pixscape.studio.asset.TileAssetMeta;
import games.pixscape.studio.helper.InternalAssets;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Detached WORLD producer. Only the returned plan commits the new set to its caller. */
public final class WorldAtlasPacker {
    private static final Pattern INDEX = Pattern.compile("(.+)_([0-9]+)");
    private static final Pattern ASSET = Pattern.compile(".*__a([0-9]+)");
    private static final Source WHITE = new Source(new Key(InternalAssets.WHITE_PIXEL_REGION, -1), Path.of(InternalAssets.WHITE_PIXEL_FILE), null);

    public record Format(int width, int height, int maxPages) {
        public Format {
            if (width < 3 || height < 3 || (long) width * height > Integer.MAX_VALUE / 4 || maxPages < 1) {
                throw new IllegalArgumentException("Invalid WORLD page dimensions or layer limit");
            }
        }
    }

    public record Key(String name, int index) implements Comparable<Key> {
        public Key {
            if (name.isBlank() || !name.equals(name.strip()) || name.contains(":") || name.contains("\n")
                    || name.contains("\r") || index < -1) {
                throw new IllegalArgumentException("Invalid WORLD region " + name + " index " + index);
            }
        }

        @Override
        public int compareTo(Key other) {
            int names = name.compareTo(other.name);
            return names == 0 ? Integer.compare(index, other.index) : names;
        }
    }

    /** Source pixels in authored top-left coordinates. A null cut means the entire original. */
    public record Cut(int x, int y, int width, int height) {
    }

    public record Source(Key key, Path path, Cut cut) {
        public Source {
            Objects.requireNonNull(key);
            if (path.getRoot() != null || path.startsWith("..") || !path.equals(path.normalize()) || path.toString().isBlank()) {
                throw new IllegalArgumentException("Expected a project-relative source: " + path);
            }
        }
    }

    public record Slot(int page, int x, int y, int width, int height) {
    }

    // Until a page is composed, only aliases at the same installed slot share unknown pixels.
    public record Pixels(int width, int height, String identity, Slot unverified) {
        public Pixels(int width, int height, String identity) {
            this(width, height, Objects.requireNonNull(identity), null);
        }

        long area() {
            return (long) width * height;
        }
    }

    /** The source is bound by key from the first request after loading. */
    public record Region(Source source, Pixels pixels, Slot slot) {
    }

    public static final class Plan {
        private final WorldAtlasPacker owner;
        private final Map<Key, Region> regions;
        private final Map<Integer, Path> pages;
        private final Path descriptor;
        private final double occupancy;

        Plan(WorldAtlasPacker owner, Map<Key, Region> regions, Map<Integer, Path> pages, Path descriptor) {
            this.owner = owner;
            this.regions = Map.copyOf(regions);
            this.pages = Map.copyOf(pages);
            this.descriptor = descriptor;
            var unique = new HashSet<Slot>();
            long occupied = 0;
            for (Region region : regions.values()) {
                Slot slot = region.slot();
                if (unique.add(slot)) {
                    occupied += (slot.width() + 2L) * (slot.height() + 2L);
                }
            }
            occupancy = (double) occupied / ((long) pages.size() * owner.format.width() * owner.format.height());
        }

        // Studio publishes by copying the candidate and then discards its directory.
        private Plan(Plan candidate, Path directory) {
            owner = candidate.owner;
            regions = candidate.regions;
            occupancy = candidate.occupancy;
            if (directory == null) {
                // A failed replacement with no rollback preserves placement, not file identity.
                descriptor = null;
                pages = Map.of();
            } else {
                descriptor = directory.resolve(candidate.descriptor.getFileName());
                var installed = new HashMap<Integer, Path>();
                candidate.pages.forEach((id, file) -> installed.put(id, directory.resolve(file.getFileName())));
                pages = Map.copyOf(installed);
            }
        }

        WorldAtlasPacker producer() {
            return owner;
        }

        public Map<Key, Region> regions() {
            return regions;
        }

        public Map<Integer, Path> pages() {
            return pages;
        }

        public Path descriptor() {
            return descriptor;
        }

        public double occupancy() {
            return occupancy;
        }
    }

    /** Timings in nanoseconds. Matching checks reloaded page neighbours. Validation reads only the new descriptor. */
    public record Result(Plan plan, int reads, long bytesRead, int encoded, long bytesWritten, long planning,
                         long reading, long decoding, long matching, long composing, long encoding, long writing,
                         long validation, long total) {
        Result withFilesAt(Path directory) {
            return new Result(new Plan(plan, directory), reads, bytesRead, encoded, bytesWritten, planning, reading,
                    decoding, matching, composing, encoding, writing, validation, total);
        }
    }

    record Target(Path directory, java.util.function.Function<Source, Path> resolve, AtlasPackProgress progress) {
    }

    private final Target detached;
    private final String tag;
    private final Format format;

    /** Use one producer per project, scene and private workspace. It never writes to the project. */
    public WorldAtlasPacker(Path project, Path workspace, String tag, Format format) throws IOException {
        var root = project.toRealPath();
        var output = workspace.toRealPath();
        if (tag.isBlank() || output.startsWith(root) || !Files.isDirectory(output)) {
            throw new IllegalArgumentException("Expected a scene tag and a private WORLD directory outside " + project);
        }
        this.tag = tag;
        this.format = Objects.requireNonNull(format);
        detached = new Target(output, source -> root.resolve(source.path()), null);
    }

    /** Studio provides its private input and output directories for each generation. */
    WorldAtlasPacker(String tag, Format format) {
        this.tag = tag;
        this.format = format;
        detached = null;
    }

    /** Extract only descriptor values. Texture iteration order is unrelated to page numbering. */
    Result resume(Path descriptor, TextureAtlas atlas) {
        var pages = new TreeMap<Integer, Path>();
        var ids = new HashMap<com.badlogic.gdx.graphics.Texture, Integer>();
        int count = atlas.getTextures().size;
        var expected = new HashMap<Path, Integer>();
        for (int id = 0; id < count; id++) {
            expected.put(descriptor.resolveSibling((id == 0 ? tag : tag + "-" + (id + 1)) + ".png"), id);
        }
        for (var texture : atlas.getTextures()) {
            if (!(texture.getTextureData() instanceof FileTextureData data)
                    || texture.getWidth() != format.width() || texture.getHeight() != format.height()) {
                throw new IllegalArgumentException("Unsupported WORLD page");
            }
            Path path = data.getFileHandle().file().toPath().toAbsolutePath().normalize();
            Integer id = expected.remove(path);
            if (id == null) {
                throw new IllegalArgumentException("Unexpected WORLD page " + path);
            }
            pages.put(id, path);
            ids.put(texture, id);
        }
        var regions = new HashMap<Key, Region>();
        var slots = new HashMap<Slot, Pixels>();
        boolean embeddedNormals = false;
        for (var r : atlas.getRegions()) {
            embeddedNormals |= NormalMapAtlas.isEmbedded(r.name);
            var key = new Key(r.name, r.index);
            Integer id = ids.get(r.getTexture());
            if (id == null || r.rotate || r.degrees != 0 || r.offsetX != 0 || r.offsetY != 0
                    || r.originalWidth != r.getRegionWidth() || r.originalHeight != r.getRegionHeight()
                    || r.names != null || regions.containsKey(key)) {
                throw new IllegalArgumentException("Unsupported WORLD region " + key);
            }
            var slot = new Slot(id, r.getRegionX(), r.getRegionY(), r.originalWidth, r.originalHeight);
            var pixels = slots.computeIfAbsent(slot, s -> new Pixels(s.width(), s.height(), null, s));
            regions.put(key, new Region(key.equals(WHITE.key()) ? WHITE : null, pixels, slot));
        }
        // A separate publication can supersede embedded pixels without rewriting WORLD.
        if (embeddedNormals && !Files.notExists(descriptor.resolveSibling(tag + NormalMapAtlas.SUFFIX + ".atlas"))) {
            throw new IllegalArgumentException("Separate normal atlas may override embedded normals");
        }
        var white = regions.get(WHITE.key());
        if (white == null || white.slot().width() != 1 || white.slot().height() != 1) {
            throw new IllegalArgumentException("Missing WORLD white pixel");
        }
        WorldAtlasLayout.checkSlots(format, count, slots.keySet());
        return new Result(new Plan(this, regions, pages, descriptor), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    /** Resolve the output of SceneAtlasInputService without materializing an input directory. */
    public static List<Source> sources(Set<String> projected, AssetMetaDatabase catalog) {
        var result = new ArrayList<Source>();
        var frames = new HashMap<Integer, Set<Integer>>();
        for (String relative : projected) {
            Path path = Path.of(relative);
            String filename = path.getFileName().toString();
            int dot = filename.lastIndexOf('.');
            if (dot <= 0) {
                throw new IllegalArgumentException("Expected an image file: " + relative);
            }
            String name = filename.substring(0, dot);
            String portable = relative.replace('\\', '/');
            int slash = portable.lastIndexOf('/');
            var owner = slash < 0 ? null : catalog.findUniqueBySourceRelPath(portable.substring(0, slash), AssetType.ANIMATION);
            if (owner instanceof AnimationAssetMeta animation) {
                var indexed = INDEX.matcher(name);
                int index = indexed.matches() ? Integer.parseInt(indexed.group(2)) : -1;
                if (index < 0 || index >= animation.frameCount || assetId(indexed.group(1)) != animation.id()
                        || !filename.substring(dot).equalsIgnoreCase(".png")
                        || !frames.computeIfAbsent(animation.id(), k -> new HashSet<>()).add(index)) {
                    throw new IllegalArgumentException("Invalid or duplicate frame for asset " + animation.id() + ": " + relative);
                }
                result.add(new Source(new Key(indexed.group(1), index), path, null));
                continue;
            }
            // Particle emitters look up exact basenames, including trailing digits, even for internal images.
            var meta = catalog.findUniqueBySourceRelPath(portable);
            if (meta instanceof AnimationAssetMeta) {
                throw new IllegalArgumentException("Expected a frame directory for animation asset " + meta.id() + ": " + relative);
            }
            int id = assetId(name);
            boolean namedImage = id < 0 && meta != null && meta.type() == AssetType.IMAGE && meta.scope == AssetScope.INTERNAL;
            if ((meta != null && !namedImage && id != meta.id()) || (meta == null && id > 0 && catalog.findById(id) != null)) {
                throw new IllegalArgumentException("Inconsistent WORLD asset identity: " + relative);
            }
            result.add(new Source(new Key(name, -1), path, null));
            if (meta instanceof TileAssetMeta tile && tile.normalSourceRelPath != null) {
                result.add(new Source(new Key(NormalMapAtlas.PREFIX + id, -1), Path.of(tile.normalSourceRelPath), null));
            }
        }
        frames.forEach((id, indices) -> {
            var animation = (AnimationAssetMeta) catalog.findById(id);
            if (indices.size() != animation.frameCount) {
                throw new IllegalArgumentException("Incomplete WORLD animation: " + animation.sourceRelPath());
            }
        });
        return List.copyOf(result);
    }

    /**
     * Supply the complete detached projection and all project-relative paths invalidated since previous.
     * Keep invalidations until success. A changed document pose alone does not invalidate source pixels.
     */
    public Result pack(Collection<Source> sources, Set<Path> changed, Plan previous) throws IOException {
        return pack(sources, changed, previous, Objects.requireNonNull(detached));
    }

    Result pack(Collection<Source> sources, Set<Path> changed, Plan previous, Target target) throws IOException {
        long start = System.nanoTime();
        var progress = target.progress();
        Path workspace = target.directory();
        boolean named = detached == null;
        if (previous != null && previous.owner != this) {
            throw new IllegalArgumentException("Foreign WORLD plan for " + tag);
        }
        Map<Key, Region> before = previous == null ? Map.of() : previous.regions;
        var inputs = new TreeMap<Key, Source>();
        inputs.put(WHITE.key(), WHITE);
        var images = new WorldAtlasImages(target.resolve());
        boolean same = previous != null;
        for (Source source : sources) {
            if (inputs.putIfAbsent(source.key(), source) != null) {
                throw new IllegalArgumentException("Duplicate WORLD region: " + source.key());
            }
            var old = before.get(source.key());
            if (old == null || !source.equals(old.source()) || changed.contains(source.path())) {
                same = false;
            }
        }
        Map<Key, Region> regions = before;
        if (!same || before.size() != inputs.size()) {
            var pixels = new HashMap<Key, Pixels>();
            int count = 0;
            for (Source source : inputs.values()) {
                checkInterrupted();
                Region old = before.get(source.key());
                boolean trusted = old != null && !changed.contains(source.path())
                        && (old.source() == null ? source.cut() == null : source.equals(old.source()));
                pixels.put(source.key(), trusted ? old.pixels() : images.inspect(source, source == WHITE));
                if (progress != null && source != WHITE) {
                    progress.reading(++count, sources.size());
                }
            }
            if (progress != null) {
                progress.placing();
            }
            var slots = new WorldAtlasLayout(format).place(before, pixels);
            regions = new LinkedHashMap<>();
            for (var entry : inputs.entrySet()) {
                Key key = entry.getKey();
                regions.put(key, new Region(entry.getValue(), pixels.get(key), slots.get(key)));
            }
        }
        boolean unchanged = regions.equals(before);
        if (!named && unchanged) {
            return images.result(previous, start);
        }
        var pages = new TreeMap<Integer, List<Region>>();
        for (Key key : inputs.keySet()) {
            var region = regions.get(key);
            pages.computeIfAbsent(region.slot().page(), k -> new ArrayList<>()).add(region);
        }
        Set<Integer> dirty = unchanged ? Set.of() : changedPages(before, regions);
        var files = new TreeMap<Integer, Path>();
        var created = new ArrayList<Path>();
        try {
            var text = new StringBuilder();
            for (var page : pages.entrySet()) {
                checkInterrupted();
                int id = page.getKey();
                int number = files.size() + 1;
                String name = named ? (number == 1 ? tag : tag + "-" + number) : null;
                if (progress != null) {
                    progress.page(number, pages.size());
                }
                Path file = previous == null ? null : previous.pages.get(id);
                if (file == null || dirty.contains(id) || named && Files.notExists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    if (regions == before) {
                        regions = new LinkedHashMap<>(before);
                    }
                    byte[] data = images.compose(format, page.getValue(), WHITE, before, regions);
                    file = images.write(workspace, name, ".png", data, created);
                } else if (named) {
                    file = reuse(file, workspace.resolve(name + ".png"));
                    created.add(file);
                }
                files.put(id, file);
                describe(text, file, page.getValue());
            }
            checkInterrupted();
            if (progress != null) {
                progress.verifying();
            }
            Path descriptor = images.write(workspace, named ? tag : null, ".atlas", text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), created);
            long validation = System.nanoTime();
            var data = new TextureAtlasData(new FileHandle(descriptor.toFile()), new FileHandle(workspace.toFile()), false);
            if (data.getRegions().size != regions.size() || data.getPages().size != pages.size()) {
                throw new IllegalStateException("Incomplete WORLD atlas " + descriptor);
            }
            validate(data);
            images.validation = System.nanoTime() - validation;
            return images.result(new Plan(this, regions, files, descriptor), start);
        } catch (IOException | RuntimeException | Error failure) {
            // Nothing has escaped this request. Never retire shared pages from the previous plan.
            for (Path own : created) {
                try {
                    Files.delete(own);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw new java.util.concurrent.CancellationException("WORLD packing interrupted");
        }
    }

    private static Path reuse(Path page, Path destination) throws IOException {
        if (!page.equals(page.toRealPath()) || !Files.isRegularFile(page)) {
            throw new IOException("Unexpected WORLD page: " + page);
        }
        try {
            return Files.createLink(destination, page);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException unsupported) {
            // Filesystems without hard links still require a self-contained candidate.
            return Files.copy(page, destination);
        }
    }

    private static int assetId(String name) {
        if (!name.contains("__a")) {
            return -1;
        }
        var match = ASSET.matcher(name);
        int id = match.matches() ? Integer.parseInt(match.group(1)) : 0;
        if (id <= 0) {
            throw new IllegalArgumentException("Invalid WORLD asset ID in " + name);
        }
        return id;
    }

    // Read the descriptor without constructing AtlasAssetIndex, which claims Runtime-thread texture handles.
    private void validate(TextureAtlasData data) {
        var colors = new HashMap<Integer, TextureAtlasData.Region>();
        for (var region : data.getRegions()) {
            if (NormalMapAtlas.isEmbedded(region.name)) {
                continue;
            }
            int id = assetId(region.name);
            if (id > 0) {
                var first = colors.putIfAbsent(id, region);
                if (first != null && (!first.name.equals(region.name) || first.index == -1 || region.index == -1)) {
                    throw new IllegalStateException("Conflicting WORLD regions for asset " + id + " in " + tag);
                }
            }
        }
        for (var region : data.getRegions()) {
            if (NormalMapAtlas.isEmbedded(region.name)) {
                int id = Integer.parseInt(region.name.substring(NormalMapAtlas.PREFIX.length()));
                var color = colors.get(id);
                if (color == null || color.index != -1 || region.index != -1 || !region.name.equals(NormalMapAtlas.PREFIX + id)) {
                    throw new IllegalArgumentException("Unpaired WORLD normal: " + region.name);
                }
                if (color.originalWidth != region.width || color.originalHeight != region.height) {
                    throw new IllegalArgumentException("Normal/color dimensions differ for asset " + id + " in " + tag);
                }
            }
        }
    }

    private static Set<Integer> changedPages(Map<Key, Region> before, Map<Key, Region> after) {
        var previous = new HashMap<Slot, Pixels>();
        var dirty = new HashSet<Integer>();
        for (Region r : before.values()) {
            previous.put(r.slot(), r.pixels());
        }
        var visited = new HashSet<Slot>();
        for (Region r : after.values()) {
            if (visited.add(r.slot()) && !r.pixels().equals(previous.remove(r.slot()))) {
                dirty.add(r.slot().page());
            }
        }
        for (Slot removed : previous.keySet()) {
            dirty.add(removed.page());
        }
        return dirty;
    }

    private void describe(StringBuilder text, Path file, List<Region> regions) {
        text.append(file.getFileName()).append("\nsize:").append(format.width()).append(',').append(format.height())
                .append("\nformat:RGBA8888\nfilter:Nearest,Nearest\nrepeat:none\n");
        for (Region region : regions) {
            Slot s = region.slot();
            Key key = region.source().key();
            text.append(key.name()).append("\nbounds:").append(s.x()).append(',').append(s.y())
                    .append(',').append(s.width()).append(',').append(s.height()).append('\n');
            if (key.index() != -1) {
                text.append("index:").append(key.index()).append('\n');
            }
        }
        text.append('\n');
    }
}
