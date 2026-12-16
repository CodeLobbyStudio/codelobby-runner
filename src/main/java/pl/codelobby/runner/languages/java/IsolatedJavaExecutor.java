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
    private static final String COMPILER_TIMEOUT = "Compilation time limit exceeded.";
    private final Judge0Client client;
    private final Supplier<Judge0ArtifactStore> artifacts;
    private final JavaSuiteArchive archives = new JavaSuiteArchive();

    /** Whether grading measures an accepted submission seven more times (the ranking measures separately). */
    private final boolean gradingBenchmark;

    public IsolatedJavaExecutor(Judge0Client client, Supplier<Judge0ArtifactStore> artifacts) {
        this(client, artifacts, true);
    }

    public IsolatedJavaExecutor(Judge0Client client, Supplier<Judge0ArtifactStore> artifacts,
            boolean gradingBenchmark) {
        this.client = client;
        this.artifacts = artifacts;
        this.gradingBenchmark = gradingBenchmark;
    }

    public RunResult run(RunRequest request, Duration left) {
        return run(request, left, Map.of());
    }

    public RunResult runFrozen(FrozenRun input, Duration left) {
        var request = input.request();
        return run(request, left, Map.of("public-suite", input.suite()));
    }

    private RunResult run(RunRequest request, Duration left, Map<String, String> snapshots) {
        new RunRequestValidator().validate(request);
        requireMethods(request.testSuites());
        var overlay = new SourceFileOverlay(new RunRequestValidator()).apply(request);
        var state = new State(left);
        var result = evaluate(request.testSuites(), overlay, request.limits(), state, false,
                snapshots.isEmpty() ? Map.of() : decodeSuites(request.testSuites(), snapshots));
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
        return submit(request, left, Map.of());
    }

    public EvaluationResult submit(
            SubmitRequest request, Duration left, Map<String, String> snapshots) {
        return submit(request, left, snapshots, 1);
    }

    /**
     * Grades with the CPU and wall limits multiplied by {@code limitScale} (at least 1). A busy engine
     * inflates CPU time, so grading there uses a wider limit; the caller decides what a result between
     * the task's limit and the wider one means.
     */
    public EvaluationResult submit(
            SubmitRequest request, Duration left, Map<String, String> snapshots, double limitScale) {
        new SubmitRequestValidator().validate(request);
        requireMethods(request.testSuites());
        if (!(limitScale >= 1) || limitScale > 4) {
            throw new IllegalArgumentException("Limit scale must be between 1 and 4");
        }
        var limits = request.limits();
        var applied = limitScale == 1 ? limits : new ExecutionLimits((int) Math.round(limits.cpuTimeMs() * limitScale),
                (int) Math.round(limits.wallTimeMs() * limitScale), limits.memoryLimitBytes());
        var overlay = new SourceFileOverlay(new RunRequestValidator()).applySubmit(request);
        var state = new State(left);
        boolean measure = gradingBenchmark && snapshots.isEmpty();
        var result = evaluate(request.testSuites(), overlay, applied, state, measure,
                snapshots.isEmpty() ? Map.of() : decodeSuites(request.testSuites(), snapshots));
        Benchmark measured =
                result.status() != Verdict.ACCEPTED
                        ? benchmark(
                                BenchmarkState.SKIPPED,
                                BenchmarkReason.EVALUATION_NOT_ACCEPTED,
                                null)
                        : measure ? measure(request.testSuites(), request.limits(), state)
                                // Speed is the lobby ranking's job: measured there alone, not on a busy engine.
                                : benchmark(BenchmarkState.SKIPPED, BenchmarkReason.PLANNED_LOBBY_RANKING, null);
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

    @Override
    public EvaluationResult evaluateFrozen(FrozenSubmission input, Duration left) {
        return submit(input.request(), left, input.suites());
    }

    @Override
    public EvaluationResult evaluate(SubmitRequest request, Duration left, double limitScale) {
        return submit(request, left, Map.of(), limitScale);
    }

    @Override
    public EvaluationResult evaluateFrozen(FrozenSubmission input, Duration left, double limitScale) {
        return submit(input.request(), left, input.suites(), limitScale);
    }

    /** Generates each suite once and checks the reference against exactly those values. */
    public Map<String, String> freeze(SubmitRequest request, Duration left) {
        new SubmitRequestValidator().validate(request);
        requireMethods(request.testSuites());
        var files = new SourceFileOverlay(new RunRequestValidator()).applySubmit(request);
        var snapshots = new LinkedHashMap<String, String>();
        var state = new State(left);
        for (var suite : request.testSuites()) {
            var report = generateSuite(suite, files, request.limits(), state);
            snapshots.put(suite.suiteId(), Base64.getEncoder().encodeToString(report));
        }
        var frozen = decodeSuites(request.testSuites(), snapshots);
        var evaluation = evaluate(request.testSuites(), files, request.limits(), state, false, frozen);
        if (evaluation.status() != Verdict.ACCEPTED) {
            throw invalidSnapshot("The reference did not pass the frozen tests");
        }
        return snapshots;
    }

    private Map<String, List<IsolatedCases.Case>> decodeSuites(
            List<TestSuite> suites, Map<String, String> snapshots) {
        if (!snapshots.keySet().equals(new HashSet<>(
                suites.stream().map(TestSuite::suiteId).toList()))) {
            throw invalidSnapshot("Frozen suite manifest does not match");
        }
        var cases = new HashMap<String, List<IsolatedCases.Case>>();
        var ids = new HashSet<String>();
        long bytes = 0;
        try {
            for (var suite : suites) {
                var method = ((JavaMethodExecution) suite.execution()).method();
                String encoded = snapshots.get(suite.suiteId());
                if (encoded == null || encoded.length() > 5_333_336) throw new IOException("Report size");
                var report = Base64.getDecoder().decode(encoded);
                if (report.length > 4_000_000) throw new IOException("Report size");
                var decoded = IsolatedCases.host(report, suite, method);
                checkCaseIds(ids, decoded);
                bytes += IsolatedCases.weight(decoded);
                if (bytes > 32L * 1024 * 1024) throw new IOException("Request vector limit");
                cases.put(suite.suiteId(), decoded);
            }
        } catch (IOException | IllegalArgumentException failure) {
            throw invalidSnapshot("Malformed frozen tests");
        }
        return cases;
    }

    private static RequestValidationException invalidSnapshot(String message) {
        return new RequestValidationException(ValidationErrorCode.INVALID_REQUEST, message);
    }

    /** Standalone ranking with a private single-slot admission (no other work shares it). */
    public SpeedRankingResult rank(SpeedRankingRequest ranking, Duration left) {
        return rank(ranking, left, new ExecutionQueue(1, 0));
    }

    /**
     * Compiling and rechecking programs use ordinary {@code lane} admission; each measured round is one
     * exclusive admission, so it runs alone on the engine but never holds it between measurements.
     */
    public SpeedRankingResult rank(SpeedRankingRequest ranking, Duration left, ExecutionQueue lane) {
        Objects.requireNonNull(lane, "lane");
        var request = ranking.reference().request();
        new SubmitRequestValidator().validate(request);
        requireMethods(request.testSuites());
        var frozen = decodeSuites(request.testSuites(), ranking.reference().suites());
        var hidden = request.testSuites().stream().filter(suite -> suite.visibility() == TestVisibility.HIDDEN).toList();
        var workload = hidden.isEmpty() ? request.testSuites() : hidden;
        var time = new State(left);
        var groups = rankingGroups(ranking);
        var referenceNames = new java.util.HashMap<Long, String>();
        SpeedRankingRequest.References.sampleIds(ranking.references())
                .forEach((name, sampleId) -> referenceNames.put(sampleId, name));
        var programs = new LinkedHashMap<List<Long>, List<Prepared>>();
        var reference = lane.executeInternal(time.left(), ignored -> prepareRanking(request, time, frozen, workload));
        if (reference.isEmpty()) return SpeedRankingResult.unavailable(0, 0, "REFERENCE_FAILED");
        long archiveBytes = archiveBytes(reference);
        var referenceHash = JavaSourceNormalizer.programHash(request.submissionFiles());
        for (var group : groups.entrySet()) {
            var edits = group.getValue().files();
            var solution = withFiles(request, edits);
            var prepared = group.getKey().equals(referenceHash)
                    ? reference : lane.executeInternal(time.left(),
                            ignored -> prepareRanking(solution, time, frozen, workload));
            if (prepared.isEmpty()) return SpeedRankingResult.unavailable(0, 0, "SOLUTION_RECHECK_FAILED");
            if (prepared != reference) archiveBytes += archiveBytes(prepared);
            if (archiveBytes > 160L * 1024 * 1024) {
                return SpeedRankingResult.unavailable(0, 0, "ARCHIVE_BUDGET_EXCEEDED");
            }
            programs.put(List.copyOf(group.getValue().ids()), prepared);
        }
        return rankPrepared(ranking.id(), time, request.limits(), reference, programs, referenceNames, lane);
    }

    /**
     * Programs that differ only in comments or formatting (same normalized-source hash, same paths)
     * are compiled and measured once, as one group; the first member's files are used. Additional
     * references join under their negative sample ids.
     */
    static LinkedHashMap<String, RankingGroup> rankingGroups(SpeedRankingRequest ranking) {
        var sorted = Comparator.comparing(SubmissionFile::path);
        var groups = new LinkedHashMap<String, RankingGroup>();
        for (var entrant : ranking.entrants()) {
            var files = entrant.files().stream().sorted(sorted).toList();
            groups.computeIfAbsent(JavaSourceNormalizer.programHash(files), ignored -> new RankingGroup(files))
                    .ids().add(entrant.submissionId());
        }
        var sampleIds = SpeedRankingRequest.References.sampleIds(ranking.references());
        ranking.references().forEach((name, files) -> {
            var sortedFiles = files.stream().sorted(sorted).toList();
            groups.computeIfAbsent(JavaSourceNormalizer.programHash(sortedFiles),
                    ignored -> new RankingGroup(sortedFiles)).ids().add(sampleIds.get(name));
        });
        return groups;
    }

    public void verifyReferences(SpeedRankingRequest.ReferenceCheck check, Duration left) {
        var request = check.reference().request();
        new SubmitRequestValidator().validate(request);
        requireMethods(request.testSuites());
        var frozen = decodeSuites(request.testSuites(), check.reference().suites());
        var state = new State(left);
        if (check.references().isEmpty()) {
            throw invalidSnapshot("An additional reference is required");
        }
        check.references().forEach((level, files) -> {
            var solution = withFiles(request, files);
            new SubmitRequestValidator().validate(solution);
            var overlay = new SourceFileOverlay(new RunRequestValidator()).applySubmit(solution);
            if (evaluate(request.testSuites(), overlay, request.limits(), new State(state.left()), false, frozen).status()
                    != Verdict.ACCEPTED) {
                throw invalidSnapshot("An additional reference did not pass the frozen tests");
            }
        });
    }

    private static SubmitRequest withFiles(SubmitRequest request, List<SubmissionFile> files) {
        return new SubmitRequest(request.submissionId(), request.taskVersionId(), request.language(),
                request.taskFiles(), files, request.testSuites(), request.limits());
    }

    private List<Prepared> prepareRanking(SubmitRequest request, State time,
            Map<String, List<IsolatedCases.Case>> frozen, List<TestSuite> workload) {
        new SubmitRequestValidator().validate(request);
        var overlay = new SourceFileOverlay(new RunRequestValidator()).applySubmit(request);
        var preparation = new State(time.left());
        var initial = evaluate(workload, overlay, request.limits(), preparation, true, frozen);
        return initial.status() == Verdict.ACCEPTED && preparation.measurable
                && preparation.repeats.size() == workload.size()
                ? List.copyOf(preparation.repeats) : List.of();
    }

    private static long archiveBytes(List<Prepared> programs) {
        return programs.stream().mapToLong(program -> program.archive().length).sum();
    }

    private SpeedRankingResult rankPrepared(String id, State time, ExecutionLimits limits,
            List<Prepared> reference, Map<List<Long>, List<Prepared>> programs, Map<Long, String> referenceNames,
            ExecutionQueue lane) {
        // Reproducible per job; 53 bits so the reported seed survives JSON numbers in JavaScript.
        long seed = UUID.fromString(id).getMostSignificantBits() >>> 11;
        // One exclusive admission per measured round: quiet while it runs, released right after it.
        return SpeedRanking.benchmark(reference, programs, referenceNames, seed,
                program -> lane.executeExclusive(time.left(), ignored -> {
                    var round = measureRound(program, limits, time);
                    return round.reason() == null ? round.cpu() : Double.NaN;
                }));
    }

    private record Evaluation(Verdict status, List<TestResult> tests) {}

    record RankingGroup(List<SubmissionFile> files, List<Long> ids) {
        RankingGroup(List<SubmissionFile> files) {
            this(files, new ArrayList<>());
        }
    }

    private record Prepared(
            TestSuite suite, JavaMethod method, List<IsolatedCases.Case> cases, byte[] archive) {}

    private record Execution(
            Judge0Result engine, Judge0SuiteReport report, Judge0SubmissionToken token) {}

    private static final class State {
        final long deadline;
        double buildCpu, buildWall, cpu, wall;
        double hostBuildCpu, hostBuildWall;
        boolean retriedHostCompilation;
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

    private byte[] generateSuite(TestSuite suite, List<PreparedSourceFile> files,
            ExecutionLimits limits, State state) {
        var execution = (JavaMethodExecution) suite.execution();
        var host = new ArrayList<PreparedSourceFile>();
        for (var file : files) {
            if (suite.testFilePaths().contains(file.path())) {
                host.add(new PreparedSourceFile(file.path(), FileType.VISIBLE_TEST, file.content()));
            }
        }
        host.add(new PreparedSourceFile("codelobby/testing/Cases.java", FileType.READ_ONLY,
                resource("Cases.java")));
        var plan = new JavaSuitePlan(suite.suiteId(), execution.mainClass(), host,
                suite.cases().stream().map(TestCaseDefinition::testId).toList());
        while (true) {
            int hostCpuBudget = state.retriedHostCompilation ? 30_000 : 20_000;
            int hostWallBudget = state.retriedHostCompilation ? 60_000 : 40_000;
            if (hostCpuBudget - state.hostBuildCpu < 1 || hostWallBudget - state.hostBuildWall < 1) {
                throw new HostCompilationTimeoutException();
            }
            int compileCpu = budget(Math.min(10_000, hostCpuBudget - state.hostBuildCpu));
            int compileWall = budget(Math.min(20_000, hostWallBudget - state.hostBuildWall));
            var generated = execute(archives.isolated(plan, compileCpu, compileWall, null),
                    new ExecutionLimits(2000, 5000, limits.memoryLimitBytes()), state, true);
            try {
                if (verdict(generated.engine()) == Verdict.ACCEPTED && available(generated.report())) {
                    return generated.report().content();
                }
                if (generated.engine().status() != Judge0Status.COMPILATION_ERROR
                        || !hostCompilerTimedOut(generated, state)) {
                    throw invalidSnapshot("INVALID_ISOLATED_HOST_TESTS");
                }
                if (state.retriedHostCompilation) throw new HostCompilationTimeoutException();
                state.retriedHostCompilation = true;
            } finally {
                delete(generated.token(), state);
            }
        }
    }

    private boolean hostCompilerTimedOut(Execution generated, State state) {
        var compilerResult = client.awaitResult(generated.token(), state.left());
        return generated.token().equals(compilerResult.token()) && compilerResult.compileOutput() != null
                && COMPILER_TIMEOUT.equals(compilerResult.compileOutput().strip());
    }

    private Evaluation evaluate(List<TestSuite> suites, List<PreparedSourceFile> files,
            ExecutionLimits limits, State state, boolean capture,
            Map<String, List<IsolatedCases.Case>> frozen) {
        var results = new ArrayList<TestResult>();
        var ids = new HashSet<String>();
        Verdict overall = Verdict.ACCEPTED;
        for (var suite : suites) {
            JavaMethodExecution execution = (JavaMethodExecution) suite.execution();
            List<IsolatedCases.Case> cases = frozen.get(suite.suiteId());
            if (cases == null) {
                byte[] report = generateSuite(suite, files, limits, state);
                try {
                    cases = IsolatedCases.host(report, suite, execution.method());
                    state.vectorBytes += IsolatedCases.weight(cases);
                    if (state.vectorBytes > 32L * 1024 * 1024) throw new IOException("Request vector limit");
                } catch (IOException failure) {
                    throw invalidSnapshot("INVALID_ISOLATED_HOST_TESTS");
                }
            }
            try {
                checkCaseIds(ids, cases);
            } catch (IOException failure) {
                throw invalidSnapshot("INVALID_ISOLATED_HOST_TESTS");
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
                results.addAll(notRun(suite, cases));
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
            List<TestResult> tests = notRun(suite, cases);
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
            var sample = measureRound(state.repeats, limits, state);
            if (sample.reason() != null) return benchmark(BenchmarkState.FAILED, sample.reason(), null);
            if (round >= 2) {
                times.add(sample.cpu());
                memories.add(sample.memory());
            }
        }
        double median = times.stream().sorted().toList().get(2);
        long peak = memories.stream().mapToLong(Long::longValue).max().orElseThrow();
        return benchmark(
                BenchmarkState.SUCCEEDED,
                null,
                new BenchmarkMetrics(median, median, peak, times, times, memories));
    }

    private record MeasuredRound(BenchmarkReason reason, double cpu, long memory) {
        private MeasuredRound(BenchmarkReason reason) {
            this(reason, 0, 0);
        }
    }

    private MeasuredRound measureRound(List<Prepared> programs, ExecutionLimits limits, State state) {
        double cpu = 0;
        double wall = 0;
        long memory = 0;
        for (var prepared : programs) {
            int cpuLeft = (int) Math.floor(limits.cpuTimeMs() - cpu);
            int wallLeft = (int) Math.floor(limits.wallTimeMs() - wall);
            if (cpuLeft < 1 || wallLeft < 1) return new MeasuredRound(BenchmarkReason.BUDGET_EXCEEDED);
            var outcome = execute(prepared.archive(),
                    new ExecutionLimits(Math.min(cpuLeft, wallLeft), wallLeft, limits.memoryLimitBytes()), state);
            try {
                var engine = outcome.engine();
                if (verdict(engine) != Verdict.ACCEPTED || !available(outcome.report())
                        || engine.cpuTimeMs() == null || engine.wallTimeMs() == null || engine.memoryBytes() == null) {
                    return new MeasuredRound(BenchmarkReason.MEASUREMENT_UNAVAILABLE);
                }
                var tests = IsolatedCases.compare(outcome.report().content(), prepared.suite(),
                        prepared.method(), prepared.cases());
                if (passed(tests) != tests.size()) return new MeasuredRound(BenchmarkReason.MEASUREMENT_UNAVAILABLE);
                cpu += engine.cpuTimeMs();
                wall += engine.wallTimeMs();
                memory = Math.max(memory, engine.memoryBytes());
            } catch (IOException failure) {
                return new MeasuredRound(BenchmarkReason.MEASUREMENT_UNAVAILABLE);
            } finally {
                delete(outcome.token(), state);
            }
        }
        if (cpu > limits.cpuTimeMs() || wall > limits.wallTimeMs() || memory > limits.memoryLimitBytes()) {
            return new MeasuredRound(BenchmarkReason.BUDGET_EXCEEDED);
        }
        return new MeasuredRound(null, cpu, memory);
    }

    private Execution execute(byte[] archive, ExecutionLimits limits, State state) {
        return execute(archive, limits, state, false);
    }

    private Execution execute(byte[] archive, ExecutionLimits limits, State state, boolean hostGenerator) {
        var token = hostGenerator
                ? client.submitHostProject(archive, limits, state.left())
                : client.submitProject(archive, limits, state.left());
        try {
            var engine = client.awaitResultMetadata(token, state.left());
            var report = client.getSuiteReport(token, state.left());
            if (!token.equals(engine.token())
                    || !engine.status().finished()
                    || report.compilation() == null) throw new ExecutionUnavailableException();
            if (hostGenerator) {
                state.hostBuildCpu += report.compilation().cpuTimeMs();
                state.hostBuildWall += report.compilation().wallTimeMs();
            } else {
                state.buildCpu += report.compilation().cpuTimeMs();
                state.buildWall += report.compilation().wallTimeMs();
            }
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

    private static void checkCaseIds(Set<String> ids, List<IsolatedCases.Case> cases) throws IOException {
        for (var test : cases) {
            if (!ids.add(test.id()) || ids.size() > 200) throw new IOException("Invalid aggregate case manifest");
        }
    }

    private static List<TestResult> notRun(TestSuite suite, List<IsolatedCases.Case> cases) {
        return cases.stream()
                .map(
                        c ->
                                new TestResult(
                                        c.id(),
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
