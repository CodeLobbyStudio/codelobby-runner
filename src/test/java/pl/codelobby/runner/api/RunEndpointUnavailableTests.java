package pl.codelobby.runner.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import pl.codelobby.runner.model.ExecutionLimits;
import pl.codelobby.runner.sandbox.judge0.Judge0Client;
import pl.codelobby.runner.sandbox.judge0.Judge0ClientException;

import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "runner.internal-key=synthetic-test-key-not-a-secret-123456")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RunEndpointUnavailableTests {

    @MockitoBean private Judge0Client judge0;

    @LocalServerPort private int port;

    @Test
    void returnsAControlledErrorWhenJudge0IsUnavailable() throws Exception {
        when(judge0.submitHostProject(
                        any(byte[].class), any(ExecutionLimits.class), any(Duration.class)))
                .thenThrow(new Judge0ClientException(Judge0ClientException.Reason.UNAVAILABLE));
        var mapper = JsonMapper.builder().build();
        var tree = mapper.readTree(Files.readString(Path.of("docs/api/examples/run-request.json")));
        var execution =
                (tools.jackson.databind.node.ObjectNode)
                        tree.get("testSuites").get(0).get("execution");
        execution.put("profile", "JAVA_METHOD");
        execution.set(
                "method",
                mapper.valueToTree(
                        new pl.codelobby.runner.model.JavaMethod(
                                "Solution", "countVowels", java.util.List.of("String"), "int")));
        var body = mapper.writeValueAsString(tree);
        try (var client = HttpClient.newHttpClient()) {
            var request =
                    HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + port + "/internal/v1/runs"))
                            .timeout(Duration.ofSeconds(10))
                            .header("Content-Type", "application/json")
                            .header(
                                    "X-CodeLobby-Internal-Key",
                                    "synthetic-test-key-not-a-secret-123456")
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());

            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.headers().firstValue("Retry-After")).contains("1");
            assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
            var json = JsonMapper.builder().build().readTree(response.body());
            assertThat(json.size()).isEqualTo(3);
            assertThat(json.get("code").asString()).isEqualTo("EXECUTION_UNAVAILABLE");
            assertThat(json.get("retryable").asBoolean()).isTrue();
        }
    }
}
