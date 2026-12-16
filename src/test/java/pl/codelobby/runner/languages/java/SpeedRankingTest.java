package pl.codelobby.runner.languages.java;

import org.junit.jupiter.api.Test;
import pl.codelobby.runner.model.SpeedRankingResult;
import pl.codelobby.runner.model.SpeedRankingRequest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpeedRankingTest {
    private static final double EPSILON = 1e-9;

    @Test
    void keepsDiscardingDriftingRoundsAndStopsAtTheFirstDecisiveLook() {
        var referenceReads = new java.util.concurrent.atomic.AtomicInteger();
        var result = SpeedRanking.benchmark("reference", Map.of(List.of(1L), "fast", List.of(2L), "slow"),
                1L, program -> {
                    if ("fast".equals(program)) return 100;
                    if ("slow".equals(program)) return 180;
                    int read = referenceReads.getAndIncrement();
                    return read >= 24 && read < 84 && read % 2 == 1 ? 160 : 100;
                });
        assertEquals(8, result.rounds());
        assertEquals(30, result.discardedRounds());
        assertEquals(List.of(1, 2), result.entries().stream().map(SpeedRankingResult.Entry::bestRank).toList());
        assertEquals(List.of("EQUIVALENT", "SLOWER"),
                result.entries().stream().map(SpeedRankingResult.Entry::relation).toList());
    }

    @Test
    void calibratesMedianNoiseWithoutInflatingTheMarginForOneAcceptedOutlier() {
        assertEquals(1.05, SpeedRanking.calibratedMargin(
                List.of(1.0, 1.0, 1.0, 1.10), List.of(1.0, 1.0, 1.0, 0.91)));
    }

    @Test
    void measuresReferencesAlongsideParticipantsWithoutGivingReferencesPlaces() {
        var result = SpeedRanking.benchmark(100.0, Map.of(
                List.of(1L, 2L, -1L), 70.0,
                List.of(3L), 120.0,
                List.of(-2L), 220.0),
                Map.of(-1L, "FAST", -2L, "SLOW"),
                1L, Double::doubleValue);
        assertEquals(List.of("1–2", "1–2", "3–3"), result.entries().stream()
                .map(row -> row.bestRank() + "–" + row.worstRank()).toList());
        var references = byLevel(result);
        assertEquals(0.7, references.get("FAST").relativeTime(), EPSILON);
        assertEquals(1.0, references.get("MEDIUM").relativeTime(), EPSILON);
        assertEquals(2.2, references.get("SLOW").relativeTime(), EPSILON);
        assertEquals("FASTER", references.get("FAST").relation());
        assertEquals("EQUIVALENT", references.get("MEDIUM").relation());
        assertEquals("SLOWER", references.get("SLOW").relation());
        assertEquals(8, result.rounds());
    }

    @Test
    void reportsUpToFourNamedReferencesBesideTheAnchor() {
        var references = new LinkedHashMap<String, List<pl.codelobby.runner.model.SubmissionFile>>();
        for (var name : List.of("R5", "R2", "R4", "R1")) references.put(name, List.of());
        var ids = SpeedRankingRequest.References.sampleIds(references);
        assertEquals(Map.of("R1", -1L, "R2", -2L, "R4", -3L, "R5", -4L), ids);

        var result = SpeedRanking.benchmark(100.0, Map.of(
                List.of(1L), 90.0,
                List.of(-1L), 300.0, List.of(-2L), 150.0, List.of(-3L), 80.0, List.of(-4L), 60.0),
                Map.of(-1L, "R1", -2L, "R2", -3L, "R4", -4L, "R5"),
                1L, Double::doubleValue);

        var ratios = byLevel(result);
        var expected = Map.of("MEDIUM", 1.0, "R1", 3.0, "R2", 1.5, "R4", 0.8, "R5", 0.6);
        assertEquals(expected.keySet(), ratios.keySet());
        expected.forEach((level, ratio) -> assertEquals(ratio, ratios.get(level).relativeTime(), EPSILON));
        assertEquals(1, result.entries().size());
    }

    @Test
    void rejectsTooManyOrBadlyNamedReferences() {
        var five = new java.util.HashMap<String, List<pl.codelobby.runner.model.SubmissionFile>>();
        for (var name : List.of("R1", "R2", "R3", "R4", "R5")) five.put(name, List.of());
        assertThrows(IllegalArgumentException.class, () -> new SpeedRankingRequest("id", null, List.of(), five));
        for (var name : List.of("MEDIUM", "r1", "1R", "R-1")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new SpeedRankingRequest.ReferenceCheck(null, Map.of(name, List.of())));
        }
        assertEquals(List.of("FAST", "SLOW"), List.copyOf(new SpeedRankingRequest.ReferenceCheck(null,
                Map.of("SLOW", List.of(), "FAST", List.of())).references().keySet()));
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
    void noisyCloseParticipantsStayUnresolved() {
        var noise = new Random(7);
        var samples = new LinkedHashMap<List<Long>, List<SpeedRanking.Sample>>();
        for (long id = 1; id <= 19; id++) {
            var rounds = new ArrayList<SpeedRanking.Sample>();
            for (int round = 0; round < SpeedRanking.ROUNDS; round++) {
                double relative = (0.90 + id / 100.0) * Math.exp(0.22 * noise.nextGaussian());
                rounds.add(new SpeedRanking.Sample(100 * relative, relative));
            }
            samples.put(List.of(id), rounds);
        }

        var result = SpeedRanking.calculate(samples, 1.05, 0);

        assertEquals(19, result.entries().size());
        for (var entry : result.entries()) {
            assertEquals(1, entry.bestRank());
            assertEquals(19, entry.worstRank());
        }
    }

    /** A/A: identical programs with realistic noise must (almost) never be ranked apart. */
    @Test
    void identicalProgramsAreNotRankedApartUnderRealisticNoise() {
        int trials = 200;
        int falsePositives = 0;
        int decisiveClaims = 0;
        var roundsUsed = new ArrayList<Integer>();
        for (int trial = 0; trial < trials; trial++) {
            var noise = new Random(10_000 + trial);
            var result = SpeedRanking.benchmark(100.0, Map.of(
                    List.of(1L), 100.0, List.of(2L), 100.0, List.of(3L), 100.0),
                    trial, cpu -> cpu * Math.exp(0.05 * noise.nextGaussian()));
            assertEquals(3, result.entries().size(), "trial " + trial);
            roundsUsed.add(result.rounds());
            boolean apart = result.entries().stream().anyMatch(entry -> entry.bestRank() != 1 || entry.worstRank() != 3);
            boolean claimed = result.entries().stream()
                    .anyMatch(entry -> !List.of("EQUIVALENT", "UNDECIDED").contains(entry.relation()));
            if (apart || claimed) falsePositives++;
            if (claimed) decisiveClaims++;
        }
        assertTrue(falsePositives <= trials * 0.05, "false positives: " + falsePositives);
        assertTrue(decisiveClaims <= trials * 0.05, "FASTER/SLOWER for identical programs: " + decisiveClaims);
        assertTrue(roundsUsed.stream().allMatch(rounds -> rounds >= 8 && rounds <= 24));
    }

    @Test
    void clearlySeparatedProgramsStopAtTheFirstLook() {
        for (long seed = 1; seed <= 25; seed++) {
            var noise = new Random(seed * 31);
            var result = SpeedRanking.benchmark(100.0, Map.of(
                    List.of(1L), 100.0, List.of(2L), 150.0, List.of(3L), 300.0),
                    seed, cpu -> cpu * Math.exp(0.02 * noise.nextGaussian()));

            assertEquals(8, result.rounds(), "seed " + seed);
            assertEquals(List.of("1:1–1", "2:2–2", "3:3–3"), result.entries().stream()
                    .map(entry -> entry.submissionId() + ":" + entry.bestRank() + "–" + entry.worstRank()).toList(),
                    "seed " + seed);
            assertEquals(List.of("EQUIVALENT", "SLOWER", "SLOWER"),
                    result.entries().stream().map(SpeedRankingResult.Entry::relation).toList(), "seed " + seed);
            assertEquals(1.5, result.entries().get(1).relativeTime(), 0.05);
            assertEquals(3.0, result.entries().get(2).relativeTime(), 0.1);
        }
    }

    /** The case the interval-overlap method could not separate: 0.78× [0.72–0.93] vs 1.05× [0.95–1.19]. */
    @Test
    void separatesAFasterProgramFromOneNearTheAnchorUnderHeavierNoise() {
        int separated = 0;
        int trials = 40;
        for (long seed = 1; seed <= trials; seed++) {
            var noise = new Random(seed * 17);
            var result = SpeedRanking.benchmark(100.0, Map.of(List.of(1L), 78.0, List.of(2L), 105.0),
                    seed, cpu -> cpu * Math.exp(0.08 * noise.nextGaussian()));
            var ranks = result.entries().stream()
                    .map(entry -> entry.submissionId() + ":" + entry.bestRank() + "–" + entry.worstRank()).toList();
            if (ranks.equals(List.of("1:1–1", "2:2–2"))) separated++;
            assertEquals("FASTER", result.entries().getFirst().relation(), "seed " + seed);
        }
        assertEquals(trials, separated);
    }

    @Test
    void relationsCompareEveryProgramWithTheAnchorUsingTheMargin() {
        var result = SpeedRanking.benchmark(100.0, Map.of(
                List.of(1L), 50.0,
                List.of(2L), 100.0,
                List.of(3L), 104.0,
                List.of(4L), 105.0,
                List.of(5L), 200.0,
                List.of(-1L), 96.0),
                Map.of(-1L, "FAST"), 3L, Double::doubleValue);

        assertEquals(1.05, result.minimumRatio());
        Map<Long, String> relations = result.entries().stream().collect(Collectors.toMap(
                SpeedRankingResult.Entry::submissionId, SpeedRankingResult.Entry::relation));
        assertEquals(Map.of(1L, "FASTER", 2L, "EQUIVALENT", 3L, "EQUIVALENT",
                // Exactly at the margin: neither inside it nor significantly beyond it.
                4L, "UNDECIDED", 5L, "SLOWER"), relations);
        assertEquals("EQUIVALENT", byLevel(result).get("MEDIUM").relation());
        assertEquals("EQUIVALENT", byLevel(result).get("FAST").relation());
        // An undecided relation keeps measuring until the last look.
        assertEquals(SpeedRanking.ROUNDS, result.rounds());

        var noisy = SpeedRanking.calculate(Map.of(List.of(1L), rounds(1.0, 0.3)), 1.05, 0);
        assertEquals("UNDECIDED", noisy.entries().getFirst().relation());
    }

    @Test
    void recordsTheSeedAndShufflesTheOrderOfEveryRoundIncludingTheAnchor() {
        var first = recordOrder(42L);
        var again = recordOrder(42L);
        var other = recordOrder(43L);

        assertEquals(Long.valueOf(42L), first.result().seed());
        assertEquals(first.rounds(), again.rounds());
        assertNotEquals(first.rounds(), other.rounds());
        assertEquals(8, first.rounds().size());
        for (var round : first.rounds()) {
            assertEquals(List.of("a", "anchor", "anchor", "b", "c"), round.stream().sorted().toList());
        }
        assertTrue(first.rounds().stream().distinct().count() > 1, "order must change between rounds");
        var anchorPositions = first.rounds().stream().map(round -> round.indexOf("anchor")).distinct().count();
        assertTrue(anchorPositions > 1, "the anchor control must not always run in the same slot");

        var json = tools.jackson.databind.json.JsonMapper.builder().build().readTree(
                tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(first.result()));
        assertEquals(42L, json.get("seed").asLong());
        assertEquals(8, json.get("rounds").asInt());
        assertEquals("FASTER", json.get("entries").get(0).get("relation").asString());
        assertEquals("EQUIVALENT", json.get("references").get(0).get("relation").asString());
        assertTrue(json.get("entries").get(0).has("relativeTime") && json.get("entries").get(0).has("lower"));
    }

    @Test
    void signedRankNullDistributionMatchesTheExactTable() {
        double[] cdf = SpeedRanking.signedRankCdf(8);
        assertEquals(37, cdf.length);
        assertEquals(1 / 256.0, cdf[0], 1e-15);
        assertEquals(5 / 256.0, cdf[3], 1e-15);
        assertEquals(1.0, cdf[36], 1e-15);
        // Critical value of the two-sided 5 % test for n = 24 is W <= 81.
        double[] large = SpeedRanking.signedRankCdf(24);
        assertTrue(large[81] <= 0.025 && large[82] > 0.025);
    }

    private record Recorded(SpeedRankingResult result, List<List<String>> rounds) {}

    private static Recorded recordOrder(long seed) {
        var calls = new ArrayList<String>();
        var values = Map.of("anchor", 100.0, "a", 50.0, "b", 100.0, "c", 200.0);
        var result = SpeedRanking.benchmark("anchor", Map.of(List.of(1L), "a", List.of(2L), "b", List.of(3L), "c"),
                seed, name -> {
                    calls.add(name);
                    return values.get(name);
                });
        var measured = calls.subList(24, calls.size());
        var rounds = new ArrayList<List<String>>();
        for (int i = 0; i < measured.size(); i += 5) rounds.add(List.copyOf(measured.subList(i, i + 5)));
        return new Recorded(result, rounds);
    }

    private static Map<String, SpeedRankingResult.Reference> byLevel(SpeedRankingResult result) {
        return result.references().stream()
                .collect(Collectors.toMap(SpeedRankingResult.Reference::level, Function.identity()));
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
