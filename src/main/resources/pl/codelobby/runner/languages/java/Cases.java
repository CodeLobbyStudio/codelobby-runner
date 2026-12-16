package codelobby.testing;

import codelobby.protocol.Wire;

import java.io.*;
import java.nio.file.*;
import java.util.zip.GZIPOutputStream;

/**
 * Host-only test generator. This class and its expected values never enter the participant sandbox.
 */
public final class Cases implements AutoCloseable {
    private final DataOutputStream out;
    private int count;

    public Cases() throws IOException {
        out =
                new DataOutputStream(
                        new BufferedOutputStream(
                                new GZIPOutputStream(
                                        Files.newOutputStream(
                                                Path.of(System.getenv("CODELOBBY_REPORT_PATH"))))));
        out.writeUTF("CL-TESTS-1");
    }

    public void equal(String id, Object expected, Object... arguments) throws IOException {
        if (++count > 200
                || id == null
                || !id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || arguments.length > 8) throw new IOException("Invalid case");
        out.writeUTF(id);
        out.writeInt(arguments.length);
        for (Object argument : arguments) Wire.write(out, argument);
        Wire.write(out, expected);
    }

    /** Treats an array of references, including a matrix, as a single method argument. */
    public void equalOne(String id, Object expected, Object argument) throws IOException {
        equal(id, expected, new Object[] {argument});
    }

    @Override
    public void close() throws IOException {
        out.writeUTF("");
        out.close();
    }
}
