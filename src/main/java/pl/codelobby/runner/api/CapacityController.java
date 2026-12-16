package pl.codelobby.runner.api;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import pl.codelobby.runner.core.AsyncSubmitCoordinator;
import pl.codelobby.runner.core.ExecutionQueue;

/**
 * How much grading the engine can do: workers working in parallel, how long one grade keeps a worker
 * (measured on recent grades) and what waits now. The backend turns it into estimates for hosts.
 */
@RestController
public final class CapacityController {

    /** A grade without the per-submission benchmark, before any grade was measured. */
    static final double DEFAULT_SECONDS_PER_GRADE = 12.0;

    private final ExecutionQueue queue;
    private final ObjectProvider<AsyncSubmitCoordinator> coordinator;

    public CapacityController(ExecutionQueue queue, ObjectProvider<AsyncSubmitCoordinator> coordinator) {
        this.queue = queue;
        this.coordinator = coordinator;
    }

    /** {@code interactiveShare}: the part of all workers' time „Uruchom” used in the last five minutes. */
    public record Capacity(int workers, int running, int waitingInteractive, int waitingGrading,
            int waitingQuiet, double secondsPerGrade, long measuredGrades, double interactiveShare) {}

    @GetMapping(path = "/internal/v1/capacity", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Capacity> capacity() {
        var grading = coordinator.getIfAvailable();
        var snapshot = grading == null ? queue.snapshot() : grading.capacity().queue();
        double seconds = grading == null ? DEFAULT_SECONDS_PER_GRADE : grading.capacity().secondsPerGrade();
        long measured = grading == null ? 0 : grading.capacity().samples();
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(new Capacity(snapshot.workers(),
                snapshot.running(), snapshot.waitingInteractive(), snapshot.waitingGrading(),
                snapshot.waitingQuiet(), seconds, measured, Math.round(snapshot.interactiveShare() * 1000) / 1000.0));
    }
}
