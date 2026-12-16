package pl.codelobby.runner.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Fully specified ranking cohort, supplied by the backend after the lobby closes. */
public record SpeedRankingRequest(String id, FrozenSubmission reference, List<Entrant> entrants,
        Map<String, List<SubmissionFile>> references) {
    public SpeedRankingRequest {
        references = References.copy(references);
    }

    public record Entrant(long submissionId, List<SubmissionFile> files) {}

    public record SingleReference(String id, FrozenSubmission reference, List<Entrant> entrants) {}

    public record ReferenceCheck(FrozenSubmission reference, Map<String, List<SubmissionFile>> references) {
        public ReferenceCheck {
            references = References.copy(references);
        }
    }

    /**
     * Additional references measured beside the anchor reference ({@value #ANCHOR}), by name: up to
     * {@value #MAX}, named like FAST, SLOW or R2. Each one is benchmarked as a sample with its own
     * negative id, so it gets a relative time but never a place among the participants.
     */
    public static final class References {
        public static final int MAX = 4;
        public static final String ANCHOR = "MEDIUM";
        private static final Pattern NAME = Pattern.compile("[A-Z][A-Z0-9_]{0,23}");

        private References() {}

        static Map<String, List<SubmissionFile>> copy(Map<String, List<SubmissionFile>> references) {
            if (references == null) return Map.of();
            if (references.size() > MAX) throw new IllegalArgumentException("Too many additional references");
            var sorted = new TreeMap<String, List<SubmissionFile>>();
            references.forEach((name, files) -> {
                if (name == null || ANCHOR.equals(name) || !NAME.matcher(name).matches() || files == null) {
                    throw new IllegalArgumentException("Invalid additional reference");
                }
                sorted.put(name, List.copyOf(files));
            });
            return Collections.unmodifiableMap(sorted);
        }

        /** Sample ids for the references, in name order: -1, -2, … */
        public static Map<String, Long> sampleIds(Map<String, ?> references) {
            var ids = new LinkedHashMap<String, Long>();
            long next = -1;
            for (var name : new TreeMap<>(references).keySet()) ids.put(name, next--);
            return ids;
        }
    }

    @Override
    public String toString() {
        return "SpeedRankingRequest[<redacted>]";
    }
}
