package pl.codelobby.runner.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import pl.codelobby.runner.core.ExecutionQueue;
import pl.codelobby.runner.core.RunRequestValidator;
import pl.codelobby.runner.core.RunSubmissionUseCase;
import pl.codelobby.runner.core.SubmissionExecutor;
import pl.codelobby.runner.languages.java.JavaRunCoordinator;
import pl.codelobby.runner.sandbox.judge0.Judge0Client;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ExecutionProperties.class)
public class RunConfiguration {

    @Bean
    ExecutionQueue executionQueue(ExecutionProperties properties) {
        return new ExecutionQueue(properties.maxActive(), properties.maxPending());
    }

    @Bean
    @ConditionalOnMissingBean(SubmissionExecutor.class)
    SubmissionExecutor javaRunExecutor(
            Judge0Client client,
            ExecutionQueue queue,
            @org.springframework.beans.factory.annotation.Qualifier("judge0HttpClient")
                    org.springframework.beans.factory.ObjectProvider<java.net.http.HttpClient> http,
            org.springframework.beans.factory.ObjectProvider<
                            pl.codelobby.runner.sandbox.judge0.Judge0Properties>
                    engine,
            org.springframework.beans.factory.ObjectProvider<SubmitProperties> properties) {
        var executor =
                new pl.codelobby.runner.languages.java.IsolatedJavaExecutor(
                        client,
                        () ->
                                new pl.codelobby.runner.sandbox.judge0.HttpJudge0ArtifactStore(
                                        http.getObject(),
                                        engine.getObject(),
                                        properties.getObject().artifactKey()));
        return new JavaRunCoordinator(executor::run, queue);
    }

    @Bean
    RunSubmissionUseCase runSubmissionUseCase(SubmissionExecutor executor) {
        return new RunSubmissionUseCase(new RunRequestValidator(), executor);
    }
}
