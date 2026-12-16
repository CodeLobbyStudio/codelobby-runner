package pl.codelobby.runner.model;

import java.util.List;

/**
 * Speed ranking of one lobby. {@code seed} (optional) seeds the per-round random measurement order;
 * {@code relation} (optional) compares a program with the anchor reference using the margin
 * {@code minimumRatio}: one of {@code FASTER}, {@code EQUIVALENT}, {@code SLOWER} or {@code UNDECIDED}.
 */
public record SpeedRankingResult(int rounds, int discardedRounds, Double minimumRatio,
        List<Entry> entries, String reason, List<Reference> references, Long seed) {
    public SpeedRankingResult(int rounds, int discardedRounds, Double minimumRatio,
            List<Entry> entries, String reason, List<Reference> references) {
        this(rounds, discardedRounds, minimumRatio, entries, reason, references, null);
    }

    public record Entry(long submissionId, int bestRank, int worstRank, double cpuMs,
            double relativeTime, double lower, double upper, String relation) {
        public Entry(long submissionId, int bestRank, int worstRank, double cpuMs,
                double relativeTime, double lower, double upper) {
            this(submissionId, bestRank, worstRank, cpuMs, relativeTime, lower, upper, null);
        }
    }

    public record Reference(String level, double cpuMs, double relativeTime, double lower, double upper,
            String relation) {
        public Reference(String level, double cpuMs, double relativeTime, double lower, double upper) {
            this(level, cpuMs, relativeTime, lower, upper, null);
        }
    }

    public static SpeedRankingResult unavailable(int rounds, int discarded, String reason) {
        return new SpeedRankingResult(rounds, discarded, null, List.of(), reason, List.of(), null);
    }
}
