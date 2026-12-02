package pl.codelobby.runner.languages.java;

import pl.codelobby.runner.core.*;
import pl.codelobby.runner.model.*;
import pl.codelobby.runner.sandbox.judge0.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

/**
 * Two distinct engine sandboxes: host case generation, then participant execution. Only this
 * process compares values.
 */
public final class IsolatedJavaExecutor implements EvaluationExecutor {
    private static final String MAIN = "codelobby.internal.MethodMain";
    private final Judge0Client client;
    private final Supplier<Judge0ArtifactStore> artifacts;
    private final JavaSuiteArchive archives = new JavaSuiteArchive();

    public IsolatedJavaExecutor(Judge0Client client, Supplier<Judge0ArtifactStore> artifacts) {
        this.client = client;
        this.artifacts = artifacts;
    }

    public RunResult run(RunRequest request, Duration left) {
        new RunRequestValidator().validate(request);
        requireMethods(request.testSuites());
        var overlay = new SourceFileOverlay(new RunRequestValidator()).apply(request);
        var state = new State(left);
        var result = evaluate(request.testSuites(), overlay, request.limits(), state, false);
        return new RunResult(
                result.status(),
                passed(result.tests()),
                result.tests().size(),
                result.tests(),
                null,
                null,
                state.cpu,
                state.memory,
                benchmark(BenchmarkState.NOT_REQUESTED, BenchmarkReason.RUN_OPERATION, null),
                GradingIntegrity.EXTERNAL_COMPARISON);
    }

    public EvaluationResult submit(SubmitRequest request, Duration left) {
        new SubmitRequestValidator().validate(request);
        requireMethods(request.testSuites());
        var overlay = new SourceFileOverlay(new RunRequestValidator()).applySubmit(request);
        var state = new State(left);
        var result = evaluate(request.testSuites(), overlay, request.limits(), state, true);
        Benchmark measured =
                result.status() != Verdict.ACCEPTED
                        ? benchmark(
                                BenchmarkState.SKIPPED,
                                BenchmarkReason.EVALUATION_NOT_ACCEPTED,
                                null)
                        : measure(request.testSuites(), request.limits(), state);
        return new EvaluationResult(
                result.status(),
                passed(result.tests()),
                result.tests().size(),
                result.tests(),
                null,
                null,
                state.cpu,
                state.memory,
                measured,
                GradingIntegrity.EXTERNAL_COMPARISON);
    }

    @Override
    public EvaluationResult evaluate(SubmitRequest request, Duration left) {
        return submit(request, left);
    }

    private record Evaluation(Verdict status, List<TestResult> tests) {}

    private record Prepared(
            TestSuite suite, JavaMethod method, List<IsolatedCases.Case> cases, byte[] archive) {}

    private record Execution(
            Judge0Result engine, Judge0SuiteReport report, Judge0SubmissionToken token) {}

    private static final class State {
        final long deadline;
        double buildCpu, buildWall, cpu, wall;
        long memory;
        long vectorBytes, artifactBytes;
        final List<Prepared> repeats = new ArrayList<>();
        boolean measurable = true;
        JavaCompiledArtifacts compiled;

        State(Duration left) {
            if (left == null || left.isZero() || left.isNegative())
                throw new RunDeadlineExceededException();
            deadline = System.nanoTime() + left.toNanos();
        }

        Duration left() {
            long left = deadline - System.nanoTime();
            if (left <= 0) throw new RunDeadlineExceededException();
            return Duration.ofNanos(left);
        }
    }

    public static void requireMethods(List<TestSuite> suites) {
        for (var suite : suites)
            if (!(suite.execution() instanceof JavaMethodExecution))
                throw new RequestValidationException(
                        ValidationErrorCode.INVALID_REQUEST,
                        "ISOLATED_TESTS_REQUIRED: migrate host tests to codelobby.testing.Cases and"
                                + " configure the method");
    }

    private Evaluation evaluate(
            List<TestSuite> suites,
            List<PreparedSourceFile> files,
            ExecutionLimits limits,
            State state,
            boolean capture) {
        var results = new ArrayList<TestResult>();
        Verdict overall = Verdict.ACCEPTED;
        for (var suite : suites) {
            JavaMethodExecution execution = (JavaMethodExecution) suite.execution();
            var host = new ArrayList<PreparedSourceFile>();
            for (var file : files)
                if (suite.testFilePaths().contains(file.path()))
                    host.add(
                            new PreparedSourceFile(
                                    file.path(), FileType.VISIBLE_TEST, file.content()));
            host.add(
                    new PreparedSourceFile(
                            "codelobby/testing/Cases.java",
                            FileType.READ_ONLY,
                            resource("Cases.java")));
            var hostPlan =
                    new JavaSuitePlan(
                            suite.suiteId(),
                            execution.mainClass(),
                            host,
                            suite.cases().stream().map(TestCaseDefinition::testId).toList());
            Execution generated =
                    execute(
                            archives.isolated(hostPlan, buildCpu(state), buildWall(state), null),
                            new ExecutionLimits(2000, 5000, limits.memoryLimitBytes()),
                            state);
            List<IsolatedCases.Case> cases;
            try {
                if (verdict(generated.engine()) != Verdict.ACCEPTED
                        || !available(generated.report()))
                    throw new IOException("Invalid host generator");
                cases = IsolatedCases.host(generated.report().content(), suite, execution.method());
                state.vectorBytes += IsolatedCases.weight(cases);
                if (state.vectorBytes > 32L * 1024 * 1024)
                    throw new IOException("Request vector limit");
            } catch (IOException failure) {
                throw new RequestValidationException(
                        ValidationErrorCode.INVALID_REQUEST, "INVALID_ISOLATED_HOST_TESTS");
            } finally {
                delete(generated.token(), state);
            }
            var participant =
                    new ArrayList<>(
                            files.stream()
                                    .filter(
                                            f ->
                                                    f.type() == FileType.EDITABLE
                                                            || f.type() == FileType.READ_ONLY)
                                    .toList());
            participant.add(
                    new PreparedSourceFile(
                            "codelobby/internal/MethodMain.java",
                            FileType.VISIBLE_TEST,
                            resource("MethodMain.java")));
            byte[] input;
            try {
                input = IsolatedCases.input(cases, execution.method());
            } catch (IOException failure) {
                throw new ExecutionUnavailableException();
            }
            var plan =
                    new JavaSuitePlan(
                            suite.suiteId(),
                            MAIN,
                            participant,
                            cases.stream().map(IsolatedCases.Case::id).toList());
            int cpu = (int) Math.floor(limits.cpuTimeMs() - state.cpu);
            int wall = (int) Math.floor(limits.wallTimeMs() - state.wall);
            if (cpu < 1 || wall < 1) {
                results.addAll(notRun(suite));
                overall = SuiteEvaluation.higherPriority(overall, Verdict.TIME_LIMIT_EXCEEDED);
                continue;
            }
            byte[] participantArchive =
                    state.compiled == null
                            ? archives.isolated(plan, buildCpu(state), buildWall(state), input)
                            : new JavaCompiledSuiteArchive().create(state.compiled, MAIN, input);
            var run =
                    execute(
                            participantArchive,
                            new ExecutionLimits(
                                    Math.min(cpu, wall), wall, limits.memoryLimitBytes()),
                            state);
            Verdict verdict = verdict(run.engine());
            List<TestResult> tests = notRun(suite);
            try {
                if (verdict == Verdict.ACCEPTED) {
                    if (!available(run.report())) verdict = Verdict.EXECUTION_ERROR;
                    else
                        try {
                            tests =
                                    IsolatedCases.compare(
                                            run.report().content(),
                                            suite,
                                            execution.method(),
                                            cases);
                            for (var test : tests)
                                verdict =
                                        SuiteEvaluation.higherPriority(
                                                verdict, Verdict.valueOf(test.status().name()));
                        } catch (IOException failure) {
                            verdict = Verdict.EXECUTION_ERROR;
                        }
                }
                if (run.engine().status() != Judge0Status.COMPILATION_ERROR) {
                    if (run.engine().cpuTimeMs() == null
                            || run.engine().wallTimeMs() == null
                            || run.engine().memoryBytes() == null)
                        throw new ExecutionUnavailableException();
                    state.cpu += run.engine().cpuTimeMs();
                    state.wall += run.engine().wallTimeMs();
                    state.memory = Math.max(state.memory, run.engine().memoryBytes());
                }
                if (state.cpu > limits.cpuTimeMs() || state.wall > limits.wallTimeMs())
                    verdict = SuiteEvaluation.higherPriority(verdict, Verdict.TIME_LIMIT_EXCEEDED);
                if (state.compiled == null
                        && run.engine().status() != Judge0Status.COMPILATION_ERROR) {
                    try {
                        var snapshot = artifacts.get().fetch(run.token(), state.left());
                        var classes =
                                JavaCompiledArtifacts.read(snapshot.content(), snapshot.sha256());
                        state.artifactBytes += classes.byteCount();
                        if (state.artifactBytes > 8L * 1024 * 1024)
                            throw new IllegalArgumentException("Artifact budget");
                        state.compiled = classes;
                    } catch (Judge0ArtifactException | IllegalArgumentException failure) {
                        state.measurable = false;
                    }
                }
                if (capture && verdict == Verdict.ACCEPTED && state.compiled != null) {
                    var repeat = new JavaCompiledSuiteArchive().create(state.compiled, MAIN, input);
                    state.repeats.add(new Prepared(suite, execution.method(), cases, repeat));
                }
            } finally {
                delete(run.token(), state);
            }
            results.addAll(tests);
            overall = SuiteEvaluation.higherPriority(overall, verdict);
        }
        state.left();
        return new Evaluation(overall, results);
    }

    private Benchmark measure(List<TestSuite> suites, ExecutionLimits limits, State state) {
        if (!state.measurable || state.repeats.size() != suites.size())
            return benchmark(BenchmarkState.FAILED, BenchmarkReason.MEASUREMENT_UNAVAILABLE, null);
        var times = new ArrayList<Double>();
        var memories = new ArrayList<Long>();
        for (int round = 0; round < 7; round++) {
            double cpu = 0, wall = 0;
            long memory = 0;
            for (var prepared : state.repeats) {
                if (cpu >= limits.cpuTimeMs() || wall >= limits.wallTimeMs())
                    return benchmark(BenchmarkState.FAILED, BenchmarkReason.BUDGET_EXCEEDED, null);
                var outcome =
                        execute(
                                prepared.archive(),
                                new ExecutionLimits(
                                        (int) Math.floor(limits.cpuTimeMs() - cpu),
                                        (int) Math.floor(limits.wallTimeMs() - wall),
                                        limits.memoryLimitBytes()),
                                state);
                try {
                    if (verdict(outcome.engine()) != Verdict.ACCEPTED
                            || !available(outcome.report()))
                        return benchmark(
                                BenchmarkState.FAILED,
                                BenchmarkReason.MEASUREMENT_UNAVAILABLE,
                                null);
                    var tests =
                            IsolatedCases.compare(
                                    outcome.report().content(),
                                    prepared.suite(),
                                    prepared.method(),
                                    prepared.cases());
                    if (passed(tests) != tests.size()
                            || outcome.engine().cpuTimeMs() == null
                            || outcome.engine().wallTimeMs() == null
                            || outcome.engine().memoryBytes() == null)
                        return benchmark(
                                BenchmarkState.FAILED,
                                BenchmarkReason.MEASUREMENT_UNAVAILABLE,
                                null);
                    cpu += outcome.engine().cpuTimeMs();
                    wall += outcome.engine().wallTimeMs();
                    memory = Math.max(memory, outcome.engine().memoryBytes());
                } catch (IOException failure) {
                    return benchmark(
                            BenchmarkState.FAILED, BenchmarkReason.MEASUREMENT_UNAVAILABLE, null);
                } finally {
                    delete(outcome.token(), state);
                }
            }
            if (cpu > limits.cpuTimeMs()
                    || wall > limits.wallTimeMs()
                    || memory > limits.memoryLimitBytes())
                return benchmark(BenchmarkState.FAILED, BenchmarkReason.BUDGET_EXCEEDED, null);
            if (round >= 2) {
                times.add(cpu);
                memories.add(memory);
            }
        }
        double median = times.stream().sorted().toList().get(2);
        long peak = memories.stream().mapToLong(Long::longValue).max().orElseThrow();
        return benchmark(
                BenchmarkState.SUCCEEDED,
                null,
                new BenchmarkMetrics(median, median, peak, times, times, memories));
    }

    private Execution execute(byte[] archive, ExecutionLimits limits, State state) {
        var token = client.submitProject(archive, limits, state.left());
        try {
            var engine = client.awaitResultMetadata(token, state.left());
            var report = client.getSuiteReport(token, state.left());
            if (!token.equals(engine.token())
                    || !engine.status().finished()
                    || report.compilation() == null) throw new ExecutionUnavailableException();
            state.buildCpu += report.compilation().cpuTimeMs();
            state.buildWall += report.compilation().wallTimeMs();
            // Cleanup receipt is outside both sandboxes. A terminal engine state alone is
            // insufficient.
            try {
                artifacts.get().awaitCleanup(token, state.left());
            } catch (Judge0ArtifactException failure) {
                throw new Judge0ClientException(Judge0ClientException.Reason.TIMEOUT, token);
            }
            return new Execution(engine, report, token);
        } catch (RunDeadlineExceededException failure) {
            throw new Judge0ClientException(Judge0ClientException.Reason.TIMEOUT, token);
        }
    }

    private static int buildCpu(State s) {
        return budget(10_000 - s.buildCpu);
    }

    private static int buildWall(State s) {
        return budget(20_000 - s.buildWall);
    }

    private static int budget(double left) {
        if (left < 1) throw new ExecutionUnavailableException();
        return (int) Math.floor(left);
    }

    private void delete(Judge0SubmissionToken token, State state) {
        try {
            artifacts.get().delete(token, state.left());
        } catch (Judge0ArtifactException failure) {
            /* bounded TTL also removes captured bytes */
        }
    }

    private static boolean available(Judge0SuiteReport r) {
        return r.state() == Judge0SuiteReport.State.AVAILABLE && !r.configurationError();
    }

    private static Verdict verdict(Judge0Result r) {
        return switch (r.status()) {
            case ACCEPTED ->
                    Integer.valueOf(0).equals(r.exitCode())
                                    && (r.exitSignal() == null || r.exitSignal() == 0)
                            ? Verdict.ACCEPTED
                            : Verdict.RUNTIME_ERROR;
            case COMPILATION_ERROR -> Verdict.COMPILATION_ERROR;
            case TIME_LIMIT_EXCEEDED -> Verdict.TIME_LIMIT_EXCEEDED;
            case RUNTIME_ERROR_SIGXFSZ -> Verdict.OUTPUT_LIMIT_EXCEEDED;
            case INTERNAL_ERROR, IN_QUEUE, PROCESSING -> Verdict.EXECUTION_ERROR;
            default -> Verdict.RUNTIME_ERROR;
        };
    }

    private static List<TestResult> notRun(TestSuite suite) {
        return suite.cases().stream()
                .map(
                        c ->
                                new TestResult(
                                        c.testId(),
                                        suite.suiteId(),
                                        suite.visibility(),
                                        TestVerdict.NOT_RUN,
                                        null,
                                        null,
                                        null,
                                        null,
                                        null))
                .toList();
    }

    private static int passed(List<TestResult> tests) {
        return (int) tests.stream().filter(t -> t.status() == TestVerdict.ACCEPTED).count();
    }

    private static Benchmark benchmark(
            BenchmarkState state, BenchmarkReason reason, BenchmarkMetrics metrics) {
        return new Benchmark(
                state,
                reason,
                2,
                5,
                MeasurementScope.ALL_TEST_SUITES,
                MeasurementTrust.SANDBOX_EXTERNAL,
                metrics);
    }

    private static String resource(String name) {
        try (var stream = IsolatedJavaExecutor.class.getResourceAsStream(name)) {
            if (stream == null) throw new IOException();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new ExecutionUnavailableException();
        }
    }
}
