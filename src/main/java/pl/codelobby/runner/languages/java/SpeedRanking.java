package pl.codelobby.runner.languages.java;

import pl.codelobby.runner.model.SpeedRankingResult;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.function.ToDoubleFunction;

/** Simultaneous, distribution-free intervals for median CPU time relative to the reference. */
final class SpeedRanking {
    static final int ROUNDS = 24;
    static final double MAX_DRIFT = 1.22;
    private static final int CALIBRATION_PAIRS = 12;
    private static final int MAX_CALIBRATION_ATTEMPTS = 48;
    private static final int MAX_DISCARDED_ROUNDS = 48;
    private static final double TABLE_ERROR = 0.02;

    private SpeedRanking() {}

    record Sample(double cpuMs, double relativeTime) {}
    private record Score(double cpuMs, double median, double lower, double upper) {}

    static <P> SpeedRankingResult benchmark(P reference, Map<List<Long>, P> programs,
            Random random, ToDoubleFunction<P> measure) {
        var firstCopy = new ArrayList<Double>();
        var secondCopy = new ArrayList<Double>();
        for (int attempt = 0; attempt < MAX_CALIBRATION_ATTEMPTS && firstCopy.size() < CALIBRATION_PAIRS; attempt++) {
            double first = measure.applyAsDouble(reference);
            double second = measure.applyAsDouble(reference);
            if (!usable(first) || !usable(second)) return SpeedRankingResult.unavailable(0, 0, "REFERENCE_FAILED");
            if (drift(first, second) > MAX_DRIFT) continue;
            double control = Math.sqrt(first * second);
            boolean swap = firstCopy.size() % 2 == 1;
            firstCopy.add((swap ? second : first) / control);
            secondCopy.add((swap ? first : second) / control);
        }
        if (firstCopy.size() < CALIBRATION_PAIRS) {
            return SpeedRankingResult.unavailable(0, 0, "REFERENCE_UNSTABLE");
        }

        double margin = calibratedMargin(firstCopy, secondCopy);
        var samples = new LinkedHashMap<List<Long>, List<Sample>>();
        programs.keySet().forEach(ids -> samples.put(ids, new ArrayList<>()));
        var order = new ArrayList<>(programs.keySet());
        int valid = 0;
        int discarded = 0;
        while (valid < ROUNDS && discarded < MAX_DISCARDED_ROUNDS) {
            double before = measure.applyAsDouble(reference);
            if (!usable(before)) return SpeedRankingResult.unavailable(valid, discarded, "REFERENCE_FAILED");
            Collections.shuffle(order, random);
            var round = new LinkedHashMap<List<Long>, Double>();
            for (var ids : order) {
                double cpu = measure.applyAsDouble(programs.get(ids));
                if (!usable(cpu)) return SpeedRankingResult.unavailable(valid, discarded, "SOLUTION_RECHECK_FAILED");
                round.put(ids, cpu);
            }
            double after = measure.applyAsDouble(reference);
            if (!usable(after)) return SpeedRankingResult.unavailable(valid, discarded, "REFERENCE_FAILED");
            if (drift(before, after) > MAX_DRIFT) {
                discarded++;
                continue;
            }
            double control = Math.sqrt(before * after);
            round.forEach((ids, cpu) -> samples.get(ids).add(new Sample(cpu, cpu / control)));
            valid++;
        }
        return valid == ROUNDS ? calculate(samples, margin, discarded)
                : SpeedRankingResult.unavailable(valid, discarded, "REFERENCE_UNSTABLE");
    }

    private static boolean usable(double sample) {
        return Double.isFinite(sample) && sample > 0;
    }

    private static double drift(double first, double second) {
        return Math.max(first, second) / Math.min(first, second);
    }

    static double calibratedMargin(List<Double> first, List<Double> second) {
        double a = median(first.stream().sorted().toList());
        double b = median(second.stream().sorted().toList());
        return Math.max(1.05, Math.max(a, b) / Math.min(a, b));
    }

    static SpeedRankingResult calculate(Map<List<Long>, List<Sample>> samples, double margin, int discarded) {
        var scores = new LinkedHashMap<List<Long>, Score>();
        int tail = intervalTail(ROUNDS, samples.size());
        int total = samples.keySet().stream().mapToInt(List::size).sum();
        samples.forEach((ids, rounds) -> {
            if (rounds.size() != ROUNDS) throw new IllegalArgumentException("Incomplete speed rounds");
            var ratios = rounds.stream().map(Sample::relativeTime).sorted().toList();
            var cpu = rounds.stream().map(Sample::cpuMs).sorted().toList();
            scores.put(ids, new Score(median(cpu), median(ratios),
                    ratios.get(tail - 1), ratios.get(ratios.size() - tail)));
        });
        var entries = new ArrayList<SpeedRankingResult.Entry>();
        scores.forEach((ids, score) -> {
            int faster = 0;
            int slower = 0;
            for (var other : scores.entrySet()) {
                if (other.getValue().upper() * margin < score.lower()) faster += other.getKey().size();
                if (score.upper() * margin < other.getValue().lower()) slower += other.getKey().size();
            }
            for (long id : ids) {
                entries.add(new SpeedRankingResult.Entry(id, 1 + faster, total - slower, score.cpuMs(),
                        score.median(), score.lower(), score.upper()));
            }
        });
        entries.sort(Comparator.comparingInt(SpeedRankingResult.Entry::bestRank)
                .thenComparingInt(SpeedRankingResult.Entry::worstRank)
                .thenComparingLong(SpeedRankingResult.Entry::submissionId));
        return new SpeedRankingResult(ROUNDS, discarded, margin, List.copyOf(entries), null);
    }

    private static int intervalTail(int rounds, int scores) {
        long combinations = 1;
        long sum = 0;
        int tail = 0;
        for (int i = 0; i < rounds / 2; i++) {
            sum += combinations;
            if (2.0 * sum / (1L << rounds) > TABLE_ERROR / scores) break;
            tail = i + 1;
            combinations = combinations * (rounds - i) / (i + 1);
        }
        if (tail < 1) throw new IllegalArgumentException("Too few independent rounds");
        return tail;
    }

    private static double median(List<Double> sorted) {
        int middle = sorted.size() / 2;
        return (sorted.get(middle - 1) + sorted.get(middle)) / 2;
    }
}
