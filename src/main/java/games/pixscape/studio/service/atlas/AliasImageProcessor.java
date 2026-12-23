package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.tools.texturepacker.ImageProcessor;
import com.badlogic.gdx.tools.texturepacker.TexturePacker.Alias;
import com.badlogic.gdx.tools.texturepacker.TexturePacker.Rect;
import com.badlogic.gdx.tools.texturepacker.TexturePacker.Settings;

import java.awt.image.BufferedImage;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;

/**
 * One processor per scene pack. On libgdx-texturepacker upgrades, recheck 1.14.2.0's
 * file-to-image delegation, representative selection and hash byte order in ImageProcessor.
 */
final class AliasImageProcessor extends ImageProcessor {
    private final Map<String, Rect> representatives = new HashMap<>();

    AliasImageProcessor(Settings settings) {
        super(settings);
    }

    @Override
    public Rect addImage(BufferedImage image, String name) {
        if (!getSettings().alias || !getSettings().silent) {
            return super.addImage(image, name);
        }
        Rect rect = processImage(image, name);
        if (rect == null) {
            return null;
        }
        Rect first = representatives.putIfAbsent(aliasKey(rect.getImage(this)), rect);
        if (first != null) {
            first.aliases.add(new Alias(rect));
            return null;
        }
        getImages().add(rect);
        return rect;
    }

    @Override
    public void clear() {
        super.clear();
        representatives.clear();
    }

    // Preserve the packer's SrcOver conversion and big-endian ARGB, width, height.
    static String aliasKey(BufferedImage image) {
        int width = image.getWidth();
        int height = image.getHeight();
        if (image.getType() != BufferedImage.TYPE_INT_ARGB) {
            BufferedImage converted = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            var graphics = converted.createGraphics();
            try {
                graphics.drawImage(image, 0, 0, null);
            } finally {
                graphics.dispose();
            }
            image = converted;
        }
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
        int[] pixels = new int[width];
        ByteBuffer bytes = ByteBuffer.allocate(width * Integer.BYTES);
        var row = bytes.asIntBuffer();
        for (int y = 0; y < height; y++) {
            image.getRaster().getDataElements(0, y, width, 1, pixels);
            row.put(0, pixels);
            digest.update(bytes.array());
        }
        digest.update(ByteBuffer.allocate(8).putInt(width).putInt(height).array());
        return new BigInteger(1, digest.digest()).toString(16);
    }
}
