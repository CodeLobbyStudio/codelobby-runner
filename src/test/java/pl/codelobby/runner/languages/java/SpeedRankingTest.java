package pl.codelobby.runner.languages.java;

import org.junit.jupiter.api.Test;
import pl.codelobby.runner.model.SpeedRankingResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SpeedRankingTest {
    @Test
    void retainsTheSameEvidenceRequirementAfterMoreThanTwentyFourDriftingRounds() {
        var referenceReads = new java.util.concurrent.atomic.AtomicInteger();
        var result = SpeedRanking.benchmark("reference", Map.of(List.of(1L), "fast", List.of(2L), "slow"),
                new java.util.Random(1), program -> {
                    if ("fast".equals(program)) return 100;
                    if ("slow".equals(program)) return 180;
                    int read = referenceReads.getAndIncrement();
                    return read >= 24 && read < 84 && read % 2 == 1 ? 160 : 100;
                });
        assertEquals(24, result.rounds());
        assertEquals(30, result.discardedRounds());
        assertEquals(List.of(1, 2), result.entries().stream().map(SpeedRankingResult.Entry::bestRank).toList());
    }

    @Test
    void calibratesMedianNoiseWithoutInflatingTheMarginForOneAcceptedOutlier() {
        assertEquals(1.05, SpeedRanking.calibratedMargin(
                List.of(1.0, 1.0, 1.0, 1.10), List.of(1.0, 1.0, 1.0, 0.91)));
    }

    @Test
    void assignsRangeToCopiesAndSeparatesAStableDifference() {
        var result = SpeedRanking.calculate(Map.of(
                List.of(1L, 2L), rounds(1.0, 0.02),
                List.of(3L), rounds(1.04, 0.02),
                List.of(4L), rounds(1.60, 0.05)), 1.10, 2);

        assertEquals(24, result.rounds());
        assertEquals(2, result.discardedRounds());
        assertEquals(List.of("1–3", "1–3", "1–3", "4–4"), result.entries().stream()
                .map(entry -> entry.bestRank() + "–" + entry.worstRank()).toList());
        assertEquals(result.entries().get(0).cpuMs(), result.entries().get(1).cpuMs());
    }

    @Test
    void wideIntervalsKeepAllNineteenParticipantsUnresolved() {
        var samples = new java.util.LinkedHashMap<List<Long>, List<SpeedRanking.Sample>>();
        for (long id = 1; id <= 19; id++) samples.put(List.of(id), rounds(0.90 + id / 100.0, 0.22));

        var result = SpeedRanking.calculate(samples, 1.05, 0);

        assertEquals(19, result.entries().size());
        for (var entry : result.entries()) {
            assertEquals(1, entry.bestRank());
            assertEquals(19, entry.worstRank());
        }
    }

    private static List<SpeedRanking.Sample> rounds(double median, double spread) {
        var result = new ArrayList<SpeedRanking.Sample>();
        for (int i = 0; i < SpeedRanking.ROUNDS; i++) {
            double relative = median + spread * (2.0 * i / (SpeedRanking.ROUNDS - 1) - 1);
            result.add(new SpeedRanking.Sample(100 * relative, relative));
        }
        return result;
    }
}
