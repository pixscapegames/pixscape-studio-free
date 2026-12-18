package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.tools.texturepacker.ImageProcessor;
import com.badlogic.gdx.tools.texturepacker.TexturePacker;
import org.junit.Test;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class AliasImageProcessorTest {
    @Test
    public void hashesArgbRowsThenDimensionsIncludingTheLastPartialBlock() throws Exception {
        // The 14-pixel case ends on a SHA-1 block boundary including the dimensions.
        for (int width : new int[]{17, 7, 1, 8, 3}) {
            var image = new BufferedImage(width, 2, BufferedImage.TYPE_INT_ARGB);
            var bytes = new ByteArrayOutputStream();
            var expected = new DataOutputStream(bytes);
            for (int y = 0; y < 2; y++) {
                for (int x = 0; x < width; x++) {
                    int argb = (y == 0 ? 0x00123456 : 0x80789abc) + x;
                    image.setRGB(x, y, argb);
                    expected.writeInt(argb);
                }
            }
            expected.writeInt(width);
            expected.writeInt(2);
            byte[] hash = MessageDigest.getInstance("SHA-1").digest(bytes.toByteArray());
            assertEquals(new BigInteger(1, hash).toString(16), AliasImageProcessor.aliasKey(image));
        }
    }

    @Test
    public void disablingAliasesKeepsBothImages() {
        var settings = new TexturePacker.Settings();
        settings.silent = true;
        settings.alias = false;
        assertEquals(exercise(new ImageProcessor(settings)), exercise(new AliasImageProcessor(settings)));
    }

    @Test
    public void failedInputDoesNotChangeTheRepresentativeOrAnotherPack() {
        var settings = new TexturePacker.Settings();
        settings.silent = true;
        var first = new AliasImageProcessor(settings);
        var other = new AliasImageProcessor(settings);
        var image = new BufferedImage(3, 2, BufferedImage.TYPE_4BYTE_ABGR);
        image.setRGB(1, 0, 0xff1166aa);
        var representative = first.addImage(image, "first");
        assertNotNull(representative);
        first.setScale(0);
        assertThrows(IllegalArgumentException.class, () -> first.addImage(image, "bad"));
        first.setScale(1);
        assertNotNull(other.addImage(image, "independent"));
        assertNull(first.addImage(image, "duplicate"));
        assertEquals(1, representative.aliases.size);
        assertEquals("duplicate", representative.aliases.first().name);
        first.clear();
        assertNotNull(first.addImage(image, "next"));
        assertNull(other.addImage(image, "stillIndependent"));
    }

    @Test
    public void preservesAliasGroupsAndOrderAcrossClear() {
        var settings = new TexturePacker.Settings();
        settings.silent = true;
        var expected = new ImageProcessor(settings);
        var actual = new AliasImageProcessor(settings);
        for (boolean trim : new boolean[]{false, true}) {
            settings.stripWhitespaceX = trim;
            settings.stripWhitespaceY = trim;
            List<String> reference = exercise(expected);
            assertTrue(reference.stream().anyMatch(s -> s.contains("alias=")));
            assertEquals(reference, exercise(actual));
            expected.clear();
            actual.clear();
            assertEquals(0, actual.getImages().size);
        }
    }

    private static List<String> exercise(ImageProcessor p) {
        List<String> result = new ArrayList<>();
        int index = 0;
        for (int type : new int[]{BufferedImage.TYPE_4BYTE_ABGR, BufferedImage.TYPE_INT_ARGB,
                BufferedImage.TYPE_INT_RGB, BufferedImage.TYPE_BYTE_GRAY}) {
            for (int w : new int[]{1, 3, 5}) {
                for (int color : new int[]{0, 0x0044ff00, 0x010000ff, 0x803399cc, 0xff003344, 0xff003345, 0xff003344}) {
                    var image = new BufferedImage(w, 15 / w, type);
                    image.setRGB(w - 1, image.getHeight() - 1, color);
                    var rect = p.addImage(image, "walk_" + index++);
                    result.add(rect == null ? "ignored/alias" : rect.name + "#" + rect.index);
                }
            }
        }
        for (var rect : p.getImages()) {
            result.add("first=" + rect.name + "#" + rect.index + "/" + rect.width + "/" + rect.height);
            var aliases = new ArrayList<String>();
            for (var a : rect.aliases) {
                aliases.add("alias=" + a.name + "#" + a.index + "/" + a.originalWidth + "/" + a.originalHeight
                        + "/" + a.offsetX + "/" + a.offsetY + "/" + Arrays.toString(a.pads) + "/" + Arrays.toString(a.splits));
            }
            result.addAll(aliases.stream().sorted().toList());
        }
        return result;
    }
}
