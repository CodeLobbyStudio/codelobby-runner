package pl.codelobby.runner.api;

import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import pl.codelobby.runner.core.*;
import pl.codelobby.runner.model.SpeedRankingRequest;
import pl.codelobby.runner.model.SpeedRankingResult;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Bounded idempotent dispatch, one ranking job at a time. The backend persists the final table.
 *
 * <p>A job no longer reserves the engine for its whole run: its unmeasured work (compiling and
 * rechecking programs) is admitted like other work, and each measured round takes the engine
 * exclusively only while it runs (see {@link ExecutionQueue#executeExclusive}). Interactive Run,
 * Submit, freeze and reference checks therefore wait at most about one measurement instead of
 * being rejected for the whole job.
 */
@Component
@ConditionalOnProperty(name = {"runner.submit.enabled", "runner.speed-ranking.enabled"}, havingValue = "true")
final class SpeedRankingJobs {
    private static final Duration BUDGET = Duration.ofMinutes(50);
    private static final Duration RETENTION = Duration.ofMinutes(30);
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).build();
    private final LinkedHashMap<String, Saved> jobs = new LinkedHashMap<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("runner-speed-ranking").factory());
    /** The id of the job the worker owns, or null. A second job waits for the backend to retry. */
    private String running;

    /** The measured ranking itself: total budget and the admission lane for its engine work. */
    @FunctionalInterface
    interface Ranking {
        SpeedRankingResult rank(Duration budget, ExecutionQueue lane);
    }

    Job start(SpeedRankingRequest request, SpeedRankingEngine engine) {
        return start(request, engine.queue(), (budget, lane) -> engine.executor().rank(request, budget, lane));
    }

    synchronized Job start(SpeedRankingRequest request, ExecutionQueue lane, Ranking ranking) {
        validate(request);
        purge();
        var fingerprint = fingerprint(request);
        var existing = jobs.get(request.id());
        if (existing != null) {
            if (!existing.fingerprint().equals(fingerprint)) throw new SubmissionIdConflictException();
            return existing.job();
        }
        if (jobs.size() >= 32) throw new JobStoreFullException();
        if (running != null) throw new RunQueueFullException();
        lane.requireAvailable();
        var job = new Job(request.id(), null);
        jobs.put(request.id(), new Saved(fingerprint, job, null));
        running = request.id();
        try {
            worker.execute(() -> {
                var result = SpeedRankingResult.unavailable(0, 0, "RANKING_ENGINE_UNAVAILABLE");
                try {
                    result = ranking.rank(BUDGET, lane);
                } catch (RequestValidationException invalid) {
                    result = SpeedRankingResult.unavailable(0, 0, "RANKING_INPUT_REJECTED");
                } catch (RuntimeException failure) {
                    result = SpeedRankingResult.unavailable(0, 0, "RANKING_ENGINE_UNAVAILABLE");
                } finally {
                    // Always free the worker, even after an Error, so later jobs are not refused forever.
                    synchronized (this) {
                        jobs.put(request.id(), new Saved(fingerprint, new Job(request.id(), result),
                                Instant.now().plus(RETENTION)));
                        running = null;
                    }
                }
            });
        } catch (RuntimeException failure) {
            jobs.remove(request.id());
            running = null;
            throw new ExecutionUnavailableException();
        }
        return job;
    }

    synchronized Job status(String id) {
        purge();
        var entry = jobs.get(id);
        if (entry == null) throw new EvaluationJobNotFoundException();
        return entry.job();
    }

    private void purge() {
        var now = Instant.now();
        jobs.values().removeIf(entry -> entry.expiresAt() != null && !entry.expiresAt().isAfter(now));
    }

    private static void validate(SpeedRankingRequest request) {
        try {
            if (!UUID.fromString(request.id()).toString().equals(request.id())
                    || request.reference().suites().isEmpty()
                    || request.entrants().isEmpty() || request.entrants().size() > 20) {
                throw new IllegalArgumentException("Invalid ranking envelope");
            }
            var ids = new HashSet<Long>();
            for (var entrant : request.entrants()) {
                if (entrant.submissionId() <= 0 || !ids.add(entrant.submissionId()) || entrant.files() == null) {
                    throw new IllegalArgumentException("Invalid entrants");
                }
            }
            new SubmitRequestValidator().validate(request.reference().request());
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new RequestValidationException(ValidationErrorCode.INVALID_REQUEST, "Invalid ranking input");
        }
    }

    private static String fingerprint(SpeedRankingRequest request) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            JSON.writeValue(new DigestOutputStream(OutputStream.nullOutputStream(), digest), request);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    @PreDestroy
    void close() {
        worker.shutdownNow();
    }

    record Job(String id, SpeedRankingResult result) {}
    private record Saved(String fingerprint, Job job, Instant expiresAt) {}
}
