package pl.codelobby.runner.model;

import java.util.Map;

/** Private backend envelope, containing the organizer's already materialized cases. */
public record FrozenSubmission(SubmitRequest request, Map<String, String> suites) {
    @Override
    public String toString() {
        return "FrozenSubmission[<redacted>]";
    }
}
