package pl.codelobby.runner.model;

public record FrozenRun(RunRequest request, String suite) {
    @Override public String toString() { return "FrozenRun[<redacted>]"; }
}
