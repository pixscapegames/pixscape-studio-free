package games.pixscape.studio.service.gameobject;

import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.IIOImage;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.FileImageInputStream;
import javax.imageio.stream.FileImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** PNG pixels and provenance are one atomic artifact, independent of authored schemas. Worker only. */
final class GameObjectThumbnailPng {
    static final int VERSION = 1;
    private static final String FORMAT = "javax_imageio_png_1.0";
    private static final String KEY = "pixscape.thumbnail";
    enum Status { VALID, MISSING, LEGACY, STALE, CORRUPT, EMPTY, CUSTOM, FAILED }
    record Inspection(Status status, String signature) {
        boolean needsGeneration() {
            return status == Status.MISSING || status == Status.LEGACY || status == Status.STALE || status == Status.CORRUPT;
        }
    }

    static Inspection inspect(Path path, String signature) {
        if (!Files.exists(path)) {
            return new Inspection(Status.MISSING, "");
        }
        var reader = ImageIO.getImageReadersByFormatName("png").next();
        try (var input = new FileImageInputStream(path.toFile())) {
            reader.setInput(input);
            var metadata = (IIOMetadataNode) reader.getImageMetadata(0).getAsTree(FORMAT);
            var entries = metadata.getElementsByTagName("tEXtEntry");
            if (reader.getWidth(0) > 8192 || reader.getHeight(0) > 8192) {
                // Avoid a large decode without treating an oversized custom image as disposable.
                for (int i = 0; i < entries.getLength(); i++) {
                    if (KEY.equals(((IIOMetadataNode) entries.item(i)).getAttribute("keyword"))) {
                        return new Inspection(Status.STALE, "");
                    }
                }
                return new Inspection(Status.CUSTOM, "");
            }
            BufferedImage image = reader.read(0);
            for (int i = 0; i < entries.getLength(); i++) {
                var entry = (IIOMetadataNode) entries.item(i);
                if (KEY.equals(entry.getAttribute("keyword"))) {
                    String[] value = entry.getAttribute("value").split(":", 3);
                    if (value.length != 3 || !Integer.toString(VERSION).equals(value[0]) || !signature.equals(value[2])) {
                        return new Inspection(Status.STALE, "");
                    }
                    Status status = Status.valueOf(value[1]);
                    if (status != Status.VALID && status != Status.EMPTY) {
                        return new Inspection(Status.STALE, "");
                    }
                    return new Inspection(status, value[2]);
                }
            }
            return new Inspection(isLegacy(image) ? Status.LEGACY : Status.CUSTOM, "");
        } catch (IOException | RuntimeException failure) {
            return new Inspection(Status.CORRUPT, "");
        } finally {
            reader.dispose();
        }
    }

    private static final class Legacy {
        static final BufferedImage IMAGE = placeholder();
    }

    private static boolean isLegacy(BufferedImage image) {
        if (image.getWidth() != 128 || image.getHeight() != 128) {
            return false;
        }
        for (int y = 0; y < 128; y++) {
            for (int x = 0; x < 128; x++) {
                if (image.getRGB(x, y) != Legacy.IMAGE.getRGB(x, y)) {
                    return false;
                }
            }
        }
        return true;
    }

    static BufferedImage placeholder() {
        var pixels = GameObjectPreviewWriter.placeholder();
        try {
            BufferedImage image = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < 128; y++) {
                for (int x = 0; x < 128; x++) {
                    int rgba = pixels.getPixel(x, y);
                    image.setRGB(x, y, (rgba >>> 8) | (rgba << 24));
                }
            }
            return image;
        } finally {
            pixels.dispose();
        }
    }

    static BufferedImage image(GameObjectPreviewCapture.Pixels pixels) {
        if (pixels == null) {
            return placeholder();
        }
        BufferedImage image = new BufferedImage(pixels.width(), pixels.height(), BufferedImage.TYPE_INT_ARGB);
        byte[] rgba = pixels.rgba();
        for (int y = 0; y < pixels.height(); y++) {
            for (int x = 0; x < pixels.width(); x++) {
                int offset = ((pixels.height() - y - 1) * pixels.width() + x) * 4;
                int a = rgba[offset + 3] & 255;
                int r = straight(rgba[offset] & 255, a);
                int g = straight(rgba[offset + 1] & 255, a);
                int b = straight(rgba[offset + 2] & 255, a);
                image.setRGB(x, y, a << 24 | r << 16 | g << 8 | b);
            }
        }
        return image;
    }

    private static int straight(int channel, int alpha) {
        return alpha == 0 ? 0 : Math.min(255, (channel * 255 + alpha / 2) / alpha);
    }

    static Path prepare(Path output, GameObjectPreviewCapture.Pixels pixels, String signature) throws IOException {
        Path temporary = Files.createTempFile(output.getParent(), ".thumbnail-", ".tmp");
        var writer = ImageIO.getImageWritersByFormatName("png").next();
        try (var stream = new FileImageOutputStream(temporary.toFile())) {
            BufferedImage image = image(pixels);
            var metadata = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(image), null);
            var root = new IIOMetadataNode(FORMAT);
            var text = new IIOMetadataNode("tEXt");
            var entry = new IIOMetadataNode("tEXtEntry");
            entry.setAttribute("keyword", KEY);
            entry.setAttribute("value", VERSION + ":" + (pixels == null ? Status.EMPTY : Status.VALID) + ":" + signature);
            text.appendChild(entry);
            root.appendChild(text);
            metadata.mergeTree(FORMAT, root);
            writer.setOutput(stream);
            writer.write(null, new IIOImage(image, null, metadata), null);
            return temporary;
        } catch (IOException | RuntimeException | Error failure) {
            Files.deleteIfExists(temporary);
            throw failure;
        } finally {
            writer.dispose();
        }
    }

    static void publish(Path temporary, Path output) throws IOException {
        // No non-atomic fallback: an unsupported filesystem keeps the previous valid preview.
        Files.move(temporary, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
