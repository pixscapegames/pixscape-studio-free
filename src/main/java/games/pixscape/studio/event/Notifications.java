package games.pixscape.studio.event;

/** Run independent observers once each, retaining the original diagnostic. */
public final class Notifications {
    private Throwable first;

    public void run(Runnable observer) {
        try {
            observer.run();
        } catch (Throwable problem) {
            record(problem instanceof IllegalStateException || problem instanceof Error
                    ? problem : new IllegalStateException("Notification failed", problem));
        }
    }

    public void record(Throwable problem) {
        if (first == null) {
            first = problem;
        } else if (first != problem) {
            first.addSuppressed(problem);
        }
    }

    public Throwable failure() {
        return first;
    }

    public void check() {
        if (first instanceof Error error) {
            throw error;
        }
        if (first instanceof RuntimeException failure) {
            throw failure;
        }
        if (first != null) {
            throw new IllegalStateException(first);
        }
    }
}
