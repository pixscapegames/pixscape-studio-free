package games.pixscape.studio.service;

import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.TextureArray;
import com.badlogic.gdx.graphics.g2d.TextureAtlas;
import com.badlogic.gdx.graphics.glutils.FileTextureData;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.IntIntMap;
import com.badlogic.gdx.utils.ObjectMap;
import com.badlogic.gdx.utils.ObjectSet;
import games.pixscape.runtime.configuration.AtlasFilter;
import games.pixscape.runtime.render.InternalTextures;
import games.pixscape.runtime.service.AtlasRuntimeService;
import games.pixscape.runtime.service.TextureArrayUploads;
import games.pixscape.runtime.service.TextureRegistry;

import java.util.Set;

/**
 * CPU-only, generation-scoped atlas and texture-array publication input.
 */
public final class PreparedAtlasPublication implements AutoCloseable {

    private final String sceneTag;
    private final long generation;
    private final int layerSize;
    private final TextureAtlas.TextureAtlasData atlasData;
    private final Array<PreparedPage> pages;
    private final Array<String> snapshotPageNames;
    private final Array<Pixmap> snapshotLayers;
    private final Array<Long> pagePreparationNs;
    private final long metadataPreparationNs;
    private final long pageFileReadNs;
    private final long pageDecodeNormalizeNs;
    private final long pagePixelsPreparationNs;
    private final long preparationNs;
    private final long byteSize;
    private boolean disposed;
    private TextureAtlas.TextureAtlasData normalData;
    private boolean useEmbeddedNormals;
    private final Array<Pixmap> normalPixels = new Array<>();
    private long normalByteSize, normalPreparationNs, normalReadNs, normalDecodeNs;

    private PreparedAtlasPublication(String sceneTag,
                                     long generation,
                                     int layerSize,
                                     TextureAtlas.TextureAtlasData atlasData,
                                     Array<PreparedPage> pages,
                                     Array<String> snapshotPageNames,
                                     Array<Pixmap> snapshotLayers,
                                     Array<Long> pagePreparationNs,
                                     long metadataPreparationNs,
                                     long pageFileReadNs,
                                     long pageDecodeNormalizeNs,
                                     long pagePixelsPreparationNs,
                                     long preparationNs,
                                     long byteSize) {
        this.sceneTag = sceneTag;
        this.generation = generation;
        this.layerSize = layerSize;
        this.atlasData = atlasData;
        this.pages = pages;
        this.snapshotPageNames = snapshotPageNames;
        this.snapshotLayers = snapshotLayers;
        this.pagePreparationNs = pagePreparationNs;
        this.metadataPreparationNs = metadataPreparationNs;
        this.pageFileReadNs = pageFileReadNs;
        this.pageDecodeNormalizeNs = pageDecodeNormalizeNs;
        this.pagePixelsPreparationNs = pagePixelsPreparationNs;
        this.preparationNs = preparationNs;
        this.byteSize = byteSize;
    }

    public static PreparedAtlasPublication prepare(String sceneTag,
                                                   long generation,
                                                   FileHandle atlasFile) {
        return prepare(sceneTag, generation, atlasFile, AtlasRuntimeService.fixedLayerSize());
    }

    public static PreparedAtlasPublication prepare(String sceneTag, long generation,
                                                   FileHandle atlasFile, boolean useNormalMaps) {
        return prepare(sceneTag, generation, atlasFile, AtlasRuntimeService.fixedLayerSize(), useNormalMaps);
    }

    static PreparedAtlasPublication prepare(String sceneTag,
                                            long generation,
                                            FileHandle atlasFile,
                                            int layerSize) {
        return prepare(sceneTag, generation, atlasFile, layerSize, true);
    }

    static PreparedAtlasPublication prepare(String sceneTag, long generation,
                                            FileHandle atlasFile, int layerSize, boolean useNormalMaps) {
        return prepare(sceneTag, generation, atlasFile, layerSize, useNormalMaps, (done, total) -> { }, Set.of());
    }

    public static PreparedAtlasPublication prepare(String sceneTag, long generation, FileHandle atlasFile,
                                                   boolean useNormalMaps, java.util.function.BiConsumer<Integer, Integer> progress) {
        return prepare(sceneTag, generation, atlasFile, useNormalMaps, progress, Set.of());
    }

    public static PreparedAtlasPublication prepare(String sceneTag, long generation, FileHandle atlasFile,
            boolean useNormalMaps, java.util.function.BiConsumer<Integer, Integer> progress, Set<String> retained) {
        return prepare(sceneTag, generation, atlasFile, AtlasRuntimeService.fixedLayerSize(), useNormalMaps, progress, retained);
    }

    private static PreparedAtlasPublication prepare(String sceneTag, long generation, FileHandle atlasFile,
                                                    int layerSize, boolean useNormalMaps,
                                                    java.util.function.BiConsumer<Integer, Integer> progress, Set<String> retained) {
        if (atlasFile == null) throw new IllegalArgumentException("Atlas file must not be null.");
        long started = System.nanoTime();
        TextureAtlas.TextureAtlasData data = new TextureAtlas.TextureAtlasData(
                atlasFile,
                atlasFile.parent(),
                false
        );
        FileHandle normals = atlasFile.sibling(sceneTag + games.pixscape.runtime.service.NormalMapAtlas.SUFFIX + ".atlas");
        TextureAtlas.TextureAtlasData normalData = useNormalMaps && normals.exists()
                ? new TextureAtlas.TextureAtlasData(normals, normals.parent(), false) : null;
        int totalPages = data.getPages().size + (normalData == null ? 0 : normalData.getPages().size);
        long metadataNs = System.nanoTime() - started;
        PreparedAtlasPublication candidate = prepareFromData(sceneTag, generation, data, layerSize, started, metadataNs,
                (done, ignoredTotal) -> progress.accept(done, totalPages), retained);
        try {
            candidate.useEmbeddedNormals = useNormalMaps;
            long normalStarted = System.nanoTime();
            if (normalData != null) {
                candidate.normalData = normalData;
                for (TextureAtlas.TextureAtlasData.Page page : candidate.normalData.getPages()) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new java.util.concurrent.CancellationException("Normal preparation cancelled");
                    }
                    StartupDiagnostics.count("normal-page-decode");
                    long phase = System.nanoTime();
                    byte[] encoded = page.textureFile.readBytes();
                    candidate.normalReadNs += System.nanoTime() - phase;
                    phase = System.nanoTime();
                    Pixmap pixels = new Pixmap(encoded, 0, encoded.length);
                    candidate.normalPixels.add(pixels);
                    candidate.normalDecodeNs += System.nanoTime() - phase;
                    candidate.normalByteSize += pixels.getPixels().capacity();
                    progress.accept(data.getPages().size + candidate.normalPixels.size, totalPages);
                }
            }
            candidate.normalPreparationNs = System.nanoTime() - normalStarted;
            return candidate;
        } catch (RuntimeException | Error failure) {
            candidate.close();
            throw failure;
        }
    }

    static PreparedAtlasPublication prepareFromPages(String sceneTag,
                                                     long generation,
                                                     Array<FileHandle> pageFiles,
                                                     Array<String> pageNames,
                                                     int layerSize) {
        if (pageFiles == null || pageNames == null || pageFiles.size != pageNames.size) {
            throw new IllegalArgumentException("Page files and names must have matching sizes.");
        }
        TextureAtlas.TextureAtlasData data = new TextureAtlas.TextureAtlasData();
        for (int i = 0; i < pageFiles.size; i++) {
            TextureAtlas.TextureAtlasData.Page page = new TextureAtlas.TextureAtlasData.Page();
            page.name = pageNames.get(i);
            page.textureFile = pageFiles.get(i);
            page.format = Pixmap.Format.RGBA8888;
            page.minFilter = Texture.TextureFilter.Linear;
            page.magFilter = Texture.TextureFilter.Linear;
            data.getPages().add(page);

            TextureAtlas.TextureAtlasData.Region region = new TextureAtlas.TextureAtlasData.Region();
            region.page = page;
            region.name = "page-" + i;
            region.width = 1;
            region.height = 1;
            region.originalWidth = 1;
            region.originalHeight = 1;
            data.getRegions().add(region);
        }
        long started = System.nanoTime();
        return prepareFromData(sceneTag, generation, data, layerSize, started, 0L, (done, total) -> { }, Set.of());
    }

    private static PreparedAtlasPublication prepareFromData(
            String sceneTag,
            long generation,
            TextureAtlas.TextureAtlasData data,
            int layerSize,
            long started,
            long metadataNs,
            java.util.function.BiConsumer<Integer, Integer> progress, Set<String> retained) {
        if (sceneTag == null || sceneTag.isBlank()) {
            throw new IllegalArgumentException("Scene tag must not be blank.");
        }
        if (generation <= 0L) throw new IllegalArgumentException("Generation must be positive.");
        if (layerSize <= 0) throw new IllegalArgumentException("Layer size must be positive.");

        Array<PreparedPage> pages = new Array<>(data.getPages().size);
        ObjectMap<TextureAtlas.TextureAtlasData.Page, PreparedPage> pageLookup = new ObjectMap<>();
        Array<Long> pagePreparationNs = new Array<>(data.getPages().size);
        Pixmap white = null;
        long pagePixelsNs = 0L;
        long pageFileReadNs = 0L;
        long pageDecodeNormalizeNs = 0L;
        try {
            // Null layer pixels are supplied by the installed snapshot, including its white layer.
            if (retained.isEmpty()) {
                white = new Pixmap(layerSize, layerSize, Pixmap.Format.RGBA8888);
                white.setBlending(Pixmap.Blending.None);
                white.setColor(1f, 1f, 1f, 1f);
                white.fill();
            }

            for (TextureAtlas.TextureAtlasData.Page page : data.getPages()) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IllegalStateException("Atlas publication preparation interrupted.");
                }
                long pageStarted = System.nanoTime();
                PreparedPage preparedPage = retained.contains(page.name)
                        ? new PreparedPage(page, null, null, 0, 0) : preparePage(page, layerSize);
                long elapsed = System.nanoTime() - pageStarted;
                pagePixelsNs += elapsed;
                pageFileReadNs += preparedPage.fileReadNs;
                pageDecodeNormalizeNs += preparedPage.decodeNormalizeNs;
                pagePreparationNs.add(elapsed);
                pages.add(preparedPage);
                if (preparedPage.pagePixels != null) StartupDiagnostics.count("atlas-page-decode");
                progress.accept(pages.size, data.getPages().size);
                pageLookup.put(page, preparedPage);
            }

            Array<String> snapshotPageNames = new Array<>();
            Array<Pixmap> snapshotLayers = new Array<>();
            snapshotLayers.add(white);
            ObjectSet<TextureAtlas.TextureAtlasData.Page> seenPages = new ObjectSet<>();
            for (TextureAtlas.TextureAtlasData.Region region : data.getRegions()) {
                TextureAtlas.TextureAtlasData.Page page = region.page;
                if (page == null || !seenPages.add(page)) continue;
                PreparedPage preparedPage = pageLookup.get(page);
                if (preparedPage == null) {
                    throw new IllegalStateException("Atlas region references an unprepared page: " + page.name);
                }
                snapshotPageNames.add(page.name);
                snapshotLayers.add(preparedPage.snapshotPixels);
            }

            long byteSize = white == null ? 0 : white.getPixels().capacity();
            for (PreparedPage page : pages) {
                if (page.pagePixels == null) continue;
                byteSize += page.pagePixels.getPixels().capacity();
                if (page.snapshotPixels != page.pagePixels) {
                    byteSize += page.snapshotPixels.getPixels().capacity();
                }
            }
            return new PreparedAtlasPublication(
                    sceneTag,
                    generation,
                    layerSize,
                    data,
                    pages,
                    snapshotPageNames,
                    snapshotLayers,
                    pagePreparationNs,
                    metadataNs,
                    pageFileReadNs,
                    pageDecodeNormalizeNs,
                    pagePixelsNs,
                    System.nanoTime() - started,
                    byteSize
            );
        } catch (RuntimeException | Error failure) {
            if (white != null && !white.isDisposed()) white.dispose();
            disposePages(pages);
            throw failure;
        }
    }

    private static PreparedPage preparePage(TextureAtlas.TextureAtlasData.Page page, int layerSize) {
        if (page == null || page.textureFile == null) {
            throw new IllegalStateException("Atlas page has no source file.");
        }
        long readStarted = System.nanoTime();
        byte[] encoded = page.textureFile.readBytes();
        long fileReadNs = System.nanoTime() - readStarted;
        long decodeStarted = System.nanoTime();
        Pixmap decoded = new Pixmap(encoded, 0, encoded.length);
        Pixmap pagePixels = decoded;
        Pixmap snapshotPixels = null;
        try {
            if (decoded.getWidth() > layerSize || decoded.getHeight() > layerSize) {
                throw new IllegalStateException(
                        "Atlas page exceeds fixed size " + layerSize + "x" + layerSize
                                + ": " + page.textureFile.path()
                                + " (" + decoded.getWidth() + "x" + decoded.getHeight() + ")"
                );
            }
            if (decoded.getFormat() != page.format) {
                pagePixels = copyTo(decoded, decoded.getWidth(), decoded.getHeight(), page.format);
                decoded.dispose();
            }
            if (pagePixels.getWidth() == layerSize
                    && pagePixels.getHeight() == layerSize
                    && pagePixels.getFormat() == Pixmap.Format.RGBA8888) {
                snapshotPixels = pagePixels;
            } else {
                snapshotPixels = copyTo(pagePixels, layerSize, layerSize, Pixmap.Format.RGBA8888);
            }
            return new PreparedPage(
                    page,
                    pagePixels,
                    snapshotPixels,
                    fileReadNs,
                    System.nanoTime() - decodeStarted
            );
        } catch (RuntimeException | Error failure) {
            if (snapshotPixels != null && snapshotPixels != pagePixels && !snapshotPixels.isDisposed()) {
                snapshotPixels.dispose();
            }
            if (pagePixels != null && !pagePixels.isDisposed()) pagePixels.dispose();
            throw failure;
        }
    }

    private static Pixmap copyTo(Pixmap source, int width, int height, Pixmap.Format format) {
        Pixmap copy = new Pixmap(width, height, format);
        copy.setBlending(Pixmap.Blending.None);
        copy.drawPixmap(source, 0, 0);
        return copy;
    }

    public String sceneTag() {
        return sceneTag;
    }

    public long generation() {
        return generation;
    }

    public int layerCount() {
        return snapshotLayers.size;
    }

    public int pageCount() {
        return snapshotPageNames.size;
    }

    String pageName(int index) {
        return snapshotPageNames.get(index);
    }

    public int layerSize() {
        return layerSize;
    }

    public long byteSize() {
        return byteSize + normalByteSize;
    }

    public long preparationNs() {
        return preparationNs;
    }

    public long metadataPreparationNs() {
        return metadataPreparationNs;
    }

    public long pagePixelsPreparationNs() {
        return pagePixelsPreparationNs;
    }

    public long pageFileReadNs() {
        return pageFileReadNs;
    }

    public long pageDecodeNormalizeNs() {
        return pageDecodeNormalizeNs;
    }

    long pagePreparationNs(int index) {
        return pagePreparationNs.get(index);
    }

    boolean isDisposed() {
        return disposed;
    }

    Pixmap layer(int index) {
        return snapshotLayers.get(index);
    }

    Pixmap pagePixels(int index) {
        return pages.get(index).pagePixels;
    }

    public boolean reusesPages() {
        return !snapshotLayers.isEmpty() && snapshotLayers.first() == null;
    }

    private void checkUploadCapacity() {
        int uploads = normalPixels.size;
        for (var page : pages) if (page.pagePixels != null) uploads++;
        TextureRegistry.requireCapacity(sceneTag, uploads);
        games.pixscape.runtime.render.batch.GLCaps.detect().validateTextureArray(layerSize, layerSize, snapshotLayers.size);
    }

    Uploaded upload(FileHandle publishedImagesDir) {
        checkUploadCapacity();
        return upload(
                publishedImagesDir,
                PreparedAtlasPublication::uploadPageTexture,
                PreparedAtlasPublication::uploadTextureArray
        );
    }

    Uploaded uploadRetaining(FileHandle directory, TextureAtlas installed, AtlasRuntimeService.TextureArrayBundle active) {
        checkUploadCapacity();
        var textures = new ObjectMap<String, Texture>();
        for (Texture texture : installed.getTextures()) {
            if (texture.getTextureData() instanceof FileTextureData file)
                textures.put(file.getFileHandle().name(), texture);
        }

        // Descriptor order is not layer order. Follow first region use and the actual old handle mapping.
        int[] from = new int[snapshotLayers.size];
        boolean unchanged = active.textureArray.getDepth() == from.length;
        for (int i = 1; i < from.length; i++) {
            if (snapshotLayers.get(i) != null) {
                unchanged = false;
                continue;
            }
            Texture page = textures.get(snapshotPageNames.get(i - 1));
            if (page == null || page.getTextureObjectHandle() == 0
                    || page.getWidth() != layerSize || page.getHeight() != layerSize)
                throw new IllegalStateException("Missing installed WORLD page " + snapshotPageNames.get(i - 1));
            from[i] = active.normalLayer(TextureRegistry.findHandle(page));
            unchanged &= from[i] == i;
        }
        return upload(directory, PreparedAtlasPublication::uploadPageTexture,
                layers -> ProjectTextureArrayData.copyLayers(active.textureArray, layers, from),
                textures, unchanged ? active : null);
    }

    Uploaded upload(FileHandle publishedImagesDir,
                    PageTextureUploader pageUploader,
                    TextureArrayUploader arrayUploader) {
        return upload(publishedImagesDir, pageUploader, arrayUploader, null, null);
    }

    private Uploaded upload(FileHandle publishedImagesDir, PageTextureUploader pageUploader,
                            TextureArrayUploader arrayUploader, ObjectMap<String, Texture> retained,
                            AtlasRuntimeService.TextureArrayBundle unchanged) {
        if (disposed) throw new IllegalStateException("Prepared atlas publication is disposed.");
        if (publishedImagesDir == null) throw new IllegalArgumentException("Published images directory is null.");
        if (pageUploader == null) throw new IllegalArgumentException("Page texture uploader is null.");
        if (arrayUploader == null) throw new IllegalArgumentException("Texture-array uploader is null.");

        TextureArray textureArray = null;
        TextureAtlas atlas = null;
        games.pixscape.runtime.service.NormalMapAtlas normals = null;
        TextureAtlas normalAtlas = null;
        Array<Texture> normalTextures = new Array<>();
        Array<Texture> pageTextures = new Array<>(pages.size);
        Array<Texture> borrowed = new Array<>();
        long arrayUploadNs = 0L;
        long pageUploadNs = 0L;
        long atlasAssemblyNs = 0L;
        try {
            // Upload the array first. Managed page textures consume and dispose their
            // preloaded Pixmaps, so this ordering lets both GPU objects share one decode.
            long phaseStarted = System.nanoTime();
            if (unchanged == null) textureArray = arrayUploader.upload(snapshotLayers);
            arrayUploadNs = System.nanoTime() - phaseStarted;
            if (textureArray == null && unchanged == null) throw new IllegalStateException("Texture-array upload returned null.");

            phaseStarted = System.nanoTime();
            for (PreparedPage preparedPage : pages) {
                TextureAtlas.TextureAtlasData.Page page = preparedPage.metadata;
                FileHandle publishedPageFile = publishedImagesDir.child(page.name);
                if (preparedPage.pagePixels == null) {
                    Texture texture = retained.get(page.name);
                    page.texture = texture;
                    page.minFilter = texture.getMinFilter();
                    page.magFilter = texture.getMagFilter();
                    page.uWrap = texture.getUWrap();
                    page.vWrap = texture.getVWrap();
                    borrowed.add(texture);
                    continue;
                }
                Texture texture = pageUploader.upload(publishedPageFile, preparedPage.pagePixels, page);
                if (texture == null) throw new IllegalStateException("Page texture upload returned null: " + page.name);
                page.textureFile = publishedPageFile;
                page.texture = texture;
                pageTextures.add(texture);
            }
            if (retained != null) requireSuccessfulUpload();
            pageUploadNs = System.nanoTime() - phaseStarted;

            phaseStarted = System.nanoTime();
            atlas = new TextureAtlas(atlasData);
            // TextureAtlas.dispose owns its texture set. Keep borrowed pages solely in the old set until commit.
            for (Texture page : borrowed) atlas.getTextures().remove(page);
            if (normalData != null) {
                long normalUploadStarted = System.nanoTime();
                for (int i = 0; i < normalData.getPages().size; i++) {
                    TextureAtlas.TextureAtlasData.Page page = normalData.getPages().get(i);
                    FileHandle publishedFile = publishedImagesDir.child(page.name);
                    Texture texture = pageUploader.upload(publishedFile, normalPixels.get(i), page);
                    if (texture == null)
                        throw new IllegalStateException("Normal page upload returned null: " + page.name);
                    page.textureFile = publishedFile;
                    page.texture = texture;
                    normalTextures.add(texture);
                }
                long normalUploadNs = System.nanoTime() - normalUploadStarted;
                pageUploadNs += normalUploadNs;
                phaseStarted += normalUploadNs;
                normalAtlas = new TextureAtlas(normalData);
                normalTextures.clear();
                TextureAtlas transfer = normalAtlas;
                normalAtlas = null;
                normals = new games.pixscape.runtime.service.NormalMapAtlas(sceneTag, transfer, atlas);
            } else if (useEmbeddedNormals) {
                normals = games.pixscape.runtime.service.NormalMapAtlas.embedded(sceneTag, atlas);
            }
            atlasAssemblyNs = System.nanoTime() - phaseStarted;
            Array<Texture> snapshotPageTextures = AtlasRuntimeService.getPageTextures(atlas);
            if (snapshotPageTextures.size != snapshotPageNames.size) {
                throw new IllegalStateException(
                        "Prepared page count " + snapshotPageNames.size
                                + " does not match assembled atlas page count " + snapshotPageTextures.size
                );
            }

            TextureAtlas transferredAtlas = atlas;
            TextureArray transferredArray = textureArray;
            atlas = null;
            textureArray = null;
            pageTextures.clear();
            Uploaded result = new Uploaded(
                    sceneTag,
                    generation,
                    new Array<>(snapshotPageNames),
                    snapshotPageTextures,
                    transferredAtlas,
                    transferredArray,
                    preparationNs + normalPreparationNs,
                    metadataPreparationNs,
                    pageFileReadNs + normalReadNs,
                    pageDecodeNormalizeNs + normalDecodeNs,
                    pagePixelsPreparationNs + normalPreparationNs,
                    arrayUploadNs,
                    pageUploadNs,
                    atlasAssemblyNs,
                    byteSize + normalByteSize
            );
            result.borrowed = borrowed;
            result.unchanged = unchanged;
            result.normals = normals;
            normals = null;
            return result;
        } finally {
            if (normals != null) normals.dispose();
            if (normalAtlas != null) normalAtlas.dispose();
            for (Texture texture : normalTextures) texture.dispose();
            if (atlas != null) {
                atlas.dispose();
            } else if (!pageTextures.isEmpty()) {
                for (Texture texture : pageTextures) {
                    if (texture != null) texture.dispose();
                }
            }
            if (textureArray != null) textureArray.dispose();
        }
    }

    /** Request-owned unpublished upload, advanced only on the GL thread. */
    public UploadWork beginUpload(FileHandle directory, AtlasFilter.Pair filter) {
        if (disposed) {
            throw new IllegalStateException("Prepared atlas publication is disposed.");
        }
        checkUploadCapacity();
        return new UploadWork(directory, filter);
    }

    public final class UploadWork implements AutoCloseable {
        private final FileHandle directory;
        private final ObjectMap<TextureAtlas.TextureAtlasData.Page, Texture> textures = new ObjectMap<>();
        private TextureArray array;
        private int layerIndex;
        private int pageIndex;
        private int normalIndex;
        private long arrayUploadNs;
        private long pageUploadNs;
        private boolean closed;

        private final AtlasFilter.Pair filter;

        private UploadWork(FileHandle directory, AtlasFilter.Pair filter) {
            this.filter = filter;
            this.directory = directory;
        }

        public int completed() {
            return layerIndex + pageIndex + normalIndex;
        }

        public int total() {
            return snapshotLayers.size + pages.size + normalPixels.size;
        }

        /** At least one indivisible GL operation, then stop once the frame budget is spent. */
        public boolean advance(long budgetNs) {
            if (closed) {
                throw new IllegalStateException("Upload is closed.");
            }
            long started = System.nanoTime();
            try {
                if (array == null) {
                    array = new TextureArray(new ProjectTextureArrayData(layerSize, snapshotLayers.size));
                    filter.apply(array);
                    array.setWrap(Texture.TextureWrap.ClampToEdge, Texture.TextureWrap.ClampToEdge);
                    requireSuccessfulUpload();
                    StartupDiagnostics.count("texture-array-allocation");
                    arrayUploadNs += System.nanoTime() - started;
                    return false;
                }
                do {
                    long operationStarted = System.nanoTime();
                    if (layerIndex < snapshotLayers.size) {
                        Pixmap pixels = snapshotLayers.get(layerIndex);
                        array.bind();
                        try {
                            com.badlogic.gdx.Gdx.gl30.glTexSubImage3D(
                                    com.badlogic.gdx.graphics.GL30.GL_TEXTURE_2D_ARRAY, 0, 0, 0, layerIndex,
                                    layerSize, layerSize, 1, pixels.getGLInternalFormat(), pixels.getGLType(), pixels.getPixels());
                        } finally {
                            com.badlogic.gdx.Gdx.gl30.glBindTexture(com.badlogic.gdx.graphics.GL30.GL_TEXTURE_2D_ARRAY, 0);
                        }
                        layerIndex++;
                        arrayUploadNs += System.nanoTime() - operationStarted;
                    } else if (pageIndex < pages.size) {
                        PreparedPage page = pages.get(pageIndex++);
                        textures.put(page.metadata, uploadPageTexture(directory.child(page.metadata.name), page.pagePixels, page.metadata));
                        pageUploadNs += System.nanoTime() - operationStarted;
                    } else if (normalIndex < normalPixels.size) {
                        var page = normalData.getPages().get(normalIndex);
                        textures.put(page, uploadPageTexture(directory.child(page.name), normalPixels.get(normalIndex++), page));
                        pageUploadNs += System.nanoTime() - operationStarted;
                    } else {
                        return true;
                    }
                    requireSuccessfulUpload();
                } while (System.nanoTime() - started < budgetNs);
                return completed() == total();
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        public Uploaded finish() {
            if (closed || completed() != total()) {
                throw new IllegalStateException("Upload is incomplete.");
            }
            try {
                // Reuse the same atlas assembly, ownership transfer and failure cleanup as DnD.
                Uploaded result = upload(directory, (file, pixels, page) -> textures.remove(page), ignored -> {
                    TextureArray transfer = array;
                    array = null;
                    return transfer;
                });
                for (Texture page : result.pageTextures) {
                    filter.apply(page);
                }
                result.textureArrayUploadNs = arrayUploadNs;
                result.pageTextureUploadNs = pageUploadNs;
                return result;
            } finally {
                close();
            }
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            for (Texture texture : textures.values()) {
                texture.dispose();
            }
            textures.clear();
            if (array != null) {
                array.dispose();
                array = null;
            }
            PreparedAtlasPublication.this.close();
        }
    }

    @Override
    public void close() {
        if (disposed) return;
        disposed = true;
        for (Pixmap pixels : normalPixels) if (!pixels.isDisposed()) pixels.dispose();
        normalPixels.clear();
        if (!snapshotLayers.isEmpty()) {
            Pixmap white = snapshotLayers.first();
            if (white != null && !white.isDisposed()) white.dispose();
        }
        disposePages(pages);
        pages.clear();
        snapshotLayers.clear();
    }

    /**
     * A scene option may change while a color publication is being prepared.
     */
    public void omitNormalMaps() {
        useEmbeddedNormals = false;
        for (Pixmap pixels : normalPixels) if (!pixels.isDisposed()) pixels.dispose();
        normalPixels.clear();
        normalData = null;
        normalByteSize = 0;
    }

    private static void requireSuccessfulUpload() {
        int error = com.badlogic.gdx.Gdx.gl.glGetError();
        if (error != com.badlogic.gdx.graphics.GL20.GL_NO_ERROR) {
            throw new IllegalStateException("Project texture upload failed (OpenGL error " + error + ")");
        }
    }

    private static Texture uploadPageTexture(FileHandle publishedFile,
                                             Pixmap pagePixels,
                                             TextureAtlas.TextureAtlasData.Page page) {
        FileTextureData textureData = new FileTextureData(
                publishedFile,
                pagePixels,
                page.format,
                page.useMipMaps
        );
        return new Texture(textureData);
    }

    private static TextureArray uploadTextureArray(Array<Pixmap> layers) {
        return TextureArrayUploads.uploadBorrowed(layers);
    }

    private static void disposePages(Array<PreparedPage> pages) {
        for (PreparedPage page : pages) {
            if (page.snapshotPixels != page.pagePixels && !page.snapshotPixels.isDisposed()) {
                page.snapshotPixels.dispose();
            }
            if (page.pagePixels != null && !page.pagePixels.isDisposed()) page.pagePixels.dispose();
        }
    }

    interface PageTextureUploader {
        Texture upload(FileHandle publishedFile,
                       Pixmap pagePixels,
                       TextureAtlas.TextureAtlasData.Page page);
    }

    interface TextureArrayUploader {
        TextureArray upload(Array<Pixmap> layers);
    }

    private record PreparedPage(TextureAtlas.TextureAtlasData.Page metadata,
                                Pixmap pagePixels,
                                Pixmap snapshotPixels,
                                long fileReadNs,
                                long decodeNormalizeNs) {
    }

    public static final class Uploaded implements AutoCloseable {
        private final String sceneTag;
        private final long generation;
        private final Array<String> pageNames;
        private final Array<Texture> pageTextures;
        private final long preparationNs;
        private final long metadataPreparationNs;
        private final long pageFileReadNs;
        private final long pageDecodeNormalizeNs;
        private final long pagePixelsPreparationNs;
        private long textureArrayUploadNs;
        private long pageTextureUploadNs;
        private final long atlasAssemblyNs;
        private final long cpuByteSize;
        private TextureAtlas atlas;
        private Array<Texture> borrowed;
        private AtlasRuntimeService.TextureArrayBundle unchanged;
        private TextureArray textureArray;
        private games.pixscape.runtime.service.NormalMapAtlas normals;

        private Uploaded(String sceneTag,
                         long generation,
                         Array<String> pageNames,
                         Array<Texture> pageTextures,
                         TextureAtlas atlas,
                         TextureArray textureArray,
                         long preparationNs,
                         long metadataPreparationNs,
                         long pageFileReadNs,
                         long pageDecodeNormalizeNs,
                         long pagePixelsPreparationNs,
                         long textureArrayUploadNs,
                         long pageTextureUploadNs,
                         long atlasAssemblyNs,
                         long cpuByteSize) {
            this.sceneTag = sceneTag;
            this.generation = generation;
            this.pageNames = pageNames;
            this.pageTextures = pageTextures;
            this.atlas = atlas;
            this.textureArray = textureArray;
            this.preparationNs = preparationNs;
            this.metadataPreparationNs = metadataPreparationNs;
            this.pageFileReadNs = pageFileReadNs;
            this.pageDecodeNormalizeNs = pageDecodeNormalizeNs;
            this.pagePixelsPreparationNs = pagePixelsPreparationNs;
            this.textureArrayUploadNs = textureArrayUploadNs;
            this.pageTextureUploadNs = pageTextureUploadNs;
            this.atlasAssemblyNs = atlasAssemblyNs;
            this.cpuByteSize = cpuByteSize;
        }

        public String sceneTag() {
            return sceneTag;
        }

        public long generation() {
            return generation;
        }

        public int pageCount() {
            return pageNames.size;
        }

        public long preparationNs() {
            return preparationNs;
        }

        public long metadataPreparationNs() {
            return metadataPreparationNs;
        }

        public long pagePixelsPreparationNs() {
            return pagePixelsPreparationNs;
        }

        public long pageFileReadNs() {
            return pageFileReadNs;
        }

        public long pageDecodeNormalizeNs() {
            return pageDecodeNormalizeNs;
        }

        public long textureArrayUploadNs() {
            return textureArrayUploadNs;
        }

        public long pageTextureUploadNs() {
            return pageTextureUploadNs;
        }

        public long atlasAssemblyNs() {
            return atlasAssemblyNs;
        }

        public long cpuByteSize() {
            return cpuByteSize;
        }

        public TextureAtlas atlas() {
            return atlas;
        }

        public games.pixscape.runtime.service.NormalMapAtlas takeNormals() {
            games.pixscape.runtime.service.NormalMapAtlas result = normals;
            normals = null;
            return result;
        }

        /** Only changed normal inputs need a replacement after authoritative scene reachability is known. */
        public void reloadChangedNormals(FileHandle descriptor) {
            games.pixscape.runtime.service.NormalMapAtlas next = descriptor.exists()
                    ? new games.pixscape.runtime.service.NormalMapAtlas(sceneTag, descriptor, atlas) : null;
            if (normals != null) {
                normals.dispose();
            }
            normals = next;
        }

        public void ensureNormals(FileHandle descriptor) {
            if (normals == null) {
                normals = descriptor.exists()
                        ? new games.pixscape.runtime.service.NormalMapAtlas(sceneTag, descriptor, atlas)
                        : games.pixscape.runtime.service.NormalMapAtlas.embedded(sceneTag, atlas);
            }
        }

        public Array<Texture> borrowedPages() {
            return borrowed;
        }

        public TextureAtlas takeAtlas() {
            if (atlas == null) throw new IllegalStateException("Prepared atlas is no longer owned.");
            TextureAtlas transferred = atlas;
            atlas = null;
            return transferred;
        }

        AtlasRuntimeService.TextureArrayBundle buildBundle() {
            if (unchanged != null) return unchanged;
            if (textureArray == null) throw new IllegalStateException("Uploaded snapshot is no longer owned.");
            if (pageTextures.size != pageNames.size) {
                throw new IllegalStateException(
                        "Prepared page count " + pageNames.size
                                + " does not match loaded atlas page count " + pageTextures.size
                );
            }

            InternalTextures.initIfNeeded();
            IntIntMap handleToLayer = new IntIntMap();
            handleToLayer.put(InternalTextures.whiteHandle(), 0);
            for (int i = 0; i < pageTextures.size; i++) {
                handleToLayer.put(TextureRegistry.handleOf(pageTextures.get(i)), i + 1);
            }

            TextureArray transferred = textureArray;
            textureArray = null;
            return new AtlasRuntimeService.TextureArrayBundle(transferred, handleToLayer);
        }

        @Override
        public void close() {
            if (normals != null) {
                normals.dispose();
                normals = null;
            }
            if (atlas != null) {
                for (Texture page : atlas.getTextures()) TextureRegistry.release(page);
                atlas.dispose();
                atlas = null;
            }
            if (textureArray != null) {
                textureArray.dispose();
                textureArray = null;
            }
        }
    }
}
