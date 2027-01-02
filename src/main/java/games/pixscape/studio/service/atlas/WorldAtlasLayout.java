package games.pixscape.studio.service.atlas;

import games.pixscape.studio.service.atlas.WorldAtlasPacker.Format;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Key;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Pixels;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Region;
import games.pixscape.studio.service.atlas.WorldAtlasPacker.Slot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** One planning pass. Pixel coordinates start at the top left, with one duplicated texel on each side. */
final class WorldAtlasLayout {
    private final Format format;
    private final TreeMap<Integer, Page> pages = new TreeMap<>();
    private final Map<Key, Slot> placed = new HashMap<>();
    private final Map<Pixels, Slot> aliases = new HashMap<>();

    WorldAtlasLayout(Format format) {
        this.format = format;
    }

    Map<Key, Slot> place(Map<Key, Region> previous, Map<Key, Pixels> images) {
        var retained = new HashMap<Slot, Pixels>();
        var keys = new ArrayList<>(images.keySet());
        keys.sort(null);
        // Keep all survivors first. A shared rectangle stays occupied until its last user leaves.
        for (Key key : keys) {
            Region old = previous.get(key);
            Pixels pixels = images.get(key);
            if (old != null && old.pixels().equals(pixels)) {
                retain(key, pixels, old.slot(), retained);
            }
        }
        // A private replacement of the same size has priority over deduplication and growing neighbours.
        for (Key key : keys) {
            Region old = previous.get(key);
            Pixels pixels = images.get(key);
            if (old != null && !placed.containsKey(key) && old.slot().width() == pixels.width()
                    && old.slot().height() == pixels.height() && !retained.containsKey(old.slot())) {
                retain(key, pixels, old.slot(), retained);
            }
        }
        keys.removeAll(placed.keySet());
        keys.sort(Comparator.<Key>comparingInt(k -> Math.max(images.get(k).width(), images.get(k).height()))
                .thenComparingLong(k -> images.get(k).area()).reversed().thenComparing(Key::compareTo));
        for (Key key : keys) {
            Pixels pixels = images.get(key);
            Slot slot = aliases.get(pixels);
            if (slot == null) {
                slot = reserve(key, pixels, previous.get(key), retained);
                aliases.put(pixels, slot);
            }
            placed.put(key, slot);
        }
        return placed;
    }

    private void retain(Key key, Pixels pixels, Slot slot, Map<Slot, Pixels> retained) {
        if (retained.putIfAbsent(slot, pixels) == null) {
            pages.computeIfAbsent(slot.page(), Page::new).occupy(slot);
        }
        aliases.putIfAbsent(pixels, slot);
        placed.put(key, slot);
    }

    static int bordered(Key key, int size, int limit) {
        if (size > limit - 2) {
            throw new IllegalArgumentException(key + " requires " + (size + 2L) + " pixels including borders, limit " + limit);
        }
        return size + 2;
    }

    private Slot reserve(Key key, Pixels pixels, Region old, Map<Slot, Pixels> retained) {
        int w = bordered(key, pixels.width(), format.width());
        int h = bordered(key, pixels.height(), format.height());
        if (old != null && !retained.containsKey(old.slot())) {
            Slot before = old.slot();
            Page page = pages.computeIfAbsent(before.page(), Page::new);
            var resized = new Slot(before.page(), before.x(), before.y(), w - 2, h - 2);
            if (page.fits(resized)) {
                page.occupy(resized);
                return resized;
            }
        }
        for (Page page : pages.values()) {
            Slot slot = page.tryPlace(w, h);
            if (slot != null) {
                return slot;
            }
        }
        if (pages.size() >= format.maxPages()) {
            throw new IllegalArgumentException("No space for " + key + " within " + format);
        }
        int id = 0;
        while (pages.containsKey(id)) {
            id++;
        }
        return pages.computeIfAbsent(id, Page::new).tryPlace(w, h);
    }

    static void checkSlots(Format format, int count, java.util.Set<Slot> slots) {
        var ordered = new ArrayList<>(slots);
        ordered.sort(Comparator.comparingInt(Slot::page).thenComparingInt(Slot::x));
        int page = -1;
        var active = new ArrayList<Rect>();
        for (var slot : ordered) {
            if (slot.page() != page) {
                page++;
                if (slot.page() != page) {
                    throw new IllegalArgumentException("Empty WORLD page");
                }
                active.clear();
            }
            Rect area = Rect.around(slot);
            active.removeIf(r -> r.endX <= area.x);
            if (slot.width() < 1 || slot.height() < 1 || area.x < 0 || area.y < 0
                    || area.endX > format.width() || area.endY > format.height()
                    || active.stream().anyMatch(r -> r.y < area.endY && area.y < r.endY)) {
                throw new IllegalArgumentException("Invalid WORLD borders at " + slot);
            }
            active.add(area);
        }
        if (page + 1 != count) {
            throw new IllegalArgumentException("Empty WORLD page");
        }
    }

    // Maximal free rectangles may overlap. Only distinct occupied slots count towards occupancy.
    private record Rect(int x, int y, int endX, int endY) {
        static Rect around(Slot s) {
            return new Rect(s.x() - 1, s.y() - 1, s.x() + s.width() + 1, s.y() + s.height() + 1);
        }

        boolean contains(Rect r) {
            return x <= r.x && y <= r.y && endX >= r.endX && endY >= r.endY;
        }

        void subtract(Rect used, LinkedHashSet<Rect> result) {
            if (endX <= used.x || endY <= used.y || x >= used.endX || y >= used.endY) {
                result.add(this);
                return;
            }
            if (x < used.x) {
                result.add(new Rect(x, y, used.x, endY));
            }
            if (endX > used.endX) {
                result.add(new Rect(used.endX, y, endX, endY));
            }
            if (y < used.y) {
                result.add(new Rect(x, y, endX, used.y));
            }
            if (endY > used.endY) {
                result.add(new Rect(x, used.endY, endX, endY));
            }
        }
    }

    private final class Page {
        private final int id;
        private final List<Rect> used = new ArrayList<>();
        private List<Rect> free;

        Page(int id) {
            this.id = id;
        }

        List<Rect> holes() {
            if (free == null) {
                free = List.of(new Rect(0, 0, format.width(), format.height()));
                used.forEach(this::subtract);
            }
            return free;
        }

        boolean fits(Slot slot) {
            Rect area = Rect.around(slot);
            return holes().stream().anyMatch(r -> r.contains(area));
        }

        void occupy(Slot slot) {
            if (free == null) {
                used.add(Rect.around(slot));
            } else {
                subtract(Rect.around(slot));
            }
        }

        private void subtract(Rect area) {
            var pieces = new LinkedHashSet<Rect>();
            for (Rect rect : free) {
                rect.subtract(area, pieces);
            }
            var next = new ArrayList<Rect>();
            for (Rect piece : pieces) {
                if (pieces.stream().noneMatch(r -> r != piece && r.contains(piece))) {
                    next.add(piece);
                }
            }
            free = next;
        }

        Slot tryPlace(int width, int height) {
            Rect best = null;
            for (Rect rect : holes()) {
                if (rect.endX - rect.x >= width && rect.endY - rect.y >= height
                        && (best == null || rect.y < best.y || rect.y == best.y && rect.x < best.x)) {
                    best = rect;
                }
            }
            if (best == null) {
                return null;
            }
            Slot slot = new Slot(id, best.x + 1, best.y + 1, width - 2, height - 2);
            occupy(slot);
            return slot;
        }
    }
}
