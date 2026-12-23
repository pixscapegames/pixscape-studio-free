package games.pixscape.studio.service;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Optional monotonic-clock measurements; application startup and project opening have separate totals. */
public final class StartupDiagnostics {
    public static final String PROPERTY = "pixscape.studio.startupDiagnostics";
    private static final long START = System.nanoTime();
    private static final Map<String, Long> DURATIONS = new LinkedHashMap<>();
    private static final Map<String, Long> COUNTS = new LinkedHashMap<>();
    private static final Scope DISABLED = new Scope("", 0);
    private static long projectStart;
    private static long previousFrame;
    private static long longestFrame;
    private static boolean firstFrame;

    private StartupDiagnostics() {
    }

    public static boolean enabled() {
        return Boolean.getBoolean(PROPERTY);
    }

    public static long start() {
        return enabled() ? System.nanoTime() : 0L;
    }

    public static synchronized void record(String name, long started) {
        if (started != 0) {
            DURATIONS.merge(name, System.nanoTime() - started, Long::sum);
        }
    }

    public static Scope measure(String name) {
        return enabled() ? new Scope(name, System.nanoTime()) : DISABLED;
    }

    public static synchronized void mark(String name) {
        if (enabled()) {
            System.out.printf(Locale.ROOT, "STARTUP %s %.3f ms%n", name, (System.nanoTime() - START) / 1e6);
        }
    }

    public static synchronized void count(String name) {
        if (enabled()) {
            COUNTS.merge(name, 1L, Long::sum);
        }
    }

    public static synchronized void beginProject() {
        if (enabled()) {
            projectStart = System.nanoTime();
            longestFrame = 0;
            COUNTS.clear();
            DURATIONS.clear();
            mark("project-open-start");
        }
    }

    public static synchronized void frame() {
        if (!enabled()) {
            return;
        }
        long now = System.nanoTime();
        if (previousFrame != 0) {
            longestFrame = Math.max(longestFrame, now - previousFrame);
        }
        previousFrame = now;
        if (!firstFrame) {
            firstFrame = true;
            mark("first-ui-frame-drawn");
            report("application");
        }
    }

    public static synchronized void projectReady() {
        if (enabled() && projectStart != 0) {
            System.out.printf(Locale.ROOT, "PROJECT first-scene-frame %.3f ms; longest-frame-gap %.3f ms%n",
                    (System.nanoTime() - projectStart) / 1e6, longestFrame / 1e6);
            report("project");
            projectStart = 0;
        }
    }

    private static void report(String kind) {
        DURATIONS.forEach((name, ns) -> System.out.printf(Locale.ROOT, "%s step %s %.3f ms%n", kind, name, ns / 1e6));
        COUNTS.forEach((name, count) -> System.out.println(kind + " count " + name + " " + count));
    }

    public static final class Scope implements AutoCloseable {
        private final String name;
        private final long started;

        private Scope(String name, long started) {
            this.name = name;
            this.started = started;
        }

        @Override
        public void close() {
            if (started != 0) {
                synchronized (StartupDiagnostics.class) {
                    DURATIONS.merge(name, System.nanoTime() - started, Long::sum);
                }
            }
        }
    }
}
