package pl.codelobby.runner.languages.java;

import codelobby.protocol.Wire;

import pl.codelobby.runner.model.*;

import tools.jackson.databind.json.JsonMapper;

import java.io.*;
import java.util.*;
import java.util.zip.*;

/**
 * Expected values are decoded only from the host-only sandbox and never serialized into participant
 * input.
 */
final class IsolatedCases {
    record Case(String id, List<Object> arguments, Object expected) {
        @Override
        public String toString() {
            return "Case[<redacted>]";
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private IsolatedCases() {}

    static long weight(List<Case> cases) {
        long total = 0;
        for (var test : cases) {
            for (Object argument : test.arguments()) total += weight(argument);
            total += weight(test.expected());
        }
        return total;
    }

    private static long weight(Object value) {
        if (value == null) return 1;
        if (value instanceof String s) return 4L + s.length() * 3L;
        if (value instanceof Object[] array) {
            long total = 16L + array.length * 8L;
            for (Object member : array) total += weight(member);
            return total;
        }
        if (value instanceof Collection<?> collection) {
            long total = 16L + collection.size() * 32L;
            for (Object member : collection) total += weight(member);
            return total;
        }
        if (value instanceof Map<?, ?> map) {
            long total = 16L + map.size() * 48L;
            for (var entry : map.entrySet()) {
                total += weight(entry.getKey()) + weight(entry.getValue());
            }
            return total;
        }
        if (value.getClass().isArray()) return 4L + java.lang.reflect.Array.getLength(value) * 8L;
        return 8;
    }

    static List<Case> host(byte[] bytes, TestSuite suite, JavaMethod method) throws IOException {
        var result = new ArrayList<Case>();
        var ids = new HashSet<String>();
        boolean discover = suite.cases().isEmpty();
        try (var in = reader(bytes)) {
            if (!in.readUTF().equals("CL-TESTS-1")) throw new IOException("Host protocol");
            for (String id = in.readUTF(); !id.isEmpty(); id = in.readUTF()) {
                int index = result.size();
                if (index >= 200 || !id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}") || !ids.add(id)
                        || (!discover && (index >= suite.cases().size() || !suite.cases().get(index).testId().equals(id)))) {
                    throw new IOException("Case identity");
                }
                int count = in.readInt();
                if (count != method.parameterTypes().size())
                    throw new IOException("Argument count");
                var args = new ArrayList<Object>();
                for (int p = 0; p < count; p++) {
                    Object value = Wire.read(in);
                    if (!Wire.matches(method.parameterTypes().get(p), value))
                        throw new IOException("Argument type");
                    args.add(value);
                }
                Object expected = Wire.read(in);
                if (!Wire.matches(method.returnType(), expected))
                    throw new IOException("Return type");
                result.add(new Case(id, Collections.unmodifiableList(args), expected));
            }
            if (result.isEmpty() || (!discover && result.size() != suite.cases().size()) || in.read() != -1)
                throw new IOException("Invalid host case count");
        }
        return List.copyOf(result);
    }

    static byte[] input(List<Case> cases, JavaMethod method) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeUTF("CL-INPUT-1");
            out.writeUTF(method.className());
            out.writeUTF(method.methodName());
            out.writeUTF(method.returnType());
            out.writeInt(method.parameterTypes().size());
            for (String type : method.parameterTypes()) out.writeUTF(type);
            out.writeInt(cases.size());
            // Deliberately omit both test IDs and expected outputs.
            for (var test : cases)
                for (Object argument : test.arguments()) Wire.write(out, argument);
        }
        return bytes.toByteArray();
    }

    static List<TestResult> compare(
            byte[] bytes, TestSuite suite, JavaMethod method, List<Case> cases) throws IOException {
        var result = new ArrayList<TestResult>();
        try (var in = reader(bytes)) {
            if (!in.readUTF().equals("CL-OUTPUT-1")) throw new IOException("Participant protocol");
            for (int index = 0; index < cases.size(); index++) {
                if (in.readInt() != index) throw new IOException("Output order");
                boolean success = in.readBoolean();
                Object actual = success ? Wire.read(in) : null;
                if (success && !Wire.matches(method.returnType(), actual))
                    throw new IOException("Output type");
                var test = cases.get(index);
                var verdict =
                        !success
                                ? TestVerdict.RUNTIME_ERROR
                                : Wire.equalValues(test.expected(), actual)
                                        ? TestVerdict.ACCEPTED
                                        : TestVerdict.WRONG_ANSWER;
                boolean expose = suite.visibility() == TestVisibility.PUBLIC;
                result.add(
                        new TestResult(
                                test.id(),
                                suite.suiteId(),
                                suite.visibility(),
                                verdict,
                                expose ? diagnostic(test.arguments()) : null,
                                expose ? diagnostic(test.expected()) : null,
                                expose ? diagnostic(actual) : null,
                                null,
                                null));
            }
            if (in.read() != -1) throw new IOException("Extra participant output");
        }
        return List.copyOf(result);
    }

    private static tools.jackson.databind.JsonNode diagnostic(Object value) {
        try {
            byte[] bytes = JSON.writeValueAsBytes(value);
            return bytes.length > 4096 ? null : JSON.readTree(bytes);
        } catch (tools.jackson.core.JacksonException unavailable) {
            return null;
        }
    }

    private static DataInputStream reader(byte[] bytes) throws IOException {
        return new DataInputStream(
                new FilterInputStream(new GZIPInputStream(new ByteArrayInputStream(bytes))) {
                    private long left = 32L * 1024 * 1024;

                    @Override
                    public int read() throws IOException {
                        int value = super.read();
                        if (value != -1 && --left < 0)
                            throw new IOException("Expanded report limit");
                        return value;
                    }

                    @Override
                    public int read(byte[] b, int offset, int size) throws IOException {
                        int n = in.read(b, offset, (int) Math.min(size, left + 1));
                        if (n > 0 && (left -= n) < 0)
                            throw new IOException("Expanded report limit");
                        return n;
                    }
                });
    }
}
