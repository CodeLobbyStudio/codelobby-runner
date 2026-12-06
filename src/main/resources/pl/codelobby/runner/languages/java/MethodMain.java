package codelobby.internal;

import codelobby.protocol.Wire;

import java.io.*;
import java.lang.reflect.Modifier;
import java.nio.file.*;
import java.util.zip.*;

/**
 * Emits untrusted return values only. It has no test sources, expected values or verdict authority.
 */
public final class MethodMain {
    public static void main(String[] args) throws Exception {
        try (var rawInput =
                        new GZIPInputStream(Files.newInputStream(Path.of(".codelobby/input.bin")));
                var rawOutput =
                        new GZIPOutputStream(
                                Files.newOutputStream(
                                        Path.of(System.getenv("CODELOBBY_REPORT_PATH"))));
                var in = new DataInputStream(new BufferedInputStream(rawInput));
                var out = new DataOutputStream(new BufferedOutputStream(rawOutput))) {
            if (!in.readUTF().equals("CL-INPUT-1")) throw new IOException("Invalid input");
            String target = in.readUTF(), name = in.readUTF(), result = in.readUTF();
            int parameters = in.readInt();
            if (parameters < 0 || parameters > 8) throw new IOException("Invalid arity");
            Class<?>[] types = new Class<?>[parameters];
            for (int i = 0; i < parameters; i++) types[i] = Wire.type(in.readUTF());
            var method = Class.forName(target).getMethod(name, types);
            if (!Modifier.isStatic(method.getModifiers())
                    || method.getReturnType() != Wire.type(result))
                throw new IOException("Invalid method");
            int count = in.readInt();
            if (count < 1 || count > 200) throw new IOException("Invalid count");
            out.writeUTF("CL-OUTPUT-1");
            for (int index = 0; index < count; index++) {
                Object[] values = new Object[parameters];
                for (int p = 0; p < parameters; p++) values[p] = Wire.read(in);
                Object value = null;
                boolean success = false;
                try {
                    value = method.invoke(null, values);
                    success = true;
                } catch (java.lang.reflect.InvocationTargetException failure) {
                    /* no participant diagnostics */
                }
                out.writeInt(index);
                out.writeBoolean(success);
                if (success) Wire.write(out, value);
                out.flush();
            }
        }
    }
}
