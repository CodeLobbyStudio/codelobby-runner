package pl.codelobby.runner.sandbox.judge0;

import java.nio.charset.StandardCharsets;

import pl.codelobby.runner.model.ExecutionLimits;

/** One controlled source file for the internal client, not the public multi-file Run request. */
public record Judge0Submission(String sourceCode, String stdin, ExecutionLimits limits) {

    public Judge0Submission {
        requireText(sourceCode, 131072);
        requireText(stdin, 65536);
        if (sourceCode.isBlank()) {
            throw new IllegalArgumentException("Invalid Judge0 submission");
        }
        validateLimits(limits);
    }

    /**
     * Twice the task maximum (2 s CPU, 5 s wall): grading on a busy engine doubles the limits. Keep equal
     * to Judge0's MAX_CPU_TIME_LIMIT and MAX_WALL_TIME_LIMIT (dev/judge0/judge0.conf.example).
     */
    static final int MAX_CPU_MS = 4000;
    static final int MAX_WALL_MS = 10000;

    static void validateLimits(ExecutionLimits limits) {
        if (limits == null
                || limits.cpuTimeMs() < 1 || limits.cpuTimeMs() > MAX_CPU_MS
                || limits.wallTimeMs() < limits.cpuTimeMs() || limits.wallTimeMs() > MAX_WALL_MS
                || limits.memoryLimitBytes() < 16000000L || limits.memoryLimitBytes() > 128000000L) {
            throw new IllegalArgumentException("Invalid Judge0 submission");
        }
    }

    private static void requireText(String value, int maxBytes) {
        if (value == null || value.length() > maxBytes
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)
                || value.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IllegalArgumentException("Invalid Judge0 submission text");
        }
    }

    @Override
    public String toString() {
        return "Judge0Submission[sourceCode=<redacted>, stdin=<redacted>, limits=" + limits + "]";
    }
}
