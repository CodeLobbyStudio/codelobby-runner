package pl.codelobby.runner.api;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import pl.codelobby.runner.core.EvaluationExecutor;
import pl.codelobby.runner.model.RunRequest;
import pl.codelobby.runner.sandbox.judge0.Judge0Client;
import pl.codelobby.runner.sandbox.judge0.Judge0Configuration;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class SpeedRankingEngineConfigurationTests {
    private static final String ARTIFACT_KEY = "synthetic-artifact-key-not-secret-123456";
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(RunConfiguration.class, Judge0Configuration.class, SubmitConfiguration.class)
            .withPropertyValues("runner.submit.enabled=true", "runner.submit.artifact-key=" + ARTIFACT_KEY);
    private final Engine ordinary = new Engine();
    private final Engine ranking = new Engine();

    @BeforeEach
    void start() throws Exception {
        ordinary.start();
        ranking.start();
    }

    @AfterEach
    void stop() {
        ordinary.server.stop(0);
        ranking.server.stop(0);
    }

    @Test
    void rankingEngineIsAbsentWhenSpeedRankingIsDisabled() {
        context.run(application -> {
            assertThat(application).hasNotFailed().hasSingleBean(EvaluationExecutor.class);
            assertThat(application).doesNotHaveBean(SpeedRankingEngine.class);
        });
    }

    @Test
    void withoutARankingUrlRankingSharesTheSubmitExecutor() {
        context.withPropertyValues("runner.speed-ranking.enabled=true", "runner.judge0.base-url=" + ordinary.origin(),
                "runner.judge0.ranking-base-url=").run(application -> {
                    assertThat(application).hasNotFailed().hasSingleBean(EvaluationExecutor.class)
                            .hasSingleBean(Judge0Client.class).hasSingleBean(SpeedRankingEngine.class);
                    assertThat(application.getBean(SpeedRankingEngine.class).executor())
                            .isSameAs(application.getBean("submitExecutor"));
                    assertThat(application.getBean(SpeedRankingEngine.class).queue())
                            .isSameAs(application.getBean(pl.codelobby.runner.core.ExecutionQueue.class));
                });
    }

    @Test
    void aRankingUrlRoutesRankingTrafficToTheDedicatedEngineOnly() throws Exception {
        var request = JsonMapper.builder().build()
                .readValue(Path.of("docs/api/examples/run-isolated-request.json").toFile(), RunRequest.class);
        context.withPropertyValues("runner.speed-ranking.enabled=true", "runner.judge0.base-url=" + ordinary.origin(),
                "runner.judge0.ranking-base-url=" + ranking.origin(),
                "runner.judge0.authn-token=shared-judge0-authn-token").run(application -> {
                    assertThat(application).hasNotFailed().hasSingleBean(EvaluationExecutor.class)
                            .hasSingleBean(Judge0Client.class).hasSingleBean(SpeedRankingEngine.class);
                    var dedicated = application.getBean(SpeedRankingEngine.class).executor();
                    assertThat(dedicated).isNotSameAs(application.getBean("submitExecutor"));
                    var rankingQueue = application.getBean(SpeedRankingEngine.class).queue();
                    assertThat(rankingQueue).isNotSameAs(application.getBean(pl.codelobby.runner.core.ExecutionQueue.class));
                    assertThat(rankingQueue.activeCapacity()).isEqualTo(1);

                    // The fake engine answers 503, so the call fails after its first Judge0 request.
                    catchThrowable(() -> dedicated.run(request, Duration.ofSeconds(5)));
                    assertThat(ordinary.requests).isEmpty();
                    assertThat(ranking.requests).isNotEmpty()
                            .allSatisfy(line -> assertThat(line).endsWith(" [shared-judge0-authn-token]"));

                    ranking.requests.clear();
                    catchThrowable(() -> ((pl.codelobby.runner.languages.java.IsolatedJavaExecutor)
                            application.getBean("submitExecutor")).run(request, Duration.ofSeconds(5)));
                    assertThat(ranking.requests).isEmpty();
                    assertThat(ordinary.requests).isNotEmpty();
                });
    }

    private static final class Engine {
        private final ConcurrentLinkedQueue<String> requests = new ConcurrentLinkedQueue<>();
        private HttpServer server;

        void start() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                List<String> authn = exchange.getRequestHeaders().get("X-Auth-Token");
                requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " " + authn);
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
            });
            server.start();
        }

        String origin() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }
    }
}
