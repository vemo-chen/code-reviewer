package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import com.vemo.codereview.review.model.ReviewSummary;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReviewOutcomeEvidenceTest {
    private static final String BASE = "1111111111111111111111111111111111111111";
    private static final String HEAD = "2222222222222222222222222222222222222222";
    private final Map<String, String> old = new HashMap<>();
    private final Map<String, String> current = new HashMap<>();
    private final List<String> trace = new ArrayList<>();
    private final List<PromptFilePayload> files = new ArrayList<>();
    private final ObjectMapper mapper = new ObjectMapper();
    private final ObjectNode result = mapper.createObjectNode();
    private final ObjectNode row = result.putArray("verdicts").addObject().put("id", 1)
        .put("reason", "private reason").put("decision", "REFUTE").put("counterCode", "SAME");
    private final ReviewCommentDraft claim = new ReviewCommentDraft();
    private final ReviewBaselineEvidence baseline = new ReviewBaselineEvidence();
    private final ReviewVerifier verifier = new ReviewVerifier(mapper);
    private final ReviewPromptPayload original = new ReviewPromptPayload();
    private final ReviewSummary summary = new ReviewSummary();
    private ReviewRepositoryQueries repository;

    private void file(String path, String before, String after, String patch) {
        PromptFilePayload file = new PromptFilePayload();
        file.setFilePath(path);
        file.setChangeType(before == null ? "ADDED" : "MODIFIED");
        file.setOldRef(BASE);
        file.setDiffChunks(Collections.singletonList(patch));
        files.add(file);
        if (before != null) old.put(path, before);
        current.put(path, after);
    }

    private void collect(String path, int line) {
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef(HEAD);
        context.setTargetRef(BASE);
        context.setSupportedFileExtensions("java");
        ReviewRepositoryQueries.Source source = new ReviewRepositoryQueries.Source() {
            public List<String> paths(String ref) {
                return new ArrayList<>((HEAD.equals(ref) ? current : old).keySet());
            }
            public String read(String name, String ref) {
                return (HEAD.equals(ref) ? current : old).get(name);
            }
        };
        repository = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 204800, 12);
        claim.setFilePath(path);
        claim.setLine(line);
        claim.setMessage("outer effect changes after delegation");
        claim.setEvidenceType("DIFF_ONLY");
        original.setFiles(files);
        summary.setComments(Collections.singletonList(claim));
        baseline.collect(repository, files, summary.getComments());
    }

    private void paired() {
        String source = "class Entry {\n int apply() {\n  return 1;\n }\n}";
        file("Entry.java", source, source.replace("1;", "2;"), "@@ -3 +3 @@\n-  return 1;\n+  return 2;");
        collect("Entry.java", 3);
    }

    @Test
    void requiresSameEntryVisibleExecutableRowsAndFinalConsequence() {
        paired();
        ObjectNode delta = row.putObject("delta").put("kind", "SAME").put("baseLine", 3).put("input", "same request")
            .put("before", "same error").put("after", "loop exits").put("entry", "apply").put("headLine", 3);
        baseline.check(result, trace);
        assertEquals("UNCERTAIN", row.path("decision").asText());
        assertTrue(trace.contains("OUTCOME_DETAIL C1 DIFFERENT_EFFECT"));
        delta.put("after", "same error").put("headLine", 2);
        row.put("decision", "REFUTE");
        baseline.check(result, trace);
        assertTrue(trace.contains("OUTCOME_DETAIL C1 UNSEEN_HEAD"));
        delta.put("headLine", 3).put("entry", "different");
        row.put("decision", "REFUTE");
        baseline.check(result, trace);
        assertTrue(trace.contains("OUTCOME_DETAIL C1 ENTRY_MISMATCH"));
        delta.put("entry", "apply");
        row.put("decision", "REFUTE");
        baseline.check(result, trace);
        assertEquals("REFUTE", row.path("decision").asText());
        assertFalse(trace.toString().contains("private"));
    }

    @Test
    void independentAppealNeedsAnExactQuoteAndCannotLoop() {
        paired();
        row.put("counterCode", "OTHER").putNull("gap");
        baseline.check(result, trace);
        ReviewVerifier.FollowUp check = verifier.followUp(original, summary, result, repository, trace, baseline);
        assertNotNull(check);
        assertFalse(check.prompt().getUserPrompt().contains("private reason"));
        assertTrue(baseline.instructions(check.ids()).contains("Citable B lines [3]"));
        ObjectNode second = result.deepCopy();
        ObjectNode answer = (ObjectNode) second.at("/verdicts/0");
        answer.put("line", 3).put("quote", "return 2;").put("decision", "CONFIRM").put("counterCode", "NEW")
            .put("countercheck", "独立核实原入口的返回分支").put("reason", "同一公共方法现在返回了错误值");
        answer.putObject("delta").put("kind", "REGRESSION").put("baseLine", 3)
            .put("input", "default").put("before", "one").put("after", "two");
        baseline.check(second, trace, true);
        assertEquals("UNCERTAIN", verifier.resolve(check, second, trace).at("/verdicts/0/decision").asText());
        answer.put("quote", "return 1;");
        assertEquals("CONFIRM", verifier.resolve(check, second, trace).at("/verdicts/0/decision").asText());
        answer.put("decision", "REFUTE").put("counterCode", "SAME").remove("delta");
        baseline.check(second, trace, true);
        assertTrue(baseline.blocked(1));
    }

    @Test
    void newEntryUsesCurrentCallerAndCannotAssertAPreExistingFailure() {
        String body = "class Loop {\n public void run() {\n  step();\n }\n private void step() {\n  consume();\n }\n}";
        file("Loop.java", null, body, "@@ -0,0 +1,8 @@\n+" + body.replace("\n", "\n+"));
        collect("Loop.java", 6);
        baseline.check(result, trace);
        assertTrue(trace.contains("OUTCOME_DETAIL C1 NO_ENTRY_PAIR"));
        ReviewVerifier.FollowUp check = verifier.followUp(original, summary, result, repository, trace, baseline);
        assertNotNull(check);
        assertTrue(check.prompt().getUserPrompt().contains("H3|step();"));
        assertTrue(check.prompt().getUserPrompt().contains("HEAD_PATH"));
        assertFalse(baseline.appeal(1, claim).supports(row.put("line", 3).put("quote", "step();")));
        assertTrue(baseline.appeal(1, claim).supports(row.put("decision", "CONFIRM").put("counterCode", "NEW")));
    }

    @Test
    void matchesAChangedStaticCallerPastTheClassScanLimitAndKeepsTheCalleeAnchor() {
        StringBuilder prefix = new StringBuilder("package lib;\nclass Entry {\n");
        for (int i = 0; i < 140; i++) prefix.append(" void filler").append(i).append("() {}\n");
        String before = prefix + " public void run() {\n  save();\n }\n void save() { persist(); }\n}";
        String after = before.replace("  save();", "  Client.flush();");
        file("lib/Entry.java", before, after, "@@ -144 +144 @@\n-  save();\n+  Client.flush();");
        String next = "package lib;\nclass Client {\n static void flush() {\n  finish();\n }\n}";
        file("lib/Client.java", "package lib;\nclass Client {\n}", next,
            "@@ -2,0 +3,3 @@\n+ static void flush() {\n+  finish();\n+ }");
        collect("lib/Client.java", 4);
        String packet = baseline.instructions();
        assertTrue(packet.contains("changed caller"), packet);
        assertTrue(packet.contains("B146|void save() { persist(); }"), packet);
        assertTrue(packet.contains("S4|finish();"));
        assertEquals("lib/Client.java", claim.getFilePath());
        assertEquals(4, claim.getLine());
    }

    @Test
    void differentOwnerWithSameSimpleNameIsNotAnEntry() {
        String before = "package other;\nclass Entry {\n public void run(){\n  save();\n }\n}";
        file("other/Entry.java", before, before.replace("save();", "Client.flush();"),
            "@@ -4 +4 @@\n-  save();\n+  Client.flush();");
        file("lib/Client.java", "package lib;\nclass Client {\n}",
            "package lib;\nclass Client {\n static void flush() { finish(); }\n}",
            "@@ -2,0 +3 @@\n+ static void flush() { finish(); }");
        collect("lib/Client.java", 3);
        assertEquals(0, baseline.size());
    }

    @Test
    void genericOmissionRunsAlongsideFocusedChecks() {
        ReviewPromptPayload prompt = new ReviewOmissionPass().prepare(original);
        assertTrue(prompt.getUserPrompt().contains("Compare related methods"));
    }
}
