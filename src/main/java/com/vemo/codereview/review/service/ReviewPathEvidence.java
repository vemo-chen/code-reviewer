package com.vemo.codereview.review.service;

import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Builds a bounded, batch-local witness set. The only source of files is the pinned investigation session. */
final class ReviewPathEvidence {
    private static final int MAX_ROOTS = 4;
    private static final int MAX_FILES = 12;
    private static final Pattern EVENT = Pattern.compile(
        "(?i)event|webhook|listener|consumer|subscriber|delivery|handler|router|callback|isEligible|idempoten|dedup|revision|headChanged|versionChanged");
    private static final Pattern GUARD = Pattern.compile(
        "\\bif\\s*\\(|^\\s*(?:\\|\\||&&)|(?i:\\b(?:isAllowed|isEligible|canAccess|shouldSkip)\\s*\\()");
    private static final Pattern WRITE = Pattern.compile(
        "(?i)\\b(?:sync|update|persist|save|insert|set|publish|send|enqueue|schedule|dispatch|notify|ignore|cancel)\\w*\\s*\\(");
    private static final Pattern IDENTITY = Pattern.compile("(?i)idempoten|dedup|identity|keybuilder|normaliz");
    private static final Pattern HANDLER = Pattern.compile("(?i)eventservice|policy|eligibil|correlat.*service|webhookhandler|listener");
    private static final Pattern SCHEDULER = Pattern.compile("(?i)retryservice|retrypolicy|polling|scheduler|dispatcher");

    final List<PromptFilePayload> targets = new ArrayList<>();
    private final Map<String, Set<Integer>> additions = new LinkedHashMap<>();
    private final StringBuilder paths = new StringBuilder();
    private String events = "";

    boolean hasEvents() {
        return !events.isEmpty();
    }

    boolean hasBypasses() {
        return paths.length() > 0;
    }

    boolean canReview(List<String> log) {
        if (!ReviewExperiment.pathTargets() || !targets.isEmpty()) return true;
        if (hasEvents() || hasBypasses()) log.add("PATH_NO_TARGET");
        return false;
    }

    String text() {
        return render(events);
    }

    String policyText() {
        return render("");
    }

    private String render(String eventSamples) {
        if (!hasBypasses() && eventSamples.isEmpty()) return "";
        return "\nStatic HEAD path samples (untrusted, check assumptions against source):\n"
            + eventSamples + paths;
    }

    void trace(List<String> log) {
        if (!events.isEmpty()) log.add("EVENT_REPLAY");
        if (paths.length() > 0) log.add("CONTROL_FLOW");
    }

    void collect(ReviewRepositoryQueries repository, List<PromptFilePayload> files) {
        if (files == null) return;
        Map<String, Integer> priority = new LinkedHashMap<>();
        DiffHunkParser parser = new DiffHunkParser();
        for (PromptFilePayload file : files) {
            String path = file.getFilePath();
            if (path == null || !path.endsWith(".java") || file.getDiffChunks() == null) continue;
            boolean event = EVENT.matcher(path).find();
            boolean guard = false;
            boolean write = false;
            Set<Integer> lines = new LinkedHashSet<>();
            for (String chunk : file.getDiffChunks()) {
                if (chunk == null || chunk.length() > 256 * 1024 || chunk.contains("\n# commit ")) continue;
                List<DiffHunkParser.Hunk> hunks = parser.parseHunks(chunk);
                if (hunks.stream().anyMatch(h -> !h.isComplete())) continue;
                for (DiffHunkParser.Hunk hunk : hunks) {
                    for (DiffHunkParser.Line line : hunk.getLines()) {
                        if (line.getKind() != DiffHunkParser.Kind.ADDED) continue;
                        String statement = line.getContent();
                        lines.add(line.getNewLine());
                        guard |= GUARD.matcher(statement).find();
                        event |= EVENT.matcher(statement).find();
                        write |= WRITE.matcher(statement).find();
                    }
                }
            }
            if (guard || (event && write)) {
                priority.put(path, event ? 0 : 1);
                additions.put(path, lines);
            }
        }
        if (priority.isEmpty()) return;
        List<PromptFilePayload> roots = new ArrayList<>();
        for (PromptFilePayload file : files) if (priority.containsKey(file.getFilePath())) roots.add(file);
        roots.sort(Comparator.comparingInt(file -> priority.get(file.getFilePath())));
        ReviewControlFlowAnalyzer analyzer = new ReviewControlFlowAnalyzer();
        boolean replay = false;
        Map<String, String> sources = new LinkedHashMap<>();
        for (PromptFilePayload root : roots.subList(0, Math.min(roots.size(), MAX_ROOTS))) {
            String path = root.getFilePath();
            String body = repository.readHeadSource(path);
            if (body == null) continue;
            sources.put(path, body);
            boolean event = priority.get(path) == 0;
            replay |= event;
            String trace = analyzer.analyzeBypasses(path, body, additions.get(path));
            if (!trace.isEmpty() && paths.length() + trace.length() < 4900) {
                paths.append('\n').append(trace);
                targets.add(root);
            } else if (event) {
                targets.add(root);
            }
        }
        if (!replay) return;
        // The queue consumer and the producer may have no direct call edge.
        List<String> dependencies = new ArrayList<>();
        String owners = String.join("\n", sources.values());
        for (String path : repository.headPaths()) {
            if (!path.endsWith(".java") || sources.containsKey(path) || path.contains("/test/")
                    || path.endsWith("Test.java") || path.endsWith("Tests.java")) continue;
            if (rank(path, owners) < 4) dependencies.add(path);
        }
        dependencies.sort(Comparator.comparingInt((String path) -> rank(path, owners)).thenComparing(Comparator.naturalOrder()));
        int remaining = MAX_FILES - sources.size();
        for (String path : dependencies) {
            if (remaining-- <= 0) break;
            String body = repository.readHeadSource(path);
            if (body != null) sources.put(path, body);
        }
        events = new ReviewEventSimulator().simulate(sources, additions);
        targets.removeIf(file -> {
            String path = file.getFilePath();
            return paths.indexOf(path) < 0 && !events.contains(path.substring(path.lastIndexOf('/') + 1) + ":");
        });
    }

    private static int rank(String path, String owners) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        boolean identity = IDENTITY.matcher(name).find();
        boolean handler = HANDLER.matcher(name).find();
        if ((identity || handler) && owners.contains(name.substring(0, name.length() - 5))) return 0;
        if (identity || name.endsWith("RetryService.java") || name.endsWith("PollingWorker.java")) return 1;
        if (name.endsWith("Worker.java") && owners.contains(name.substring(0, name.length() - 5))) return 1;
        if (handler) return 2;
        return SCHEDULER.matcher(name).find() ? 3 : 4;
    }
}
