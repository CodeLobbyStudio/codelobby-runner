package codelobby.protocol;

import java.io.*;
import java.nio.charset.StandardCharsets;

/** Bounded primitive values only. Never uses Java object deserialization. */
public final class Wire {
    private Wire() {}

    public static void write(DataOutputStream out, Object value) throws IOException {
        if (value == null) {
            out.writeByte(0);
            return;
        }
        if (value instanceof Integer n) {
            out.writeByte(1);
            out.writeInt(n);
        } else if (value instanceof Long n) {
            out.writeByte(2);
            out.writeLong(n);
        } else if (value instanceof Boolean n) {
            out.writeByte(3);
            out.writeBoolean(n);
        } else if (value instanceof Double n && Double.isFinite(n)) {
            out.writeByte(4);
            out.writeDouble(n);
        } else if (value instanceof String s) {
            out.writeByte(5);
            string(out, s);
        } else if (value instanceof int[] a) {
            out.writeByte(6);
            length(out, a.length);
            for (int n : a) out.writeInt(n);
        } else if (value instanceof long[] a) {
            out.writeByte(7);
            length(out, a.length);
            for (long n : a) out.writeLong(n);
        } else if (value instanceof boolean[] a) {
            out.writeByte(8);
            length(out, a.length);
            for (boolean n : a) out.writeBoolean(n);
        } else if (value instanceof double[] a) {
            out.writeByte(9);
            length(out, a.length);
            for (double n : a) {
                if (!Double.isFinite(n)) throw new IOException("Nonfinite value");
                out.writeDouble(n);
            }
        } else if (value instanceof String[] a) {
            out.writeByte(10);
            length(out, a.length);
            for (String n : a) {
                out.writeBoolean(n != null);
                if (n != null) string(out, n);
            }
        } else throw new IOException("Unsupported value type");
    }

    public static Object read(DataInputStream in) throws IOException {
        return switch (in.readUnsignedByte()) {
            case 0 -> null;
            case 1 -> in.readInt();
            case 2 -> in.readLong();
            case 3 -> in.readBoolean();
            case 4 -> finite(in.readDouble());
            case 5 -> string(in);
            case 6 -> {
                int[] a = new int[length(in)];
                for (int i = 0; i < a.length; i++) a[i] = in.readInt();
                yield a;
            }
            case 7 -> {
                long[] a = new long[length(in)];
                for (int i = 0; i < a.length; i++) a[i] = in.readLong();
                yield a;
            }
            case 8 -> {
                boolean[] a = new boolean[length(in)];
                for (int i = 0; i < a.length; i++) a[i] = in.readBoolean();
                yield a;
            }
            case 9 -> {
                double[] a = new double[length(in)];
                for (int i = 0; i < a.length; i++) a[i] = finite(in.readDouble());
                yield a;
            }
            case 10 -> {
                String[] a = new String[length(in)];
                for (int i = 0; i < a.length; i++) a[i] = in.readBoolean() ? string(in) : null;
                yield a;
            }
            default -> throw new IOException("Invalid value tag");
        };
    }

    private static double finite(double n) throws IOException {
        if (!Double.isFinite(n)) throw new IOException("Nonfinite value");
        return n;
    }

    private static void length(DataOutputStream out, int length) throws IOException {
        if (length > 200_000) throw new IOException("Array limit");
        out.writeInt(length);
    }

    private static int length(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > 200_000) throw new IOException("Array limit");
        return n;
    }

    private static void string(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 1_000_000) throw new IOException("String limit");
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String string(DataInputStream in) throws IOException {
        int n = in.readInt();
        if (n < 0 || n > 1_000_000) throw new IOException("String limit");
        byte[] bytes = new byte[n];
        in.readFully(bytes);
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString();
        } catch (java.nio.charset.CharacterCodingException failure) {
            throw new IOException("Invalid UTF-8");
        }
    }

    public static Class<?> type(String name) {
        return switch (name) {
            case "int" -> int.class;
            case "long" -> long.class;
            case "boolean" -> boolean.class;
            case "double" -> double.class;
            case "String" -> String.class;
            case "int[]" -> int[].class;
            case "long[]" -> long[].class;
            case "boolean[]" -> boolean[].class;
            case "double[]" -> double[].class;
            case "String[]" -> String[].class;
            default -> throw new IllegalArgumentException("Unsupported Java type");
        };
    }

    public static boolean matches(String name, Object value) {
        Class<?> type = type(name);
        if (value == null) return !type.isPrimitive();
        return switch (name) {
            case "int" -> value instanceof Integer;
            case "long" -> value instanceof Long;
            case "double" -> value instanceof Double;
            case "boolean" -> value instanceof Boolean;
            default -> type.isInstance(value);
        };
    }
}
