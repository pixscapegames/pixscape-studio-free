package games.pixscape.studio.service.atlas;

import com.badlogic.gdx.tools.texturepacker.TexturePacker;

/**
 * Single writer per scene request. The render thread only reads the last immutable sample.
 * Fractions partition the atlas step, independent of TexturePacker's nested weights.
 */
public class AtlasPackProgress extends TexturePacker.ProgressListener {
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
    private int depth;
    private int stage;
    private int written;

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

    // libgdx-texturepacker 1.14.2.0, single scale: pack / scale / stage / page.
    // The packer sets total AFTER entering the pages stage, before its first child.
    @Override
    public void start(float portion) {
        super.start(portion);
        depth++;
        if (depth == 3) {
            switch (++stage) {
                case 1 -> latest = new Sample(Phase.READING, 0, 0, .05f);
                case 2 -> latest = new Sample(Phase.PLACING, 0, 0, Float.NaN);
            }
        } else if (depth == 4 && stage == 3 && getTotal() > written) {
            latest = new Sample(Phase.PAGE, written + 1, getTotal(), .30f + .54f * written / getTotal());
        }
    }

    @Override
    public boolean update(int count, int total) {
        if (depth == 3 && total > 0) {
            if (stage == 1) {
                latest = new Sample(Phase.READING, count, total, .05f + .20f * count / total);
            } else if (stage == 3) {
                // Only this outer update follows bleeding and PNG encoding. Rectangles at
                // depth four and their end() still belong to the current page.
                written = count;
                if (written == total) {
                    latest = new Sample(Phase.VERIFYING, 0, 0, .85f);
                }
            }
        }
        return super.update(count, total);
    }

    @Override
    public void end() {
        super.end();
        depth--;
    }

    @Override
    public void progress(float value) {
        // The global weight cannot identify a page or a completed write.
    }
}
