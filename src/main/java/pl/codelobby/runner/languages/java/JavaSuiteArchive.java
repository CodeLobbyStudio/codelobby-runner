package pl.codelobby.runner.languages.java;

import pl.codelobby.runner.model.FileType;
import pl.codelobby.runner.model.TestVisibility;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Creates the in-memory Judge0 multi-file payload for one validated Java suite. */
public final class JavaSuiteArchive {

    private static final Pattern SOURCE_PATH =
            Pattern.compile(
                    "(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*/)*[A-Za-z0-9_-][A-Za-z0-9_.-]*\\.java");
    private static final Pattern MAIN_CLASS =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");
    private static final String COMPILE =
            """
            #!/bin/bash
            # CODELOBBY_BUILD_LIMITS %d %d
            set -euo pipefail
            mkdir -p .codelobby/classes
            sources=(
            %s)
            exec /usr/local/bin/java-with-budget.sh compiler .codelobby/CompileSuite.java \\
                '%s' %d "${sources[@]}"
            """;
    private static final String RUN =
            """
            #!/bin/bash
            set -euo pipefail
            export CODELOBBY_REPORT_PATH="$PWD/.codelobby/report.ndjson"
            : > "$CODELOBBY_REPORT_PATH"
            exec /usr/local/bin/java-with-budget.sh java -classpath .codelobby/classes '%s'
            """;

    public byte[] create(JavaSuitePlan plan) {
        return create(plan, 10_000, 20_000);
    }

    public byte[] create(JavaSuitePlan plan, int compilationCpuMs, int compilationWallMs) {
        return create(plan, compilationCpuMs, compilationWallMs, FileType.VISIBLE_TEST);
    }

    /** Explicit Submit path keeps hidden sources out of the public Run archive API. */
    public byte[] createSubmit(
            JavaSuitePlan plan,
            TestVisibility visibility,
            int compilationCpuMs,
            int compilationWallMs) {
        if (visibility == null) {
            throw new IllegalArgumentException("Suite visibility is required");
        }
        return create(
                plan,
                compilationCpuMs,
                compilationWallMs,
                visibility == TestVisibility.PUBLIC ? FileType.VISIBLE_TEST : FileType.HIDDEN_TEST);
    }

    private byte[] create(
            JavaSuitePlan plan, int compilationCpuMs, int compilationWallMs, FileType testType) {
        return create(plan, compilationCpuMs, compilationWallMs, testType, java.util.Map.of());
    }

    byte[] isolated(JavaSuitePlan plan, int cpu, int wall, byte[] input) {
        byte[] wire;
        try (var source = codelobby.protocol.Wire.class.getResourceAsStream("Wire.class")) {
            wire = source.readAllBytes();
        } catch (IOException failure) {
            throw new IllegalStateException("Protocol unavailable");
        }
        var extra = new java.util.HashMap<String, byte[]>();
        extra.put(".codelobby/classes/codelobby/protocol/Wire.class", wire);
        if (input != null) extra.put(".codelobby/input.bin", input);
        return create(plan, cpu, wall, FileType.VISIBLE_TEST, extra);
    }

    private byte[] create(
            JavaSuitePlan plan,
            int compilationCpuMs,
            int compilationWallMs,
            FileType testType,
            java.util.Map<String, byte[]> extra) {
        if (compilationCpuMs < 1
                || compilationCpuMs > 10_000
                || compilationWallMs < 1
                || compilationWallMs > 20_000) {
            throw new IllegalArgumentException("Invalid Java compilation budget");
        }
        if (!MAIN_CLASS.matcher(plan.mainClass()).matches() || plan.files().isEmpty()) {
            throw new IllegalArgumentException("Invalid Java suite archive input");
        }

        var bytes = new ByteArrayOutputStream();
        var sources = new StringBuilder();
        var hostSources = new StringBuilder();
        int hostCount = 0;
        try (var zip = new ZipOutputStream(bytes, StandardCharsets.UTF_8)) {
            for (var entry : extra.entrySet()) {
                var name = new ZipEntry(entry.getKey());
                name.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0));
                zip.putNextEntry(name);
                zip.write(entry.getValue());
                zip.closeEntry();
            }
            for (var file : plan.files()) {
                if (!SOURCE_PATH.matcher(file.path()).matches()
                        || (file.type() != FileType.EDITABLE
                                && file.type() != FileType.READ_ONLY
                                && file.type() != testType)) {
                    throw new IllegalArgumentException("Invalid Java suite archive source");
                }
                String entry = "sources/" + file.path();
                writeEntry(zip, entry, file.content());
                if (file.type() == testType) {
                    hostSources.append("    '").append(entry).append("'\n");
                    hostCount++;
                } else {
                    sources.append("    '").append(entry).append("'\n");
                }
            }
            if (hostCount == 0) {
                throw new IllegalArgumentException("Java suite requires host test sources");
            }
            writeEntry(zip, ".codelobby/CompileSuite.java", compilerDriver());
            writeEntry(
                    zip,
                    "compile",
                    COMPILE.formatted(
                            compilationCpuMs,
                            compilationWallMs,
                            hostSources.toString() + sources,
                            plan.mainClass(),
                            hostCount));
            writeEntry(zip, "run", RUN.formatted(plan.mainClass()));
        } catch (IOException exception) {
            // ZIP errors can include entry names. Keep them out of runner diagnostics.
            throw new IllegalStateException("Could not build Java suite archive");
        }
        return bytes.toByteArray();
    }

    private static String compilerDriver() throws IOException {
        try (var resource = JavaSuiteArchive.class.getResourceAsStream("CompileSuite.java")) {
            if (resource == null) {
                throw new IllegalStateException("Java compiler driver is unavailable");
            }
            return new String(resource.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void writeEntry(ZipOutputStream zip, String name, String content)
            throws IOException {
        var entry = new ZipEntry(name);
        entry.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0));
        zip.putNextEntry(entry);
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
