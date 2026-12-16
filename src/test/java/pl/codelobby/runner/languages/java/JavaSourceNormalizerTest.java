package pl.codelobby.runner.languages.java;

import org.junit.jupiter.api.Test;
import pl.codelobby.runner.model.SpeedRankingRequest;
import pl.codelobby.runner.model.SubmissionFile;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class JavaSourceNormalizerTest {
    private static final String SOLUTION = """
            package task;

            public class Solution {
                // Sums the values.
                public static long sum(int[] values) {
                    long total = 0; /* running total */
                    for (int value : values) total += value;
                    return total;
                }
            }
            """;

    @Test
    void ignoresCommentsIndentationAndBlankLines() {
        var reformatted = """
                package task;
                /** Javadoc. */
                public class Solution{
                  public static long sum(int[]values){long total=0;
                    for(int value:values)total+=value;   // trailing comment
                    return total;}
                }""";
        assertEquals(JavaSourceNormalizer.normalize(SOLUTION), JavaSourceNormalizer.normalize(reformatted));
        assertEquals("package task;public class Solution{public static long sum(int[]values){long total=0;"
                + "for(int value:values)total+=value;return total;}}", JavaSourceNormalizer.normalize(SOLUTION));
    }

    @Test
    void keepsStringContentsThatLookLikeComments() {
        String withUrl = "String a = \"http://example.com /* not a comment */\";";
        assertEquals("String a=\"http://example.com /* not a comment */\";", JavaSourceNormalizer.normalize(withUrl));
        assertNotEquals(JavaSourceNormalizer.normalize("String a = \"x  y\";"),
                JavaSourceNormalizer.normalize("String a = \"x y\";"));
        assertEquals("String a=\"quote \\\" // still string\";",
                JavaSourceNormalizer.normalize("String a = \"quote \\\" // still string\"; // gone"));
    }

    @Test
    void keepsCharLiteralsIntact() {
        assertEquals("char a='\"';char b='/';char c='\\'';int d=a/b;",
                JavaSourceNormalizer.normalize("char a = '\"'; char b = '/'; char c = '\\''; int d = a / b;"));
        assertNotEquals(JavaSourceNormalizer.normalize("char a = ' ';"), JavaSourceNormalizer.normalize("char a = '\t';"));
    }

    @Test
    void keepsTextBlocksVerbatim() {
        String block = "String s = \"\"\"\n    a  // b\n      /* c */ \"quoted\"\n    \"\"\";  // end\n";
        assertEquals("String s=\"\"\"\n    a  // b\n      /* c */ \"quoted\"\n    \"\"\";",
                JavaSourceNormalizer.normalize(block));
        assertNotEquals(JavaSourceNormalizer.normalize("String s = \"\"\"\n  a\n  \"\"\";"),
                JavaSourceNormalizer.normalize("String s = \"\"\"\n    a\n  \"\"\";"));
    }

    @Test
    void neverJoinsTokensThatWhitespaceOrCommentsSeparate() {
        assertNotEquals(JavaSourceNormalizer.normalize("int x = a - -b;"), JavaSourceNormalizer.normalize("int x = a--b;"));
        assertNotEquals(JavaSourceNormalizer.normalize("int x = a + +b;"), JavaSourceNormalizer.normalize("int x = a++b;"));
        assertEquals("return x;", JavaSourceNormalizer.normalize("return/* gap */x;"));
        assertEquals("int x=a/ /b;", JavaSourceNormalizer.normalize("int x = a / /b;"));
        assertNotEquals(JavaSourceNormalizer.normalize("long ab;"), JavaSourceNormalizer.normalize("long a b;"));
    }

    @Test
    void leavesSourcesWithUnicodeEscapesUntouched() {
        // In Java, a Unicode-escaped newline ends a line comment, so stripping it would change the program.
        String hidden = "class A { // \\u000a int x = 1;\n}";
        assertEquals(hidden, JavaSourceNormalizer.normalize(hidden));
        assertNotEquals(JavaSourceNormalizer.programHash(List.of(new SubmissionFile("A.java", hidden))),
                JavaSourceNormalizer.programHash(List.of(new SubmissionFile("A.java", "class A { // x\n}"))));
    }

    @Test
    void groupsRankingEntrantsAndReferencesThatDifferOnlyInFormatting() {
        var original = List.of(new SubmissionFile("task/Solution.java", SOLUTION));
        var whitespaceCopy = List.of(new SubmissionFile("task/Solution.java", SOLUTION.replace("\n", "\r\n  ")));
        var commented = List.of(new SubmissionFile("task/Solution.java", "// mine\n" + SOLUTION));
        var different = List.of(new SubmissionFile("task/Solution.java", SOLUTION.replace("long total", "int total")));
        var ranking = new SpeedRankingRequest("id", null, List.of(
                new SpeedRankingRequest.Entrant(4, original),
                new SpeedRankingRequest.Entrant(7, whitespaceCopy),
                new SpeedRankingRequest.Entrant(9, different),
                new SpeedRankingRequest.Entrant(11, commented)),
                Map.of("FAST", whitespaceCopy, "SLOW", different));

        var groups = List.copyOf(IsolatedJavaExecutor.rankingGroups(ranking).values());

        assertEquals(List.of(List.of(4L, 7L, 11L, -1L), List.of(9L, -2L)),
                groups.stream().map(IsolatedJavaExecutor.RankingGroup::ids).toList());
        assertEquals(original, groups.getFirst().files());
    }

    @Test
    void hashesWholeProgramsWithPathsAndNonJavaFilesExactly() {
        var original = List.of(new SubmissionFile("task/Solution.java", SOLUTION),
                new SubmissionFile("task/Helper.java", "class Helper {}"));
        var reformatted = List.of(new SubmissionFile("task/Helper.java", "class Helper{ }\n// done"),
                new SubmissionFile("task/Solution.java", SOLUTION.replace("    ", "\t")));
        assertEquals(JavaSourceNormalizer.programHash(original), JavaSourceNormalizer.programHash(reformatted));
        assertNotEquals(JavaSourceNormalizer.programHash(original), JavaSourceNormalizer.programHash(List.of(
                new SubmissionFile("task/Other.java", SOLUTION), new SubmissionFile("task/Helper.java", "class Helper {}"))));
        assertNotEquals(JavaSourceNormalizer.programHash(List.of(new SubmissionFile("data.txt", "a b"))),
                JavaSourceNormalizer.programHash(List.of(new SubmissionFile("data.txt", "a  b"))));
        assertNotEquals(JavaSourceNormalizer.programHash(original), JavaSourceNormalizer.programHash(List.of(
                new SubmissionFile("task/Solution.java", SOLUTION.replace("total += value", "total -= value")),
                new SubmissionFile("task/Helper.java", "class Helper {}"))));
    }
}
