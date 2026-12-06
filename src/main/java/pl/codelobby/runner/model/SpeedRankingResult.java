package pl.codelobby.runner.model;

import java.util.List;

public record SpeedRankingResult(int rounds, int discardedRounds, Double minimumRatio,
        List<Entry> entries, String reason) {
    public record Entry(long submissionId, int bestRank, int worstRank, double cpuMs,
            double relativeTime, double lower, double upper) {}

    public static SpeedRankingResult unavailable(int rounds, int discarded, String reason) {
        return new SpeedRankingResult(rounds, discarded, null, List.of(), reason);
    }
}
