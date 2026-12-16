package pl.codelobby.runner.languages.java;

import static org.junit.jupiter.api.Assertions.*;

import codelobby.protocol.Wire;

import org.junit.jupiter.api.Test;

import pl.codelobby.runner.model.*;

import java.io.*;
import java.util.*;
import java.util.zip.*;

class IsolatedCasesTests {
    private final JavaMethod method =
            new JavaMethod("Solution", "answer", List.of("String"), "String");
    private final TestSuite suite =
            new TestSuite(
                    "s",
                    TestVisibility.HIDDEN,
                    List.of("tests/HiddenTests.java"),
                    new JavaMethodExecution("HiddenTests", method),
                    List.of(new TestCaseDefinition("random-hidden-id")));

    private List<IsolatedCases.Case> cases() {
        return List.of(
                new IsolatedCases.Case(
                        "random-hidden-id", List.of("argument"), "secret-expected-value"));
    }

    @Test
    void participantInputHasNeitherExpectedValuesNorCaseIds() throws Exception {
        byte[] bytes = IsolatedCases.input(cases(), method);
        String expanded =
                new String(
                        new GZIPInputStream(new ByteArrayInputStream(bytes)).readAllBytes(),
                        java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(expanded.contains("argument"));
        assertFalse(expanded.contains("secret-expected-value"));
        assertFalse(expanded.contains("random-hidden-id"));
    }

    @Test
    void aParticipantCannotAwardItselfAcceptance() {
        byte[] fake =
                "{\"testId\":\"random-hidden-id\",\"status\":\"ACCEPTED\",\"expectedOutput\":0,\"actualOutput\":0}\n"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> IsolatedCases.compare(fake, suite, method, cases()));
    }

    @Test
    void externallyComparesTypedReturnValuesAndRedactsHiddenDiagnostics() throws Exception {
        for (String actual : List.of("secret-expected-value", "wrong")) {
            var result = IsolatedCases.compare(output(actual), suite, method, cases()).getFirst();
            assertEquals(
                    actual.equals("wrong") ? TestVerdict.WRONG_ANSWER : TestVerdict.ACCEPTED,
                    result.status());
            assertNull(result.input());
            assertNull(result.expectedOutput());
            assertNull(result.actualOutput());
        }
    }

    @Test
    void rejectsExtraResultsWrongTypesAndTruncatedStreams() throws Exception {
        assertThrows(
                IOException.class, () -> IsolatedCases.compare(output(42), suite, method, cases()));
        byte[] valid = output("secret-expected-value");
        assertThrows(
                IOException.class,
                () ->
                        IsolatedCases.compare(
                                Arrays.copyOf(valid, valid.length - 8), suite, method, cases()));
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            out.writeUTF("CL-OUTPUT-1");
            out.writeInt(1);
            out.writeBoolean(true);
            Wire.write(out, "secret-expected-value");
        }
        assertThrows(
                IOException.class,
                () -> IsolatedCases.compare(buffer.toByteArray(), suite, method, cases()));
    }

    @Test
    void decodesOnlyDeclaredHostCasesAndTypes() throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            out.writeUTF("CL-TESTS-1");
            out.writeUTF("random-hidden-id");
            out.writeInt(1);
            Wire.write(out, "argument");
            Wire.write(out, "secret-expected-value");
            out.writeUTF("");
        }
        assertEquals(
                "secret-expected-value",
                IsolatedCases.host(buffer.toByteArray(), suite, method).getFirst().expected());
        var wrongSuite =
                new TestSuite(
                        "s",
                        TestVisibility.HIDDEN,
                        suite.testFilePaths(),
                        suite.execution(),
                        List.of(new TestCaseDefinition("different-id")));
        assertThrows(
                IOException.class,
                () -> IsolatedCases.host(buffer.toByteArray(), wrongSuite, method));
    }

    @Test
    void discoversCaseIdsFromHostOutputInOrderAndRejectsDuplicateOrEmptySuites() throws Exception {
        var generated = new TestSuite("s", TestVisibility.HIDDEN, suite.testFilePaths(), suite.execution(), List.of());
        assertEquals(List.of("case-1", "case-2"), IsolatedCases.host(hostReport("case-1", "case-2"), generated, method)
                .stream().map(IsolatedCases.Case::id).toList());
        assertThrows(IOException.class, () -> IsolatedCases.host(hostReport("case-1", "case-1"), generated, method));
        assertThrows(IOException.class, () -> IsolatedCases.host(hostReport(), generated, method));
    }

    private byte[] hostReport(String... ids) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeUTF("CL-TESTS-1");
            for (String id : ids) {
                out.writeUTF(id);
                out.writeInt(1);
                Wire.write(out, "argument");
                Wire.write(out, "expected");
            }
            out.writeUTF("");
        }
        return bytes.toByteArray();
    }

    @Test
    void legacySharedSandboxProfilesFailClosed() {
        var legacy =
                new TestSuite(
                        "s",
                        TestVisibility.PUBLIC,
                        suite.testFilePaths(),
                        new JavaExecution("HiddenTests"),
                        suite.cases());
        assertThrows(
                pl.codelobby.runner.core.RequestValidationException.class,
                () -> IsolatedJavaExecutor.requireMethods(List.of(legacy)));
    }

    @Test
    void carriesAMatrixAndComparesMapsWithNestedValues() throws Exception {
        var method = new JavaMethod("Solution", "group", List.of("int[][]"), "HashMap");
        var suite = new TestSuite("s", TestVisibility.HIDDEN, List.of("tests/HiddenTests.java"),
                new JavaMethodExecution("HiddenTests", method), List.of(new TestCaseDefinition("matrix")));
        var matrix = new int[][] {{1, 2}, {}, {3}};
        var expected = new HashMap<>(Map.of("rows", List.of(matrix, new int[][] {{4}})));
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeUTF("CL-TESTS-1");
            out.writeUTF("matrix");
            out.writeInt(1);
            Wire.write(out, matrix);
            Wire.write(out, expected);
            out.writeUTF("");
        }
        var cases = IsolatedCases.host(bytes.toByteArray(), suite, method);
        assertTrue(Arrays.deepEquals(matrix, (int[][]) cases.getFirst().arguments().getFirst()));
        var equal = new LinkedHashMap<>(Map.of("rows", List.of(new int[][] {{1, 2}, {}, {3}}, new int[][] {{4}})));
        assertEquals(TestVerdict.ACCEPTED,
                IsolatedCases.compare(output(equal), suite, method, cases).getFirst().status());
        equal.put("rows", List.of(new int[][] {{9}}, new int[][] {{4}}));
        assertEquals(TestVerdict.WRONG_ANSWER,
                IsolatedCases.compare(output(equal), suite, method, cases).getFirst().status());
    }

    private byte[] output(Object value) throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            out.writeUTF("CL-OUTPUT-1");
            out.writeInt(0);
            out.writeBoolean(true);
            Wire.write(out, value);
        }
        return buffer.toByteArray();
    }
}
