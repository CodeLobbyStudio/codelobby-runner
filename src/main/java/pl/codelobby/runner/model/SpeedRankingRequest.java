package pl.codelobby.runner.model;

import java.util.List;

/** Fully specified ranking cohort, supplied by the backend after the lobby closes. */
public record SpeedRankingRequest(String id, FrozenSubmission reference, List<Entrant> entrants) {
    public record Entrant(long submissionId, List<SubmissionFile> files) {}

    @Override
    public String toString() {
        return "SpeedRankingRequest[<redacted>]";
    }
}
