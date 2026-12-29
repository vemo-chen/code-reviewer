package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.vemo.codereview.review.service.DiffHunkParser;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class DiffHunkParserTest {

    private final DiffHunkParser parser = new DiffHunkParser();

    @Test
    void shouldParseChangedLinesInNewFile() {
        String diff = "@@ -10,3 +10,4 @@\n"
            + " keep\n"
            + "-old\n"
            + "+new\n"
            + "+another\n";

        assertEquals(Arrays.asList(11, 12), parser.parseChangedNewLines(diff));
        assertTrue(parser.isMalformed(diff));
        assertFalse(parser.parseHunks(diff).get(0).isComplete());
    }

    @Test
    void shouldTrackBothSidesWithoutTreatingSourceOperatorsAsHeaders() {
        String first = "@@ -8,3 +8,4 @@ void update()\r\n"
            + " keep\r\n---i;\r\n+++i;\r\n+\r\n after\r\n";
        String second = "@@ -20 +21 @@\n-old\n\\ No newline at end of file\n"
            + "+new\n\\ No newline at end of file";
        String diff = "diff --git a/F.java b/F.java\n--- a/F.java\n+++ b/F.java\n" + first + second;
        List<DiffHunkParser.Hunk> hunks = parser.parseHunks(diff);
        assertFalse(parser.isMalformed(diff));
        assertEquals(2, hunks.size());
        assertEquals(first, hunks.get(0).getDiff());
        assertEquals(second, hunks.get(1).getDiff());
        assertEquals(8, hunks.get(0).getOldStart());
        assertEquals(3, hunks.get(0).getOldCount());
        assertEquals(21, hunks.get(1).getNewStart());
        assertEquals(1, hunks.get(1).getNewCount());
        List<DiffHunkParser.Line> lines = hunks.get(0).getLines();
        assertEquals(DiffHunkParser.Kind.DELETED, lines.get(1).getKind());
        assertEquals("--i;", lines.get(1).getContent());
        assertEquals(9, lines.get(1).getOldLine());
        assertNull(lines.get(1).getNewLine());
        assertEquals(DiffHunkParser.Kind.ADDED, lines.get(2).getKind());
        assertEquals("++i;", lines.get(2).getContent());
        assertNull(lines.get(2).getOldLine());
        assertEquals(9, lines.get(2).getNewLine());
        assertEquals("", lines.get(3).getContent());
        assertEquals(DiffHunkParser.Kind.CONTEXT, lines.get(4).getKind());
        assertEquals(10, lines.get(4).getOldLine());
        assertEquals(11, lines.get(4).getNewLine());
        assertEquals(2, hunks.get(1).getLines().size());
        assertEquals(Arrays.asList(9, 10, 21), parser.parseChangedNewLines(diff));
    }

    @Test
    void shouldUseSurvivingLinesNearDeletionsOnlyForContext() {
        String diff = "@@ -1 +0,0 @@\n-first\n@@ -12,3 +11,2 @@\n before\n-old\n after\n"
            + "@@ -45,2 +43 @@\n keep\n-tail\n@@ -99 +95,0 @@\n-last";
        assertFalse(parser.isMalformed(diff));
        List<DiffHunkParser.Hunk> hunks = parser.parseHunks(diff);
        assertTrue(parser.parseChangedNewLines(diff).isEmpty());
        assertEquals(Arrays.asList(1), hunks.get(0).getContextLines());
        assertEquals(Arrays.asList(12), hunks.get(1).getContextLines());
        assertEquals(Arrays.asList(43), hunks.get(2).getContextLines());
        assertEquals(Arrays.asList(95), hunks.get(3).getContextLines());
    }

    @Test
    void shouldKeepSeparateDeletionAndReplacementSitesInOneHunk() {
        String diff = "@@ -4,4 +4,3 @@\n-delete\n keep\n-replace\n+new\n end\n";
        assertEquals(Arrays.asList(4, 5), parser.parseHunks(diff).get(0).getContextLines());
        assertEquals(Arrays.asList(5), parser.parseChangedNewLines(diff));
    }

    @Test
    void shouldKeepOneCommitPreambleButRejectMixedRevisions() {
        String diff = "# commit first\n@@ -0,0 +1 @@\n+first\n";
        assertFalse(parser.isMalformed(diff));
        assertEquals(Arrays.asList(1), parser.parseChangedNewLines(diff));
        String mixed = diff + "# commit second\n@@ -10 +11 @@\n-old\n+second\n";
        assertTrue(parser.isMalformed(mixed));
        assertTrue(parser.parseHunks(mixed).isEmpty());
    }

    @Test
    void shouldAllowDistantHunksAndZeroWidthGaps() {
        String diff = "@@ -0,0 +1,2 @@\n+first\n+second\n@@ -1,2 +2,0 @@\n-old\n-last\n"
            + "@@ -100,2 +100 @@\n-old\n keep\n@@ -501 +500 @@\n-finish\n+done\n";
        assertFalse(parser.isMalformed(diff));
        List<DiffHunkParser.Hunk> hunks = parser.parseHunks(diff);
        assertEquals(Arrays.asList(1, 2, 500), parser.parseChangedNewLines(diff));
        assertEquals(Arrays.asList(2), hunks.get(1).getContextLines());
        assertEquals(Arrays.asList(100), hunks.get(2).getContextLines());
        assertEquals(100, hunks.get(2).getLines().get(0).getOldLine());
        assertNull(hunks.get(2).getLines().get(0).getNewLine());
    }

    @Test
    void shouldRejectOverlappingOrReversedHunksOnEitherSide() {
        String first = "@@ -4,2 +4,2 @@\n keep\n-old\n+new\n";
        for (String header : Arrays.asList("@@ -5 +7 @@", "@@ -7 +5 @@", "@@ -1 +2 @@")) {
            String diff = first + header + "\n-x\n+y";
            assertTrue(parser.isMalformed(diff));
            assertTrue(parser.parseHunks(diff).isEmpty());
        }
        assertTrue(parser.isMalformed(first + "@@ -6 +4,0 @@\n-deleted\n"));
        assertTrue(parser.isMalformed(first + "@@ -4,0 +6 @@\n+added\n"));
    }

    @Test
    void shouldRejectInvalidHeadersOverflowAndDamagedHunks() {
        for (String diff : Arrays.asList(null, "", "+missing header", "@@ malformed\n+oops",
            "@@ -0 +1 @@\n-old\n+new", "@@ -0,0 +1 @@\n+one\n+extra\n",
            "@@ -0,0 +2147483648 @@\n+one", "@@ -0,0 +2147483647,2 @@\n+one\n+two",
            "@@ -1 +1 @@\n same", "@@ -1 +1 @@\n-old\n bad\n+new",
            "@@ -1 +1 @@\n-old\nunmarked\n+new", "@@ -1 +1 @@\n-old\n+new\n@@ truncated",
            "@@ -1 +1 @@\n\\ No newline at end of file\n-old\n+new")) {
            assertTrue(parser.isMalformed(diff), diff);
        }
    }
}
