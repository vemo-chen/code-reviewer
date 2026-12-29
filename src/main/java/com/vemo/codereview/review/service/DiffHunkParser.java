package com.vemo.codereview.review.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class DiffHunkParser {

    private static final Pattern HUNK_START = Pattern.compile("^@@", Pattern.MULTILINE | Pattern.UNIX_LINES);
    private static final Pattern HUNK_HEADER = Pattern.compile(
        "^@@\\s+-(\\d+)(?:,(\\d+))?\\s+\\+(\\d+)(?:,(\\d+))?\\s+@@.*$", Pattern.DOTALL);

    public enum Kind {
        ADDED, DELETED, CONTEXT
    }

    @Getter
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class Line {
        private final Kind kind;
        private final Integer oldLine;
        private final Integer newLine;
        private final String content;
    }

    @Getter
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class Hunk {
        private final int oldStart;
        private final int oldCount;
        private final int newStart;
        private final int newCount;
        private final String diff;
        private final List<Line> lines;
        private final boolean complete;

        private boolean follows(Hunk previous) {
            return lineBefore(oldStart, oldCount) >= lineBefore(previous.oldStart, previous.oldCount) + previous.oldCount
                && lineBefore(newStart, newCount) >= lineBefore(previous.newStart, previous.newCount) + previous.newCount;
        }

        // A zero-width range names the line *before* the gap, including line zero at the file start.
        private static int lineBefore(int start, int count) {
            return count == 0 ? start : start - 1;
        }

        // A deletion without a replacement has no new-side comment location.
        // Use a surviving neighbor only to fetch context around the gap.
        public List<Integer> getContextLines() {
            Set<Integer> anchors = new LinkedHashSet<Integer>();
            int previous = Math.max(1, newStart);
            boolean deletion = false;
            for (Line line : lines) {
                if (line.kind == Kind.DELETED) {
                    deletion = true;
                    continue;
                }
                if (deletion || line.kind == Kind.ADDED) {
                    anchors.add(line.newLine);
                }
                previous = line.newLine;
                deletion = false;
            }
            if (deletion) {
                anchors.add(previous);
            }
            return new ArrayList<Integer>(anchors);
        }
    }

    public List<Integer> parseChangedNewLines(String diff) {
        List<Integer> changedLines = new ArrayList<Integer>();
        for (Hunk hunk : parseHunks(diff)) {
            for (Line line : hunk.getLines()) {
                if (line.getKind() == Kind.ADDED) {
                    changedLines.add(line.getNewLine());
                }
            }
        }
        return changedLines;
    }

    public boolean isMalformed(String diff) {
        List<Hunk> hunks = parseHunks(diff);
        return hunks.isEmpty() || hunks.stream().anyMatch(hunk -> !hunk.isComplete());
    }

    // Slice the source rather than reassembling it so mixed line endings and EOF markers survive batching.
    public List<Hunk> parseHunks(String diff) {
        if (!StringUtils.hasText(diff)) {
            return Collections.emptyList();
        }
        Matcher headers = HUNK_START.matcher(diff);
        if (!headers.find()) {
            return Collections.emptyList();
        }
        List<Hunk> hunks = new ArrayList<Hunk>();
        int start = headers.start();
        while (start < diff.length()) {
            int end = headers.find() ? headers.start() : diff.length();
            Hunk hunk = parseHunk(diff.substring(start, end));
            if (hunk == null || (!hunks.isEmpty() && !hunk.follows(hunks.get(hunks.size() - 1)))) {
                return Collections.emptyList();
            }
            hunks.add(hunk);
            start = end;
        }
        return hunks;
    }

    private Hunk parseHunk(String diff) {
        String[] rows = diff.split("\\r?\\n");
        Matcher header = HUNK_HEADER.matcher(rows[0]);
        if (!header.matches()) {
            return null;
        }
        int oldStart, oldCount, newStart, newCount;
        try {
            oldStart = Integer.parseInt(header.group(1));
            oldCount = header.group(2) == null ? 1 : Integer.parseInt(header.group(2));
            newStart = Integer.parseInt(header.group(3));
            newCount = header.group(4) == null ? 1 : Integer.parseInt(header.group(4));
        } catch (NumberFormatException ex) {
            return null;
        }
        if (!validRange(oldStart, oldCount) || !validRange(newStart, newCount)) {
            return null;
        }

        List<Line> lines = new ArrayList<Line>();
        long oldLine = oldStart;
        long newLine = newStart;
        boolean hasChange = false;
        boolean allowEofMarker = false;
        for (int i = 1; i < rows.length; i++) {
            String row = rows[i];
            if (allowEofMarker && "\\ No newline at end of file".equals(row)) {
                allowEofMarker = false;
                continue;
            }
            if (row.isEmpty()) {
                return null;
            }
            char prefix = row.charAt(0);
            if (prefix != '+' && prefix != '-' && prefix != ' ') {
                return null;
            }
            if ((prefix != '+' && (oldLine == 0 || oldLine > Integer.MAX_VALUE))
                || (prefix != '-' && (newLine == 0 || newLine > Integer.MAX_VALUE))) {
                return null;
            }
            Kind kind = prefix == '+' ? Kind.ADDED : prefix == '-' ? Kind.DELETED : Kind.CONTEXT;
            Integer oldNumber = kind == Kind.ADDED ? null : (int) oldLine++;
            Integer newNumber = kind == Kind.DELETED ? null : (int) newLine++;
            lines.add(new Line(kind, oldNumber, newNumber, row.substring(1)));
            hasChange |= kind != Kind.CONTEXT;
            allowEofMarker = true;
        }
        boolean complete = hasChange && oldLine - oldStart == oldCount && newLine - newStart == newCount;
        return new Hunk(oldStart, oldCount, newStart, newCount, diff, Collections.unmodifiableList(lines), complete);
    }

    private boolean validRange(int start, int count) {
        return count == 0 || (start > 0 && (long) start + count - 1 <= Integer.MAX_VALUE);
    }
}
