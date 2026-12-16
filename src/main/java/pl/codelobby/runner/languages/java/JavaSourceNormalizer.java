package pl.codelobby.runner.languages.java;

import pl.codelobby.runner.model.SubmissionFile;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * Groups programs that differ only in comments and formatting. Outside string, char and text-block
 * literals, comments are removed and whitespace is dropped, except for one space where removing it
 * could join two tokens (two word characters, or two operator characters). Literal contents are kept
 * byte for byte. A file containing a Unicode escape ({@code \}{@code u}) is kept verbatim, because
 * escapes are translated before Java lexes comments and literals.
 */
final class JavaSourceNormalizer {
    private static final String OPERATORS = "+-*/%<>=!&|^~?:.@";

    private JavaSourceNormalizer() {}

    /** Hash of the normalized program: file paths kept, files in path order. */
    static String programHash(List<SubmissionFile> files) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var file : files.stream().sorted(Comparator.comparing(SubmissionFile::path)).toList()) {
                update(digest, file.path());
                update(digest, file.path().endsWith(".java") ? normalize(file.content()) : file.content());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static void update(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(Integer.toString(bytes.length).getBytes(StandardCharsets.US_ASCII));
        digest.update((byte) ':');
        digest.update(bytes);
    }

    static String normalize(String source) {
        if (source.contains("\\u")) return source;
        var out = new StringBuilder(source.length());
        int i = 0;
        int length = source.length();
        boolean pendingSpace = false;
        while (i < length) {
            char c = source.charAt(i);
            if (Character.isWhitespace(c)) {
                pendingSpace = true;
                i++;
            } else if (source.startsWith("//", i)) {
                while (i < length && source.charAt(i) != '\n' && source.charAt(i) != '\r') i++;
                pendingSpace = true;
            } else if (source.startsWith("/*", i)) {
                int end = source.indexOf("*/", i + 2);
                if (end < 0) return source;
                i = end + 2;
                pendingSpace = true;
            } else {
                int end;
                if (source.startsWith("\"\"\"", i)) {
                    end = textBlockEnd(source, i + 3);
                } else if (c == '"' || c == '\'') {
                    end = literalEnd(source, i + 1, c);
                } else {
                    end = i + 1;
                }
                if (end < 0) return source;
                if (pendingSpace && !out.isEmpty() && joins(out.charAt(out.length() - 1), c)) out.append(' ');
                pendingSpace = false;
                out.append(source, i, end);
                i = end;
            }
        }
        return out.toString();
    }

    /** Index just after the closing quote of a string or char literal, or -1 when it is malformed. */
    private static int literalEnd(String source, int from, char quote) {
        for (int i = from; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == quote) {
                return i + 1;
            } else if (c == '\n' || c == '\r') {
                return -1;
            }
        }
        return -1;
    }

    /** Index just after the closing delimiter of a text block, or -1 when it is malformed. */
    private static int textBlockEnd(String source, int from) {
        for (int i = from; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\\') {
                i++;
            } else if (source.startsWith("\"\"\"", i)) {
                return i + 3;
            }
        }
        return -1;
    }

    private static boolean joins(char previous, char next) {
        return (word(previous) && word(next))
                || (OPERATORS.indexOf(previous) >= 0 && OPERATORS.indexOf(next) >= 0);
    }

    private static boolean word(char c) {
        return Character.isJavaIdentifierPart(c);
    }
}
