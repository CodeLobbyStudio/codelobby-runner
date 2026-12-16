package pl.codelobby.runner.core;

/**
 * How long one grade keeps an engine slot, as exponentially weighted averages of recent grades: one of
 * all grades and one of grades that ran while the engine was busy. Estimates use the busy one, because
 * a lobby's grades arrive together; until enough busy grades were seen, a quiet average is scaled by the
 * slowdown measured under load (about ×1.3–1.5 per grade with one sandbox per physical core).
 */
final class GradeStatistics {

    /** Default for a grade without the per-submission benchmark: two generators, two suites, one compile. */
    static final double DEFAULT_SECONDS = 12.0;
    /** A quiet grade's time scaled to a busy engine, until busy grades were measured. */
    static final double QUIET_TO_BUSY = 1.5;
    /** Busy grades needed before their average is trusted. */
    static final int BUSY_SAMPLES = 5;
    /** Weight of the newest grade; about the last twenty grades shape an average. */
    private static final double WEIGHT = 0.1;

    private final double quietToBusy;
    private final Average all = new Average();
    private final Average busy = new Average();

    /** {@code engineShared}: false for a single slot, where every grade already runs alone. */
    GradeStatistics(boolean engineShared) {
        this.quietToBusy = engineShared ? QUIET_TO_BUSY : 1;
    }

    synchronized void record(long nanos, boolean busyEngine) {
        if (nanos <= 0) {
            return;
        }
        double seconds = nanos / 1_000_000_000.0;
        all.add(seconds);
        if (busyEngine) busy.add(seconds);
    }

    synchronized double secondsPerGrade() {
        if (busy.samples >= BUSY_SAMPLES) return busy.value;
        return all.samples == 0 ? DEFAULT_SECONDS : all.value * quietToBusy;
    }

    synchronized long samples() {
        return all.samples;
    }

    private static final class Average {
        double value;
        long samples;

        void add(double seconds) {
            // The first grades replace the default instead of being averaged with a guess.
            value = samples < 5 ? (value * samples + seconds) / (samples + 1) : value + WEIGHT * (seconds - value);
            samples++;
        }
    }
}
