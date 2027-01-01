package games.pixscape.studio.service.atlas;

import games.pixscape.studio.service.atlas.WorldAtlasPacker.Format;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Key;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Pixels;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Region;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Slot;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Source;
import org.junit.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.Assert.*;

public class WorldAtlasLayoutTest {
    private static final Format FORMAT = new Format(28, 16, 5);
    private static final Key A = new Key("a", -1);
    private static final Key B = new Key("b", -1);
    private static final Key C = new Key("c", -1);
    private static final Key D = new Key("d", -1);
    private static final Pixels RED = new Pixels(12, 14, "red");
    private static final Pixels BLUE = new Pixels(12, 14, "blue");

    private static Map<Key, Region> place(Map<Key, Region> before, Map<Key, Pixels> images) {
        var result = new HashMap<Key, Region>();
        var slots = new WorldAtlasLayout(FORMAT).place(before, images);
        for (Key key : images.keySet()) {
            var source = new Source(key, Path.of(key.name() + ".png"), null);
            result.put(key, new Region(source, images.get(key), slots.get(key)));
        }
        check(result);
        return result;
    }

    private static void check(Map<Key, Region> regions) {
        var occupied = new HashMap<Slot, Pixels>();
        for (Region region : regions.values()) {
            var slot = region.slot();
            assertEquals(region.pixels().width(), slot.width());
            assertEquals(region.pixels().height(), slot.height());
            assertTrue(slot.x() >= 1 && slot.y() >= 1 && slot.page() >= 0 && slot.page() < FORMAT.maxPages());
            assertTrue(slot.x() + slot.width() < FORMAT.width() && slot.y() + slot.height() < FORMAT.height());
            Pixels alias = occupied.putIfAbsent(slot, region.pixels());
            if (alias != null) {
                assertEquals(alias, region.pixels());
            }
        }
        for (Slot slot : occupied.keySet()) {
            for (Slot other : occupied.keySet()) {
                if (slot.page() == other.page() && !slot.equals(other)) {
                    assertTrue(slot.x() + slot.width() + 2 <= other.x() || slot.y() + slot.height() + 2 <= other.y()
                            || other.x() + other.width() + 2 <= slot.x() || other.y() + other.height() + 2 <= slot.y());
                }
            }
        }
    }

    @Test
    public void limitsIncludeBothBordersAndDoNotPermitRotation() {
        var full = new Pixels(26, 14, "full");
        assertEquals(new Slot(0, 1, 1, 26, 14), place(Map.of(), Map.of(A, full)).get(A).slot());
        assertThrows(IllegalArgumentException.class, () -> place(Map.of(), Map.of(A, new Pixels(14, 26, "rotated"))));
        assertThrows(IllegalArgumentException.class, () -> place(Map.of(), Map.of(A, new Pixels(27, 14, "wide"))));
        var onePage = new WorldAtlasLayout(new Format(28, 16, 1));
        assertThrows(IllegalArgumentException.class, () -> onePage.place(Map.of(), Map.of(A, full, B, BLUE)));
    }

    @Test
    public void freeingTheLastAliasCoalescesAdjacentHolesWithoutMovingSurvivors() {
        var small = new Pixels(5, 14, "half");
        var first = place(Map.of(), Map.of(A, RED, B, RED, C, small, D, new Pixels(5, 14, "last")));
        assertEquals(first.get(A).slot(), first.get(B).slot());
        var next = place(first, Map.of(B, RED, D, first.get(D).pixels(), C, BLUE));
        assertEquals(first.get(B), next.get(B));
        assertEquals(1, next.get(C).slot().page());
        var merged = place(next, Map.of(A, new Pixels(19, 14, "wide"), D, first.get(D).pixels(), C, BLUE));
        assertEquals(new Slot(0, 1, 1, 19, 14), merged.get(A).slot());
        assertEquals(first.get(D), merged.get(D));
        assertEquals(next.get(C), merged.get(C));
    }

    @Test
    public void equivalentEditsAreDeterministicAndNeverMoveUnchangedUsers() {
        var random = new Random(556);
        Map<Key, Region> previous = Map.of();
        var images = new LinkedHashMap<Key, Pixels>();
        for (int i = 0; i < 150; i++) {
            var edited = new Key("tile" + random.nextInt(14), -1);
            if (random.nextInt(4) == 0) {
                images.remove(edited);
            } else {
                images.put(edited, new Pixels(1 + random.nextInt(7), 1 + random.nextInt(6), "id" + i));
            }
            var ordered = new ArrayList<>(images.keySet());
            Collections.shuffle(ordered, random);
            var shuffled = new LinkedHashMap<Key, Pixels>();
            for (var key : ordered) {
                shuffled.put(key, images.get(key));
            }
            var after = place(previous, images);
            assertEquals(after, place(previous, shuffled));
            for (var entry : previous.entrySet()) {
                if (!entry.getKey().equals(edited)) {
                    assertEquals(entry.getValue(), after.get(entry.getKey()));
                }
            }
            previous = after;
        }
    }
}
