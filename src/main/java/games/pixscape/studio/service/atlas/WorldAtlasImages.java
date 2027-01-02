package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.tools.texturepacker.ColorBleedEffect;
import games.pixscape.runtime.service.NormalMapAtlas;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Format;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Key;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Pixels;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Plan;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Region;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Result;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Slot;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Source;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.awt.image.IndexColorModel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Request-local images only. No decoded buffers are retained by a plan. */
final class WorldAtlasImages {
    private final java.util.function.Function<Source, Path> resolve;
    private final Map<Path, BufferedImage> decoded = new HashMap<>();
    private long reads;
    private long bytes;
    private long decoding;
    private long matching;
    private long composing;
    private long encoding;
    private long writing;
    private long written;
    private int encoded;
    long validation;

    WorldAtlasImages(java.util.function.Function<Source, Path> resolve) {
        this.resolve = resolve;
    }

    Result result(Plan plan, long start) {
        long total = System.nanoTime() - start;
        long planning = total - reads - decoding - matching - composing - encoding - writing - validation;
        return new Result(plan, decoded.size(), bytes, encoded, written, planning, reads, decoding, matching,
                composing, encoding, writing, validation, total);
    }

    Pixels inspect(Source source, boolean white) throws IOException {
        return pixels(image(source, white));
    }

    static Pixels pixels(BufferedImage image) {
        return new Pixels(image.getWidth(), image.getHeight(), AliasImageProcessor.aliasKey(image));
    }

    private BufferedImage image(Source source, boolean white) throws IOException {
        if (white) {
            var pixel = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
            pixel.setRGB(0, 0, 0xffffffff);
            return pixel;
        }
        Path path = source.path();
        BufferedImage image = decoded.get(path);
        if (image == null) {
            long start = System.nanoTime();
            byte[] data = Files.readAllBytes(resolve.apply(source));
            bytes += data.length;
            reads += System.nanoTime() - start;
            start = System.nanoTime();
            image = decode(path, data);
            // Store just one buffer for ordinary PNGs. Keep palette and other source types for
            // the normal-map checks, which need to know their original format.
            if (image.getType() == BufferedImage.TYPE_4BYTE_ABGR || image.getType() == BufferedImage.TYPE_3BYTE_BGR) {
                image = straightPixels(image);
            }
            decoded.put(path, image);
            decoding += System.nanoTime() - start;
        }
        long start = System.nanoTime();
        var cut = source.cut();
        if (cut != null) {
            if (cut.x() < 0 || cut.y() < 0 || cut.width() < 1 || cut.height() < 1
                    || cut.width() > image.getWidth() - cut.x() || cut.height() > image.getHeight() - cut.y()) {
                throw new IllegalArgumentException("Invalid WORLD cut " + cut + " in " + path);
            }
            image = image.getSubimage(cut.x(), cut.y(), cut.width(), cut.height());
        }
        BufferedImage result;
        if (NormalMapAtlas.isEmbedded(source.key().name())) {
            result = normal(image, path);
        } else if (image.getType() == BufferedImage.TYPE_INT_ARGB) {
            result = cut == null ? image : straightPixels(image);
        } else {
            // The other source types go through the packer's SrcOver conversion.
            result = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_ARGB);
            var g = result.createGraphics();
            try {
                g.drawImage(image, 0, 0, null);
            } finally {
                g.dispose();
            }
        }
        decoding += System.nanoTime() - start;
        return result;
    }

    static BufferedImage decode(Path path, byte[] data) throws IOException {
        var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(data));
        BufferedImage image;
        try {
            image = ImageIO.read(stream);
        } catch (IOException failure) {
            throw new IOException("Cannot decode WORLD source " + path, failure);
        }
        if (image == null) {
            stream.close();
            throw new IOException("Unsupported WORLD image: " + path);
        }
        return image;
    }

    // ImageProcessor keeps ABGR bytes directly. SrcOver would round semitransparent colours.
    private static BufferedImage straightPixels(BufferedImage image) {
        var result = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_ARGB);
        image.getRGB(0, 0, image.getWidth(), image.getHeight(),
                ((DataBufferInt) result.getRaster().getDataBuffer()).getData(), 0, image.getWidth());
        return result;
    }

    // Embedded WORLD normals keep authored RGB even when the PNG's alpha is zero.
    static BufferedImage normal(BufferedImage image, Path path) {
        var output = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_ARGB);
        var raster = image.getRaster();
        var palette = image.getColorModel() instanceof IndexColorModel indexed ? indexed : null;
        if (palette == null && (raster.getNumBands() < 3 || raster.getSampleModel().getSampleSize(0) != 8
                || image.isAlphaPremultiplied())) {
            throw new IllegalArgumentException("Expected unpremultiplied 8-bit RGB normal: " + path);
        }
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int rgb = palette != null ? palette.getRGB(raster.getSample(x, y, 0))
                        : raster.getSample(x, y, 0) << 16 | raster.getSample(x, y, 1) << 8 | raster.getSample(x, y, 2);
                output.setRGB(x, y, rgb | 0xff000000);
            }
        }
        return output;
    }

    byte[] compose(Format format, List<Region> regions, Source white, Map<Key, Region> before,
                   Map<Key, Region> candidate) throws IOException {
        long start = System.nanoTime();
        var page = new BufferedImage(format.width(), format.height(), BufferedImage.TYPE_INT_ARGB);
        int[] pixels = ((DataBufferInt) page.getRaster().getDataBuffer()).getData();
        var used = new HashMap<Slot, Pixels>();
        for (Region region : regions) {
            Slot s = region.slot();
            boolean unknown = region.pixels().identity() == null;
            if (!unknown && used.putIfAbsent(s, region.pixels()) != null) {
                continue;
            }
            composing += System.nanoTime() - start;
            var image = image(region.source(), region.source() == white);
            start = System.nanoTime();
            if (s.width() != image.getWidth() || s.height() != image.getHeight()) {
                throw new IOException("Source dimensions changed during WORLD composition: " + region.source().path());
            }
            // A reused Pixels instance was not inspected in this request. A newly read representative
            // must still match its slot before it can stand for all the aliases sharing that slot.
            var old = before.get(region.source().key());
            if (unknown) {
                // Check every member before certifying a previously unverified alias group.
                var verified = pixels(image);
                var other = used.putIfAbsent(s, verified);
                if (other != null && !other.equals(verified)) {
                    throw new IOException("WORLD alias changed, reimport required: " + region.source().path());
                }
                candidate.put(region.source().key(), new Region(region.source(), verified, s));
                matching += System.nanoTime() - start;
                start = System.nanoTime();
                if (other != null) {
                    continue;
                }
            } else if (old != null && old.pixels() == region.pixels() && region.source() != white) {
                if (!AliasImageProcessor.aliasKey(image).equals(region.pixels().identity())) {
                    throw new IOException("WORLD source changed, reimport required: " + region.source().path());
                }
                matching += System.nanoTime() - start;
                start = System.nanoTime();
            }
            int stride = format.width();
            int first = s.y() * stride + s.x();
            int[] source = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
            for (int y = 0; y < s.height(); y++) {
                int row = first + y * stride;
                System.arraycopy(source, y * s.width(), pixels, row, s.width());
                pixels[row - 1] = pixels[row];
                pixels[row + s.width()] = pixels[row + s.width() - 1];
            }
            int last = first + (s.height() - 1) * stride;
            System.arraycopy(pixels, first - 1, pixels, first - stride - 1, s.width() + 2);
            System.arraycopy(pixels, last - 1, pixels, last + stride - 1, s.width() + 2);
        }
        page = new ColorBleedEffect().processImage(page, 2);
        composing += System.nanoTime() - start;
        start = System.nanoTime();
        var bytes = new ByteArrayOutputStream();
        var writer = ImageIO.getImageWritersByFormatName("png").next();
        try (var output = new MemoryCacheImageOutputStream(bytes)) {
            writer.setOutput(output);
            var compression = writer.getDefaultWriteParam();
            compression.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            compression.setCompressionQuality(0.9f);
            writer.write(null, new IIOImage(page, null, null), compression);
        } finally {
            writer.dispose();
        }
        byte[] result = bytes.toByteArray();
        encoding += System.nanoTime() - start;
        encoded++;
        return result;
    }

    Path write(Path workspace, String name, String suffix, byte[] data, List<Path> created) throws IOException {
        long start = System.nanoTime();
        Path file = name == null ? Files.createTempFile(workspace, "world-", suffix)
                : Files.createFile(workspace.resolve(name + suffix));
        created.add(file);
        Files.write(file, data);
        writing += System.nanoTime() - start;
        written += data.length;
        return file;
    }
}
