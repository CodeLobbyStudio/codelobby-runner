package pl.codelobby.runner.core;

import java.time.Duration;

import pl.codelobby.runner.model.EvaluationResult;
import pl.codelobby.runner.model.FrozenSubmission;
import pl.codelobby.runner.model.SubmitRequest;

/** Enforces the supplied budget and returns only after verified evaluation and cleanup. */
@FunctionalInterface
public interface EvaluationExecutor {

    EvaluationResult evaluate(SubmitRequest request, Duration remainingBudget);

    default EvaluationResult evaluateFrozen(FrozenSubmission input, Duration remainingBudget) {
        throw new ExecutionUnavailableException();
    }

    /**
     * Grades with every time limit multiplied by {@code limitScale}: a busy engine inflates CPU time.
     * Executors that cannot widen limits grade with the task's own.
     */
    default EvaluationResult evaluate(SubmitRequest request, Duration remainingBudget, double limitScale) {
        return evaluate(request, remainingBudget);
    }

    default EvaluationResult evaluateFrozen(FrozenSubmission input, Duration remainingBudget, double limitScale) {
        return evaluateFrozen(input, remainingBudget);
    }
}
