package pl.codelobby.runner.api;

import java.util.Objects;

import pl.codelobby.runner.core.ExecutionQueue;
import pl.codelobby.runner.languages.java.IsolatedJavaExecutor;

/**
 * The executor that performs measured speed-ranking jobs, possibly against a dedicated Judge0 origin.
 * Wrapped in its own type so it never competes with the single {@code EvaluationExecutor} bean.
 *
 * <p>{@code queue} admits the job's engine work: the shared interactive queue when ranking shares the
 * Submit engine (each measurement then runs exclusively, between interactive executions), or a
 * private single-slot queue for a dedicated engine, so ranking never touches interactive admission.
 */
record SpeedRankingEngine(IsolatedJavaExecutor executor, ExecutionQueue queue) {
    SpeedRankingEngine {
        Objects.requireNonNull(executor, "executor");
        Objects.requireNonNull(queue, "queue");
    }
}
