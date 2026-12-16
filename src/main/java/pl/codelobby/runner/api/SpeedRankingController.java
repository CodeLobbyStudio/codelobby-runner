package pl.codelobby.runner.api;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import pl.codelobby.runner.core.EvaluationExecutor;
import pl.codelobby.runner.core.ExecutionQueue;
import pl.codelobby.runner.core.ExecutionUnavailableException;
import pl.codelobby.runner.languages.java.IsolatedJavaExecutor;
import pl.codelobby.runner.model.SpeedRankingRequest;
import pl.codelobby.runner.model.SubmitRequest;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

@RestController
@ConditionalOnProperty(name = {"runner.submit.enabled", "runner.speed-ranking.enabled"}, havingValue = "true")
final class SpeedRankingController {
    private final InternalJsonRequestReader reader = new InternalJsonRequestReader();
    private final SpeedRankingJobs jobs;
    private final ExecutionQueue queue;
    /** Pre-ranking correctness checks (freeze, check-references) on the ordinary Submit engine. */
    private final IsolatedJavaExecutor executor;
    /** Measured ranking jobs, on the optional dedicated ranking engine and its admission queue. */
    private final SpeedRankingEngine ranking;

    SpeedRankingController(ExecutionQueue queue, @Qualifier("submitExecutor") EvaluationExecutor executor,
            SpeedRankingEngine ranking, SpeedRankingJobs jobs) {
        if (!(executor instanceof IsolatedJavaExecutor isolated)) throw new ExecutionUnavailableException();
        this.queue = queue;
        this.executor = isolated;
        this.ranking = ranking;
        this.jobs = jobs;
    }

    @PostMapping(path = "/internal/v1/speed-ranking/freeze", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Map<String, String>> freeze(HttpServletRequest request)
            throws IOException, HttpMediaTypeNotSupportedException {
        var input = reader.read(request, SubmitRequest.class);
        var snapshots = queue.execute(Duration.ofSeconds(75), left -> executor.freeze(input, left));
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(snapshots);
    }

    @PostMapping(path = "/internal/v1/speed-ranking/jobs", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<SpeedRankingJobs.Job> start(HttpServletRequest request)
            throws IOException, HttpMediaTypeNotSupportedException {
        var input = reader.read(request, SpeedRankingRequest.SingleReference.class, InternalJsonRequestReader.RANKING_REQUEST_BYTES);
        return start(new SpeedRankingRequest(input.id(), input.reference(), input.entrants(), Map.of()));
    }

    @PostMapping(path = "/internal/v1/speed-ranking/jobs/with-references", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<SpeedRankingJobs.Job> startWithReferences(HttpServletRequest request)
            throws IOException, HttpMediaTypeNotSupportedException {
        var input = reader.read(request, SpeedRankingRequest.class, InternalJsonRequestReader.RANKING_REQUEST_BYTES);
        return start(input);
    }

    private ResponseEntity<SpeedRankingJobs.Job> start(SpeedRankingRequest input) {
        var job = jobs.start(input, ranking);
        return ResponseEntity.status(job.result() == null ? 202 : 200)
                .header("Cache-Control", "no-store").body(job);
    }

    @PostMapping(path = "/internal/v1/speed-ranking/check-references", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> checkReferences(HttpServletRequest request)
            throws IOException, HttpMediaTypeNotSupportedException {
        var input = reader.read(request, SpeedRankingRequest.ReferenceCheck.class, InternalJsonRequestReader.FROZEN_REQUEST_BYTES);
        queue.execute(Duration.ofSeconds(75), left -> {
            executor.verifyReferences(input, left);
            return true;
        });
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/internal/v1/speed-ranking/jobs/{id}")
    ResponseEntity<SpeedRankingJobs.Job> status(@PathVariable String id) {
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(jobs.status(id));
    }
}
