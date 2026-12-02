package pl.codelobby.runner.api;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import pl.codelobby.runner.core.AsyncSubmitCoordinator;
import pl.codelobby.runner.core.EvaluationExecutor;
import pl.codelobby.runner.core.EvaluationJobStore;
import pl.codelobby.runner.core.ExecutionQueue;
import pl.codelobby.runner.core.InMemoryEvaluationJobStore;
import pl.codelobby.runner.core.SubmitJobUseCase;
import pl.codelobby.runner.sandbox.judge0.HttpJudge0ArtifactStore;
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
                        () -> new HttpJudge0ArtifactStore(http, engine, properties.artifactKey()));
        return executor;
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
