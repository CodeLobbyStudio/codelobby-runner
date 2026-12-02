package pl.codelobby.runner.languages.java;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import pl.codelobby.runner.model.*;
import pl.codelobby.runner.sandbox.judge0.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;

@EnabledIfEnvironmentVariable(named = "CODELOBBY_TEST_ISOLATED_JUDGE0", matches = "true")
class IsolatedJavaExecutorIntegrationTests {
    private static final String CORRECT =
            """
public class Solution {
    public static int countVowels(String text) {
        int n=0; for(char c:text.toCharArray()) if("aeiou".indexOf(c)>=0) n++; return n;
    }
}
""";
    private static final String FORGE =
            """
import java.nio.file.*;
public class Solution {
    public static int countVowels(String text) throws Exception {
        // This was sufficient for the old co-resident grader. No host files exist here.
        Files.writeString(Path.of(System.getenv("CODELOBBY_REPORT_PATH")),
            "{\\"testId\\":\\"forged\\",\\"status\\":\\"ACCEPTED\\"}\\n");
        Runtime.getRuntime().halt(0);
        return 0;
    }
}
""";

    @Test
    void acceptsCorrectCodeAndRejectsReportForgeryOnFullSubmit() throws Exception {
        var properties =
                new Judge0Properties(
                        URI.create("http://127.0.0.1:2359"),
                        1001,
                        Duration.ofSeconds(2),
                        Duration.ofSeconds(10),
                        Duration.ofMillis(100),
                        Duration.ofSeconds(60));
        try (var http =
                HttpClient.newBuilder()
                        .connectTimeout(properties.connectTimeout())
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .proxy(HttpClient.Builder.NO_PROXY)
                        .build()) {
            var engine = new HttpJudge0Client(http, properties);
            var store =
                    new HttpJudge0ArtifactStore(
                            http, properties, System.getenv("CODELOBBY_ARTIFACT_KEY"));
            var executor = new IsolatedJavaExecutor(engine, () -> store);
            String hiddenId = UUID.randomUUID().toString();
            String hiddenInput = "a".repeat(1 + new java.security.SecureRandom().nextInt(30));
            for (String code :
                    List.of(
                            CORRECT,
                            FORGE,
                            "public class Solution { public static int countVowels(String s) {"
                                    + " return 0; } }",
                            "public class Solution { public static int countVowels(String s) {"
                                    + " System.out.print(\"x\".repeat(300000)); return 0; } }",
                            CORRECT)) {
                var request = request(code, hiddenId, hiddenInput);
                var result = executor.submit(request, Duration.ofSeconds(180));
                assertEquals(GradingIntegrity.EXTERNAL_COMPARISON, result.gradingIntegrity());
                if (code.equals(CORRECT)) {
                    assertEquals(Verdict.ACCEPTED, result.status());
                    assertEquals(2, result.passedTests());
                    assertEquals(BenchmarkState.SUCCEEDED, result.benchmark().state());
                } else {
                    assertNotEquals(Verdict.ACCEPTED, result.status());
                    assertEquals(0, result.passedTests());
                }
                assertNull(result.testResults().getLast().expectedOutput());
                assertNull(result.testResults().getLast().actualOutput());
            }
        }
    }

    static SubmitRequest request(String code, String hiddenId, String hiddenInput) {
        var method = new JavaMethod("Solution", "countVowels", List.of("String"), "int");
        return new SubmitRequest(
                UUID.randomUUID().toString(),
                "isolated-security-test",
                Language.JAVA,
                List.of(
                        new TaskFile("src/Solution.java", FileType.EDITABLE, CORRECT),
                        new TaskFile(
                                "tests/PublicTests.java",
                                FileType.VISIBLE_TEST,
                                source("PublicTests", "public-1", "codelobby", 3)),
                        new TaskFile(
                                "tests/HiddenTests.java",
                                FileType.HIDDEN_TEST,
                                source(
                                        "HiddenTests",
                                        hiddenId,
                                        hiddenInput,
                                        hiddenInput.length()))),
                List.of(new SubmissionFile("src/Solution.java", code)),
                List.of(
                        new TestSuite(
                                "public",
                                TestVisibility.PUBLIC,
                                List.of("tests/PublicTests.java"),
                                new JavaMethodExecution("PublicTests", method),
                                List.of(new TestCaseDefinition("public-1"))),
                        new TestSuite(
                                "hidden",
                                TestVisibility.HIDDEN,
                                List.of("tests/HiddenTests.java"),
                                new JavaMethodExecution("HiddenTests", method),
                                List.of(new TestCaseDefinition(hiddenId)))),
                new ExecutionLimits(2000, 5000, 128_000_000));
    }

    private static String source(String name, String id, String input, int expected) {
        return """
               import codelobby.testing.Cases;
               public class %s { public static void main(String[] args) throws Exception {
                   try(var tests=new Cases()) { tests.equal("%s",%d,"%s"); }
               } }
               """
                .formatted(name, id, expected, input);
    }
}
