package games.pixscape.studio.service.atlas;

/**
 * Single writer per scene request. The render thread only reads the last immutable sample.
 * Fractions partition the existing WORLD preparation step.
 */
public class AtlasPackProgress {
    public enum Phase {
        WAITING, INPUTS, READING, PLACING, PAGE, VERIFYING, PREPARING, PUBLISHING
    }

    public record Sample(Phase phase, int current, int total, float fraction) {
        public String message() {
            String units = total > 0 ? " " + current + " / " + total : "...";
            return switch (phase) {
                case WAITING -> "Waiting for atlas packing...";
                case INPUTS -> "Preparing atlas inputs...";
                case READING -> "Reading images" + units;
                case PLACING -> "Placing images...";
                case PAGE -> "Packing atlas - Page" + units;
                case VERIFYING -> "Checking atlas pages...";
                case PREPARING -> "Preparing atlas pages" + units;
                case PUBLISHING -> "Publishing atlas...";
            };
        }
    }

    private volatile Sample latest = new Sample(Phase.WAITING, 0, 0, Float.NaN);

    Sample latest() {
        return latest;
    }

    void preparingInputs() {
        latest = new Sample(Phase.INPUTS, 0, 0, Float.NaN);
    }

    void prepared(int done, int total) {
        latest = new Sample(Phase.PREPARING, done, total, .86f + .10f * done / total);
    }

    void publishing() {
        latest = new Sample(Phase.PUBLISHING, 0, 0, .97f);
    }

    void reading(int done, int total) {
        latest = new Sample(Phase.READING, done, total, .05f + .20f * done / total);
    }

    void placing() {
        latest = new Sample(Phase.PLACING, 0, 0, Float.NaN);
    }

    void page(int number, int total) {
        latest = new Sample(Phase.PAGE, number, total, .30f + .54f * (number - 1) / total);
    }

    void verifying() {
        latest = new Sample(Phase.VERIFYING, 0, 0, .85f);
    }
}
