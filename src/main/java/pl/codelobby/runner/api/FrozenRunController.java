package pl.codelobby.runner.api;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import pl.codelobby.runner.core.EvaluationExecutor;
import pl.codelobby.runner.core.ExecutionQueue;
import pl.codelobby.runner.core.ExecutionUnavailableException;
import pl.codelobby.runner.core.RunSubmissionUseCase;
import pl.codelobby.runner.languages.java.IsolatedJavaExecutor;
import pl.codelobby.runner.model.FrozenRun;
import pl.codelobby.runner.model.RunResponse;

import java.io.IOException;
import java.time.Duration;

@RestController
@ConditionalOnProperty(name = "runner.submit.enabled", havingValue = "true")
final class FrozenRunController {
    private final InternalJsonRequestReader reader = new InternalJsonRequestReader();
    private final EvaluationExecutor evaluator;
    private final ExecutionQueue queue;

    FrozenRunController(@Qualifier("submitExecutor") org.springframework.beans.factory.ObjectProvider<EvaluationExecutor> evaluator,
            ExecutionQueue queue) {
        this.evaluator = evaluator.getIfAvailable();
        this.queue = queue;
    }

    @PostMapping(path = "/internal/v1/frozen-runs", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    RunResponse run(HttpServletRequest request) throws IOException, HttpMediaTypeNotSupportedException {
        if (!(evaluator instanceof IsolatedJavaExecutor executor)) throw new ExecutionUnavailableException();
        var input = reader.read(request, FrozenRun.class, InternalJsonRequestReader.FROZEN_REQUEST_BYTES);
        return queue.execute(Duration.ofSeconds(60), time -> RunSubmissionUseCase.response(input.request(),
                executor.runFrozen(input, time)));
    }
}
