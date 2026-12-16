package pl.codelobby.runner.api;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import pl.codelobby.runner.core.AsyncSubmitCoordinator;
import pl.codelobby.runner.core.EvaluationExecutor;
import pl.codelobby.runner.core.EvaluationJobStore;
import pl.codelobby.runner.core.ExecutionQueue;
import pl.codelobby.runner.core.ExecutionUnavailableException;
import pl.codelobby.runner.core.InMemoryEvaluationJobStore;
import pl.codelobby.runner.core.SubmitJobUseCase;
import pl.codelobby.runner.languages.java.IsolatedJavaExecutor;
import pl.codelobby.runner.sandbox.judge0.HttpJudge0ArtifactStore;
import pl.codelobby.runner.sandbox.judge0.HttpJudge0Client;
import pl.codelobby.runner.sandbox.judge0.Judge0Client;
import pl.codelobby.runner.sandbox.judge0.Judge0Properties;

import java.net.http.HttpClient;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SubmitProperties.class)
public class SubmitConfiguration {

    @Bean
    @ConditionalOnMissingBean(EvaluationJobStore.class)
    EvaluationJobStore evaluationJobStore() {
        return new InMemoryEvaluationJobStore();
    }

    @Bean
    @ConditionalOnProperty(name = "runner.submit.enabled", havingValue = "true")
    @ConditionalOnMissingBean(EvaluationExecutor.class)
    EvaluationExecutor submitExecutor(
            @Qualifier("judge0HttpClient") HttpClient http,
            Judge0Client client,
            Judge0Properties engine,
            SubmitProperties properties) {
        var executor =
                new pl.codelobby.runner.languages.java.IsolatedJavaExecutor(
                        client,
                        () -> new HttpJudge0ArtifactStore(http, engine, properties.artifactKey()),
                        properties.gradingBenchmark());
        return executor;
    }

    /**
     * Measured ranking jobs use {@code runner.judge0.ranking-base-url} when it names another origin:
     * a separate client and artifact store over the same HTTP transport, budgets and credential.
     * Otherwise they share the Submit executor and its execution queue, as before.
     * A dedicated engine gets its own single-slot queue: ranking never waits for, or blocks,
     * interactive work there.
     */
    @Bean
    @ConditionalOnProperty(name = {"runner.submit.enabled", "runner.speed-ranking.enabled"}, havingValue = "true")
    SpeedRankingEngine speedRankingEngine(
            @Qualifier("submitExecutor") EvaluationExecutor submitExecutor,
            @Qualifier("judge0HttpClient") HttpClient http,
            Judge0Properties engine,
            SubmitProperties properties,
            ExecutionQueue queue,
            @Value("${runner.large-host-reports:false}") boolean largeHostReports) {
        if (!engine.separateRankingEngine()) {
            if (!(submitExecutor instanceof IsolatedJavaExecutor isolated)) throw new ExecutionUnavailableException();
            return new SpeedRankingEngine(isolated, queue);
        }
        var ranking = engine.forRanking();
        return new SpeedRankingEngine(new IsolatedJavaExecutor(
                new HttpJudge0Client(http, ranking, largeHostReports),
                () -> new HttpJudge0ArtifactStore(http, ranking, properties.artifactKey())),
                new ExecutionQueue(1, 0));
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "runner.submit.enabled", havingValue = "true")
    AsyncSubmitCoordinator asyncSubmitCoordinator(
            EvaluationJobStore jobs, ExecutionQueue queue, EvaluationExecutor executor) {
        return new AsyncSubmitCoordinator(jobs, queue, executor);
    }

    @Bean
    SubmitJobUseCase submitJobUseCase(
            EvaluationJobStore jobs,
            ObjectProvider<AsyncSubmitCoordinator> coordinator,
            SubmitProperties properties) {
        return new SubmitJobUseCase(
                jobs, () -> properties.enabled() ? coordinator.getIfAvailable() : null);
    }
}
