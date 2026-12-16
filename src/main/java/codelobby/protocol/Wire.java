package codelobby.protocol;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Bounded data values. Class names received on the wire resolve only to built-in types. */
public final class Wire {
    private static final int MAX_LENGTH = 200_000;
    private static final int MAX_DEPTH = 16;
    private static final int MAX_ITEMS = 400_000;

    private Wire() {}

    public static void write(DataOutputStream out, Object value) throws IOException {
        write(out, value, 0, new int[] {MAX_ITEMS});
    }

    private static void write(DataOutputStream out, Object value, int depth, int[] items) throws IOException {
        checkDepth(depth);
        if (value == null) {
            out.writeByte(0);
        } else if (value instanceof Integer n) {
            out.writeByte(1);
            out.writeInt(n);
        } else if (value instanceof Long n) {
            out.writeByte(2);
            out.writeLong(n);
        } else if (value instanceof Boolean n) {
            out.writeByte(3);
            out.writeBoolean(n);
        } else if (value instanceof Double n) {
            out.writeByte(4);
            out.writeDouble(finite(n));
        } else if (value instanceof String s) {
            out.writeByte(5);
            string(out, s);
        } else if (value instanceof int[] a) {
            out.writeByte(6);
            writeLength(out, a.length, items);
            for (int n : a) out.writeInt(n);
        } else if (value instanceof long[] a) {
            out.writeByte(7);
            writeLength(out, a.length, items);
            for (long n : a) out.writeLong(n);
        } else if (value instanceof boolean[] a) {
            out.writeByte(8);
            writeLength(out, a.length, items);
            for (boolean n : a) out.writeBoolean(n);
        } else if (value instanceof double[] a) {
            out.writeByte(9);
            writeLength(out, a.length, items);
            for (double n : a) out.writeDouble(finite(n));
        } else if (value instanceof String[] a) {
            out.writeByte(10);
            writeLength(out, a.length, items);
            for (String n : a) {
                out.writeBoolean(n != null);
                if (n != null) string(out, n);
            }
        } else if (value instanceof Byte n) {
            out.writeByte(11);
            out.writeByte(n);
        } else if (value instanceof Short n) {
            out.writeByte(12);
            out.writeShort(n);
        } else if (value instanceof Character n) {
            out.writeByte(13);
            out.writeChar(n);
        } else if (value instanceof Float n) {
            out.writeByte(14);
            out.writeFloat((float) finite(n));
        } else if (value.getClass().isArray()) {
            Class<?> component = value.getClass().getComponentType();
            String componentName = component.getSimpleName();
            if (arrayComponent(componentName) != component) throw new IOException("Unsupported array");
            out.writeByte(15);
            out.writeUTF(componentName);
            int size = Array.getLength(value);
            writeLength(out, size, items);
            for (int index = 0; index < size; index++) {
                write(out, Array.get(value, index), depth + 1, items);
            }
        } else if (value instanceof List<?> list) {
            out.writeByte(16);
            writeLength(out, list.size(), items);
            for (var entry : list) write(out, entry, depth + 1, items);
        } else if (value instanceof Map<?, ?> map) {
            out.writeByte(17);
            writeLength(out, map.size(), items);
            for (var entry : map.entrySet()) {
                requireScalar(entry.getKey());
                write(out, entry.getKey(), depth + 1, items);
                write(out, entry.getValue(), depth + 1, items);
            }
        } else if (value instanceof Set<?> set) {
            out.writeByte(18);
            writeLength(out, set.size(), items);
            for (var entry : set) {
                requireScalar(entry);
                write(out, entry, depth + 1, items);
            }
        } else {
            throw new IOException("Unsupported value type");
        }
    }

    public static Object read(DataInputStream in) throws IOException {
        return read(in, 0, new int[] {MAX_ITEMS});
    }

    private static Object read(DataInputStream in, int depth, int[] items) throws IOException {
        checkDepth(depth);
        return switch (in.readUnsignedByte()) {
            case 0 -> null;
            case 1 -> in.readInt();
            case 2 -> in.readLong();
            case 3 -> in.readBoolean();
            case 4 -> finite(in.readDouble());
            case 5 -> string(in);
            case 6 -> {
                int[] a = new int[readLength(in, items)];
                for (int i = 0; i < a.length; i++) a[i] = in.readInt();
                yield a;
            }
            case 7 -> {
                long[] a = new long[readLength(in, items)];
                for (int i = 0; i < a.length; i++) a[i] = in.readLong();
                yield a;
            }
            case 8 -> {
                boolean[] a = new boolean[readLength(in, items)];
                for (int i = 0; i < a.length; i++) a[i] = in.readBoolean();
                yield a;
            }
            case 9 -> {
                double[] a = new double[readLength(in, items)];
                for (int i = 0; i < a.length; i++) a[i] = finite(in.readDouble());
                yield a;
            }
            case 10 -> {
                String[] a = new String[readLength(in, items)];
                for (int i = 0; i < a.length; i++) a[i] = in.readBoolean() ? string(in) : null;
                yield a;
            }
            case 11 -> in.readByte();
            case 12 -> in.readShort();
            case 13 -> in.readChar();
            case 14 -> (float) finite(in.readFloat());
            case 15 -> readArray(in, depth, items);
            case 16 -> {
                int size = readLength(in, items);
                var list = new ArrayList<Object>(size);
                for (int i = 0; i < size; i++) list.add(read(in, depth + 1, items));
                yield list;
            }
            case 17 -> {
                int size = readLength(in, items);
                var map = new LinkedHashMap<>();
                for (int i = 0; i < size; i++) {
                    var key = read(in, depth + 1, items);
                    requireScalar(key);
                    if (map.containsKey(key)) throw new IOException("Duplicate map key");
                    map.put(key, read(in, depth + 1, items));
                }
                yield map;
            }
            case 18 -> {
                int size = readLength(in, items);
                var set = new LinkedHashSet<>();
                for (int i = 0; i < size; i++) {
                    var entry = read(in, depth + 1, items);
                    requireScalar(entry);
                    if (!set.add(entry)) throw new IOException("Duplicate set value");
                }
                yield set;
            }
            default -> throw new IOException("Invalid value tag");
        };
    }

    private static Object readArray(DataInputStream in, int depth, int[] items) throws IOException {
        String name = in.readUTF();
        Class<?> component = arrayComponent(name);
        int size = readLength(in, items);
        var array = Array.newInstance(component, size);
        for (int index = 0; index < size; index++) {
            Object value = read(in, depth + 1, items);
            if (!matches(component, value)) throw new IOException("Invalid array element");
            Array.set(array, index, value);
        }
        return array;
    }

    private static Class<?> arrayComponent(String name) throws IOException {
        try {
            Class<?> component = type(name);
            if (name.endsWith("[]".repeat(8))) throw new IOException("Array dimensions");
            return component;
        } catch (IllegalArgumentException failure) {
            throw new IOException("Unsupported array component", failure);
        }
    }

    private static double finite(double n) throws IOException {
        if (!Double.isFinite(n)) throw new IOException("Nonfinite value");
        return n;
    }

    private static void requireScalar(Object value) throws IOException {
        if (value != null && !(value instanceof String || value instanceof Boolean
                || value instanceof Character || value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long
                || value instanceof Float || value instanceof Double)) {
            throw new IOException("Map keys and set members must be scalar values");
        }
    }

    private static void checkDepth(int depth) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("Nested value limit");
    }

    private static void checkLength(int length, int[] items) throws IOException {
        if (length < 0 || length > MAX_LENGTH || length > items[0]) {
            throw new IOException("Container size limit");
        }
        items[0] -= length;
    }

    private static void writeLength(DataOutputStream out, int length, int[] items) throws IOException {
        checkLength(length, items);
        out.writeInt(length);
    }

    private static int readLength(DataInputStream in, int[] items) throws IOException {
        int length = in.readInt();
        checkLength(length, items);
        return length;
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
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException failure) {
            throw new IOException("Invalid UTF-8");
        }
    }

    public static Class<?> type(String name) {
        if (name == null) throw new IllegalArgumentException("Unsupported Java type");
        int bracket = name.indexOf('[');
        String base = bracket < 0 ? name : name.substring(0, bracket);
        Class<?> type = switch (base) {
            case "byte" -> byte.class;
            case "short" -> short.class;
            case "int" -> int.class;
            case "long" -> long.class;
            case "char" -> char.class;
            case "float" -> float.class;
            case "double" -> double.class;
            case "boolean" -> boolean.class;
            case "Byte" -> Byte.class;
            case "Short" -> Short.class;
            case "Integer" -> Integer.class;
            case "Long" -> Long.class;
            case "Character" -> Character.class;
            case "Float" -> Float.class;
            case "Double" -> Double.class;
            case "Boolean" -> Boolean.class;
            case "String" -> String.class;
            case "List" -> List.class;
            case "ArrayList" -> ArrayList.class;
            case "Map" -> Map.class;
            case "HashMap" -> HashMap.class;
            case "LinkedHashMap" -> LinkedHashMap.class;
            case "Set" -> Set.class;
            case "HashSet" -> HashSet.class;
            case "LinkedHashSet" -> LinkedHashSet.class;
            default -> throw new IllegalArgumentException("Unsupported Java type");
        };
        if (bracket < 0) return type;
        String suffix = name.substring(bracket);
        int dimensions = suffix.length() / 2;
        if (dimensions < 1 || dimensions > 8 || !suffix.equals("[]".repeat(dimensions))) {
            throw new IllegalArgumentException("Unsupported array dimensions");
        }
        return Array.newInstance(type, new int[dimensions]).getClass();
    }

    public static boolean matches(String name, Object value) {
        return matches(type(name), value);
    }

    private static boolean matches(Class<?> type, Object value) {
        if (value == null) return !type.isPrimitive();
        return type.isPrimitive() ? wrapper(type).isInstance(value) : type.isInstance(value);
    }

    private static Class<?> wrapper(Class<?> type) {
        return switch (type.getName()) {
            case "byte" -> Byte.class;
            case "short" -> Short.class;
            case "int" -> Integer.class;
            case "long" -> Long.class;
            case "char" -> Character.class;
            case "float" -> Float.class;
            case "double" -> Double.class;
            case "boolean" -> Boolean.class;
            default -> type;
        };
    }

    public static boolean equalValues(Object expected, Object actual) {
        if (expected instanceof Object[] first && actual instanceof Object[] second) {
            if (first.length != second.length) return false;
            for (int i = 0; i < first.length; i++) {
                if (!equalValues(first[i], second[i])) return false;
            }
            return true;
        }
        if (expected instanceof List<?> first && actual instanceof List<?> second) {
            if (first.size() != second.size()) return false;
            var other = second.iterator();
            for (var member : first) {
                if (!equalValues(member, other.next())) return false;
            }
            return true;
        }
        if (expected instanceof Map<?, ?> first && actual instanceof Map<?, ?> second) {
            if (!first.keySet().equals(second.keySet())) return false;
            for (var entry : first.entrySet()) {
                if (!equalValues(entry.getValue(), second.get(entry.getKey()))) return false;
            }
            return true;
        }
        return Objects.deepEquals(expected, actual);
    }
}
