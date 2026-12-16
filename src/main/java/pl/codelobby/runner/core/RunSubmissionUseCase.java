package pl.codelobby.runner.core;

import java.util.HashSet;
import java.util.Objects;

import pl.codelobby.runner.model.RunRequest;
import pl.codelobby.runner.model.RunResponse;
import pl.codelobby.runner.model.RunResult;

/** Coordinates Run validation and execution without depending on HTTP or a sandbox implementation. */
public final class RunSubmissionUseCase {

    private static final String CONTRACT_VERSION = "1.0.0-draft.2";

    private final RunRequestValidator validator;
    private final SubmissionExecutor executor;

    public RunSubmissionUseCase(RunRequestValidator validator, SubmissionExecutor executor) {
        this.validator = Objects.requireNonNull(validator, "validator");
        this.executor = Objects.requireNonNull(executor, "executor");
    }

    public RunResponse execute(RunRequest request) {
        validator.validate(request);
        return response(request, executor.execute(request));
    }

    public static RunResponse response(RunRequest request, RunResult result) {
        if (result == null) {
            throw new IllegalStateException("Executor did not return a result");
        }
        int index = 0;
        var ids = new HashSet<String>();
        for (var suite : request.testSuites()) {
            if (suite.cases().isEmpty()) {
                int first = index;
                while (index < result.testResults().size()) {
                    var actual = result.testResults().get(index);
                    if (!suite.suiteId().equals(actual.suiteId())) break;
                    if (suite.visibility() != actual.visibility() || actual.testId() == null
                            || !actual.testId().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                            || !ids.add(actual.testId()) || ids.size() > 200) throw invalidResult();
                    index++;
                }
                if (index == first) throw invalidResult();
                continue;
            }
            for (var testCase : suite.cases()) {
                if (index >= result.testResults().size()) {
                    throw invalidResult();
                }
                var actual = result.testResults().get(index++);
                if (!suite.suiteId().equals(actual.suiteId()) || !testCase.testId().equals(actual.testId())
                        || !ids.add(actual.testId()) || ids.size() > 200) {
                    throw invalidResult();
                }
            }
        }
        if (index != result.testResults().size()) {
            throw invalidResult();
        }
        return new RunResponse(request.requestId(), request.taskVersionId(), CONTRACT_VERSION, result);
    }

    private static IllegalStateException invalidResult() {
        return new IllegalStateException("Executor result does not match the declared tests");
    }
}
