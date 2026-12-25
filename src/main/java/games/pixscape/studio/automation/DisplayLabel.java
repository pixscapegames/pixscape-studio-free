package games.pixscape.studio.automation;

/** Bound the public name and omit any directory components. */
final class DisplayLabel {
    private DisplayLabel() {
    }

    static String label(String value) {
        int start = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\')) + 1;
        return value.substring(start, Math.min(value.length(), start + 256));
    }
}
