package pl.codelobby.runner.languages.java;

import pl.codelobby.runner.model.SpeedRankingRequest;
import pl.codelobby.runner.model.SpeedRankingResult;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToDoubleFunction;

/**
 * Paired, distribution-free speed ranking with fixed interim looks.
 *
 * <p>Calibration measures the anchor reference against itself and sets the margin
 * {@code delta = minimumRatio >= 1.05}. Every round then measures each distinct program once and the
 * anchor twice (the anchor control), in an order shuffled independently per round with a seeded
 * {@link Random}. A round whose two anchor runs drift apart by more than {@value #MAX_DRIFT} is
 * discarded. For a program, {@code l = log(cpu / control)} per round; its relative time is
 * {@code exp} of the Hodges–Lehmann estimate (median of the Walsh averages) and its interval the
 * matching exact Wilcoxon signed-rank interval.
 *
 * <p>Participant programs are compared directly on within-round differences
 * {@code d_ij = l_i - l_j}: "i is faster than j" when a one-sided Wilcoxon test of
 * {@code d_ij + log delta < 0} is significant, Holm-corrected over every pair and direction.
 * Relations to the anchor use the same margin (TOST for equivalence). Looks happen after
 * {@link #LOOKS} valid rounds and each one spends a fixed share {@link #LOOK_ALPHA} of
 * {@code alpha = 0.05} (Bonferroni over looks), so stopping at the first look where every pair and
 * every relation is decided keeps the overall error rate at 0.05.
 */
final class SpeedRanking {
    /** Valid rounds after which the data are analysed; the last one is the maximum. */
    static final int[] LOOKS = {8, 12, 16, 24};
    /**
     * Alpha spent at each look (sum 0.05). The first look gets the largest share: with 8 rounds the
     * exact signed-rank test cannot go below p = 1/256, so a smaller share could never decide three
     * participants (six Holm hypotheses) there.
     */
    static final double[] LOOK_ALPHA = {0.025, 0.01, 0.0075, 0.0075};
    static final int ROUNDS = LOOKS[LOOKS.length - 1];
    static final double MAX_DRIFT = 1.22;
    static final String ANCHOR = SpeedRankingRequest.References.ANCHOR;
    /** One tail of the displayed (unadjusted, 95 %) interval. */
    private static final double DISPLAY_TAIL = 0.025;
    private static final int CALIBRATION_PAIRS = 12;
    private static final int MAX_CALIBRATION_ATTEMPTS = 48;
    private static final int MAX_DISCARDED_ROUNDS = 48;
    private static final int MAX_EXACT_ROUNDS = 512;
    private static final List<Long> CONTROL = new ArrayList<>();
    private static final Comparator<List<Long>> KEY_ORDER = (left, right) -> {
        for (int i = 0; i < Math.min(left.size(), right.size()); i++) {
            int compared = Long.compare(left.get(i), right.get(i));
            if (compared != 0) return compared;
        }
        return Integer.compare(left.size(), right.size());
    };
    private static final Map<Integer, double[]> NULL_CDF = new ConcurrentHashMap<>();

    private SpeedRanking() {}

    enum Relation { FASTER, EQUIVALENT, SLOWER, UNDECIDED }

    record Sample(double cpuMs, double relativeTime) {}

    /** The ranking at one look and whether every pair and relation is already decided. */
    record Look(SpeedRankingResult result, boolean decided) {}

    private record Score(double cpuMs, double estimate, double lower, double upper, Relation relation,
            double[] logs) {}

    private record Hypothesis(int faster, int slower, double p) {}

    static <P> SpeedRankingResult benchmark(P reference, Map<List<Long>, P> programs, long seed,
            ToDoubleFunction<P> measure) {
        return benchmark(reference, programs, Map.of(), seed, measure);
    }

    /** referenceNames: the sample id of each additional reference and the name it is reported under. */
    static <P> SpeedRankingResult benchmark(P reference, Map<List<Long>, P> programs, Map<Long, String> referenceNames,
            long seed, ToDoubleFunction<P> measure) {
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
        var keys = new ArrayList<>(programs.keySet());
        keys.sort(KEY_ORDER);
        var samples = new LinkedHashMap<List<Long>, List<Sample>>();
        keys.forEach(ids -> samples.put(ids, new ArrayList<>()));
        // Every round: each program once and the anchor control twice, in a fresh random order.
        var order = new ArrayList<List<Long>>(keys);
        order.add(CONTROL);
        order.add(CONTROL);
        var random = new Random(seed);
        int valid = 0;
        int discarded = 0;
        int look = 0;
        var controls = new ArrayList<Double>();
        while (discarded < MAX_DISCARDED_ROUNDS) {
            Collections.shuffle(order, random);
            var round = new LinkedHashMap<List<Long>, Double>();
            var anchor = new double[2];
            int anchorRuns = 0;
            for (var ids : order) {
                if (ids == CONTROL) {
                    double cpu = measure.applyAsDouble(reference);
                    if (!usable(cpu)) return SpeedRankingResult.unavailable(valid, discarded, "REFERENCE_FAILED");
                    anchor[anchorRuns++] = cpu;
                } else {
                    double cpu = measure.applyAsDouble(programs.get(ids));
                    if (!usable(cpu)) {
                        return SpeedRankingResult.unavailable(valid, discarded, "SOLUTION_RECHECK_FAILED");
                    }
                    round.put(ids, cpu);
                }
            }
            if (drift(anchor[0], anchor[1]) > MAX_DRIFT) {
                discarded++;
                continue;
            }
            double control = Math.sqrt(anchor[0] * anchor[1]);
            controls.add(control);
            round.forEach((ids, cpu) -> samples.get(ids).add(new Sample(cpu, cpu / control)));
            valid++;
            if (valid == LOOKS[look]) {
                var analysis = analyze(samples, margin, LOOK_ALPHA[look], discarded,
                        median(controls), referenceNames, seed);
                if (analysis.decided() || look == LOOKS.length - 1) return analysis.result();
                look++;
            }
        }
        return SpeedRankingResult.unavailable(valid, discarded, "REFERENCE_UNSTABLE");
    }

    private static boolean usable(double sample) {
        return Double.isFinite(sample) && sample > 0;
    }

    private static double drift(double first, double second) {
        return Math.max(first, second) / Math.min(first, second);
    }

    static double calibratedMargin(List<Double> first, List<Double> second) {
        double a = median(first);
        double b = median(second);
        return Math.max(1.05, Math.max(a, b) / Math.min(a, b));
    }

    /** Analyses complete rounds with the alpha of the look that has exactly that many rounds. */
    static SpeedRankingResult calculate(Map<List<Long>, List<Sample>> samples, double margin, int discarded) {
        int rounds = samples.values().iterator().next().size();
        double alpha = LOOK_ALPHA[LOOK_ALPHA.length - 1];
        for (int i = 0; i < LOOKS.length; i++) if (LOOKS[i] == rounds) alpha = LOOK_ALPHA[i];
        return analyze(samples, margin, alpha, discarded, null, Map.of(), null).result();
    }

    static Look analyze(Map<List<Long>, List<Sample>> samples, double margin, double alpha, int discarded,
            Double baselineCpuMs, Map<Long, String> referenceNames, Long seed) {
        if (samples.isEmpty()) throw new IllegalArgumentException("No programs");
        int rounds = samples.values().iterator().next().size();
        if (rounds < 1 || rounds > MAX_EXACT_ROUNDS) throw new IllegalArgumentException("Unsupported round count");
        double[] cdf = signedRankCdf(rounds);
        double logMargin = Math.log(margin);
        int displayTail = criticalCount(cdf, DISPLAY_TAIL);

        var scores = new LinkedHashMap<List<Long>, Score>();
        boolean decided = true;
        for (var program : samples.entrySet()) {
            var values = program.getValue();
            if (values.size() != rounds) throw new IllegalArgumentException("Incomplete speed rounds");
            double[] logs = values.stream().mapToDouble(sample -> Math.log(sample.relativeTime())).toArray();
            double[] walsh = walshAverages(logs);
            int last = walsh.length - 1;
            double lower = displayTail < 0 ? walsh[0] : walsh[displayTail];
            double upper = displayTail < 0 ? walsh[last] : walsh[last - displayTail];
            var relation = relation(walsh, cdf, logMargin, alpha);
            decided &= relation != Relation.UNDECIDED;
            scores.put(program.getKey(), new Score(median(values.stream().map(Sample::cpuMs).toList()),
                    Math.exp(median(walsh)), Math.exp(lower), Math.exp(upper), relation, logs));
        }

        // Direct pairwise tests between participant programs, Holm-corrected over pairs and directions.
        var participants = scores.keySet().stream().filter(ids -> entrants(ids) > 0).toList();
        int count = participants.size();
        boolean[][] faster = new boolean[count][count];
        boolean[][] equivalent = new boolean[count][count];
        var hypotheses = new ArrayList<Hypothesis>();
        for (int i = 0; i < count; i++) {
            for (int j = i + 1; j < count; j++) {
                double[] first = scores.get(participants.get(i)).logs();
                double[] second = scores.get(participants.get(j)).logs();
                double[] difference = new double[rounds];
                for (int round = 0; round < rounds; round++) difference[round] = first[round] - second[round];
                double[] walsh = walshAverages(difference);
                hypotheses.add(new Hypothesis(i, j, cdf[countAtLeast(walsh, -logMargin)]));
                hypotheses.add(new Hypothesis(j, i, cdf[countAtMost(walsh, logMargin)]));
                equivalent[i][j] = cdf[countAtMost(walsh, -logMargin)] <= alpha
                        && cdf[countAtLeast(walsh, logMargin)] <= alpha;
            }
        }
        hypotheses.sort(Comparator.comparingDouble(Hypothesis::p));
        for (int step = 0; step < hypotheses.size(); step++) {
            var hypothesis = hypotheses.get(step);
            if (hypothesis.p() > alpha / (hypotheses.size() - step)) break;
            faster[hypothesis.faster()][hypothesis.slower()] = true;
        }
        for (int i = 0; i < count; i++) {
            for (int j = i + 1; j < count; j++) {
                decided &= faster[i][j] || faster[j][i] || equivalent[i][j];
            }
        }

        int total = scores.keySet().stream().mapToInt(SpeedRanking::entrants).sum();
        var entries = new ArrayList<SpeedRankingResult.Entry>();
        var references = new ArrayList<SpeedRankingResult.Reference>();
        if (baselineCpuMs != null) {
            references.add(new SpeedRankingResult.Reference(ANCHOR, baselineCpuMs, 1, 1, 1,
                    Relation.EQUIVALENT.name()));
        }
        for (var program : scores.entrySet()) {
            var ids = program.getKey();
            var score = program.getValue();
            int index = participants.indexOf(ids);
            int ahead = 0;
            int behind = 0;
            for (int other = 0; index >= 0 && other < count; other++) {
                if (faster[other][index]) ahead += entrants(participants.get(other));
                if (faster[index][other]) behind += entrants(participants.get(other));
            }
            for (long id : ids) {
                if (id <= 0) continue;
                entries.add(new SpeedRankingResult.Entry(id, 1 + ahead, total - behind, score.cpuMs(),
                        score.estimate(), score.lower(), score.upper(), score.relation().name()));
            }
            for (long id : ids) {
                var name = referenceNames.get(id);
                if (name != null) {
                    references.add(new SpeedRankingResult.Reference(name, score.cpuMs(),
                            score.estimate(), score.lower(), score.upper(), score.relation().name()));
                }
            }
        }
        entries.sort(Comparator.comparingInt(SpeedRankingResult.Entry::bestRank)
                .thenComparingInt(SpeedRankingResult.Entry::worstRank)
                .thenComparingLong(SpeedRankingResult.Entry::submissionId));
        return new Look(new SpeedRankingResult(rounds, discarded, margin, List.copyOf(entries), null,
                List.copyOf(references), seed), decided);
    }

    /**
     * FASTER / SLOWER: one-sided signed-rank test that the log-ratio is below {@code -log delta} /
     * above {@code log delta}; EQUIVALENT: both TOST tests reject, i.e. the {@code 1 - 2 alpha}
     * interval lies inside {@code [1/delta, delta]}. Ties count against every claim.
     */
    private static Relation relation(double[] walsh, double[] cdf, double logMargin, double alpha) {
        if (cdf[countAtLeast(walsh, -logMargin)] <= alpha) return Relation.FASTER;
        if (cdf[countAtMost(walsh, logMargin)] <= alpha) return Relation.SLOWER;
        if (cdf[countAtMost(walsh, -logMargin)] <= alpha && cdf[countAtLeast(walsh, logMargin)] <= alpha) {
            return Relation.EQUIVALENT;
        }
        return Relation.UNDECIDED;
    }

    /** Sorted pairwise averages (x_i + x_j) / 2 for i <= j. */
    static double[] walshAverages(double[] values) {
        int n = values.length;
        double[] walsh = new double[n * (n + 1) / 2];
        int next = 0;
        for (int i = 0; i < n; i++) {
            for (int j = i; j < n; j++) walsh[next++] = (values[i] + values[j]) / 2;
        }
        Arrays.sort(walsh);
        return walsh;
    }

    private static int countAtLeast(double[] sorted, double bound) {
        int count = 0;
        for (int i = sorted.length - 1; i >= 0 && sorted[i] >= bound; i--) count++;
        return count;
    }

    private static int countAtMost(double[] sorted, double bound) {
        int count = 0;
        for (int i = 0; i < sorted.length && sorted[i] <= bound; i++) count++;
        return count;
    }

    /** Largest t with P(W+ <= t) <= tail, or -1 when no such t exists. */
    private static int criticalCount(double[] cdf, double tail) {
        int critical = -1;
        while (critical + 1 < cdf.length && cdf[critical + 1] <= tail) critical++;
        return critical;
    }

    /** Exact null CDF of the signed-rank statistic W+ for n untied observations: P(W+ <= t). */
    static double[] signedRankCdf(int n) {
        return NULL_CDF.computeIfAbsent(n, rounds -> {
            int max = rounds * (rounds + 1) / 2;
            double[] probability = new double[max + 1];
            probability[0] = 1;
            int top = 0;
            for (int rank = 1; rank <= rounds; rank++) {
                top += rank;
                for (int w = top; w >= 0; w--) {
                    probability[w] = 0.5 * (probability[w] + (w >= rank ? probability[w - rank] : 0));
                }
            }
            double[] cumulative = new double[max + 1];
            double sum = 0;
            for (int w = 0; w <= max; w++) {
                sum += probability[w];
                cumulative[w] = Math.min(1, sum);
            }
            return cumulative;
        });
    }

    private static int entrants(List<Long> ids) {
        return (int) ids.stream().filter(id -> id > 0).count();
    }

    private static double median(List<Double> values) {
        return median(values.stream().mapToDouble(Double::doubleValue).sorted().toArray());
    }

    private static double median(double[] sorted) {
        int middle = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
    }
}
