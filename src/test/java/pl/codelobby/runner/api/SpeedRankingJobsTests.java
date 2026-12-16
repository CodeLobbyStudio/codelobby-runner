package pl.codelobby.runner.api;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import pl.codelobby.runner.core.ExecutionQueue;
import pl.codelobby.runner.core.RunQueueFullException;
import pl.codelobby.runner.model.FrozenSubmission;
import pl.codelobby.runner.model.SpeedRankingRequest;
import pl.codelobby.runner.model.SpeedRankingResult;
import pl.codelobby.runner.model.SubmitRequest;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A running ranking job must not turn interactive work away: it holds the engine one measurement at a time. */
class SpeedRankingJobsTests {
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private final SpeedRankingJobs jobs = new SpeedRankingJobs();
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    private final List<CountDownLatch> entered = List.of(new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1));
    private final List<CountDownLatch> releases = List.of(new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1));

    @AfterEach
    void stop() {
        releases.forEach(CountDownLatch::countDown);
        jobs.close();
    }

    @Test
    void interactiveWorkDuringASharedEngineRankingWaitsForOneMeasurementAndIsNotRejected() throws Exception {
        // Even without pending capacity: the ranking job no longer reserves the whole queue.
        var interactive = new ExecutionQueue(1, 0);
        var job = jobs.start(request(), interactive, this::rank);
        assertThat(job.result()).isNull();
        await(entered.get(0));

        var run = new FutureTask<>(() -> interactive.execute(TIMEOUT, remaining -> {
            events.add("interactive run");
            return "run";
        }));
        var runThread = new Thread(run);
        runThread.start();
        awaitQueueWait(runThread);
        assertThat(run.isDone()).isFalse();

        releases.get(0).countDown();
        assertThat(run.get(5, TimeUnit.SECONDS)).isEqualTo("run");
        await(entered.get(1));
        releases.get(1).countDown();
        await(entered.get(2));
        releases.get(2).countDown();

        var finished = awaitResult(job.id());
        assertThat(finished.result().reason()).isEqualTo("TEST");
        assertThat(events).containsExactly("measurement 0", "interactive run", "measurement 1", "measurement 2");
        runThread.join(1000);
    }

    @Test
    void aDedicatedRankingEngineNeverBlocksInteractiveWork() throws Exception {
        var interactive = new ExecutionQueue(1, 0);
        var ranking = new ExecutionQueue(1, 0);
        var job = jobs.start(request(), ranking, this::rank);
        await(entered.get(0));

        // The measurement is still running on the dedicated engine; interactive work starts at once.
        assertThat(interactive.<String>execute(TIMEOUT, remaining -> "run")).isEqualTo("run");
        assertThat(interactive.<String>execute(TIMEOUT, remaining -> "submit")).isEqualTo("submit");
        assertThat(events).containsExactly("measurement 0");

        releases.forEach(CountDownLatch::countDown);
        awaitResult(job.id());
    }

    @Test
    void runsOneRankingJobAtATimeAndAcceptsTheNextOneAfterwards() throws Exception {
        var interactive = new ExecutionQueue(1, 0);
        var first = jobs.start(request(), interactive, this::rank);
        await(entered.get(0));
        var second = request();
        assertThatThrownBy(() -> jobs.start(second, interactive, this::rank)).isInstanceOf(RunQueueFullException.class);
        // An idempotent replay of the running job is still answered.
        assertThat(jobs.status(first.id()).result()).isNull();

        releases.forEach(CountDownLatch::countDown);
        awaitResult(first.id());
        var next = jobs.start(second, interactive, (budget, lane) -> SpeedRankingResult.unavailable(0, 0, "DONE"));
        assertThat(awaitResult(next.id()).result().reason()).isEqualTo("DONE");
    }

    /** Three measured rounds through the given lane, each held until the test releases it. */
    private SpeedRankingResult rank(Duration budget, ExecutionQueue lane) {
        assertThat(budget).isEqualTo(Duration.ofMinutes(50));
        assertThat(lane.<String>executeInternal(budget, remaining -> "compiled")).isEqualTo("compiled");
        for (int round = 0; round < 3; round++) {
            int index = round;
            lane.executeExclusive(budget, remaining -> {
                events.add("measurement " + index);
                entered.get(index).countDown();
                await(releases.get(index));
                return index;
            });
        }
        return SpeedRankingResult.unavailable(3, 0, "TEST");
    }

    private SpeedRankingJobs.Job awaitResult(String id) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            var job = jobs.status(id);
            if (job.result() != null) return job;
            Thread.sleep(5);
        }
        throw new AssertionError("Ranking job did not finish");
    }

    private static SpeedRankingRequest request() throws Exception {
        var submit = JsonMapper.builder().build()
                .readValue(Path.of("docs/api/examples/submit-isolated-request.json").toFile(), SubmitRequest.class);
        return new SpeedRankingRequest(UUID.randomUUID().toString(),
                new FrozenSubmission(submit, Map.of("hidden", "frozen")),
                List.of(new SpeedRankingRequest.Entrant(1, submit.submissionFiles())), Map.of());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private static void awaitQueueWait(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(thread.getState()).isEqualTo(Thread.State.TIMED_WAITING);
    }
}
