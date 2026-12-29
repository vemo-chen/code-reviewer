package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReviewBaselineEvidenceTest {
    private static final String BASE = "1111111111111111111111111111111111111111";
    private static final String HEAD = "2222222222222222222222222222222222222222";
    private static final String PATCH = "@@ -5,2 +5,2 @@\n-  return key == null ? 0 : key.length();\n+  return key.length();\n  }";
    private final ReviewExecutionContext context = new ReviewExecutionContext();
    private final List<String> reads = new ArrayList<>();
    private final PromptFilePayload file = new PromptFilePayload();
    private final ReviewCommentDraft claim = new ReviewCommentDraft();
    private final ObjectMapper mapper = new ObjectMapper();
    private String previous = "package app;\nclass Data {\n int len(int key) {return 666;}\n int len(String key) {\n"
        + "  return key == null ? 0 : key.length();\n }\n}";
    private String current = previous.replace("key == null ? 0 : ", "");

    @BeforeEach
    void setup() {
        file.setFilePath("src/Data.java");
        file.setOldPath("old/Data.java");
        file.setOldRef(BASE);
        file.setDiffChunks(Collections.singletonList(PATCH));
        context.setSourceRef(HEAD);
        context.setTargetRef(BASE);
        context.setSupportedFileExtensions("java");
        claim.setFilePath(file.getFilePath());
        claim.setLine(5);
        claim.setEvidenceType("DIFF_ONLY");
    }

    private ReviewBaselineEvidence collect(int limit) {
        ReviewRepositoryQueries.Source source = new ReviewRepositoryQueries.Source() {
            public List<String> paths(String ref) {
                return Collections.singletonList(HEAD.equals(ref) ? file.getFilePath() : file.getOldPath());
            }
            public String read(String path, String ref) {
                reads.add(path);
                return HEAD.equals(ref) ? current : previous;
            }
        };
        ReviewRepositoryQueries repository = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 8192, limit);
        repository.reserveForVerification();
        ReviewBaselineEvidence evidence = new ReviewBaselineEvidence();
        evidence.collect(repository, Collections.singletonList(file), Arrays.asList(claim, claim));
        return evidence;
    }

    @Test
    void admitsTheDeclarationItselfOnlyForAnObservedStaticReturnContractChange() {
        for (String replacement : Arrays.asList("Collection<T>", "List<String>", "List<T>")) {
            String header = " public static <T> List<T> items() {";
            String next = header.replace("List<T>", replacement);
            previous = "class Data {\n" + header + "\n  return null;\n }\n}";
            current = previous.replace(header, next);
            claim.setLine(2);
            file.setDiffChunks(Collections.singletonList("@@ -2 +2 @@\n-" + header + "\n+" + next));
            ReviewBaselineEvidence baseline = collect(8);
            assertTrue(baseline.instructions().contains("B2|public static"));
            ObjectNode answer = mapper.createObjectNode();
            ObjectNode row = answer.putArray("verdicts").addObject().put("id", 1).put("decision", "CONFIRM");
            row.putObject("delta").put("kind", "REGRESSION").put("baseLine", 2)
                .put("input", "existing binary").put("before", "linked").put("after", "link error");
            baseline.check(answer, new ArrayList<>());
            assertEquals(replacement.startsWith("Collection") ? "CONFIRM" : "UNCERTAIN", row.get("decision").asText());
        }
    }

    @Test
    void bindsBothSnapshotsToTheSameOverloadAndOnlyOncePerFile() {
        ReviewBaselineEvidence evidence = collect(8);
        assertEquals(2, evidence.size());
        assertEquals(Arrays.asList(file.getFilePath(), file.getOldPath()), reads);
        String prompt = evidence.instructions();
        assertTrue(prompt.contains("B5|return key == null ? 0 : key.length();"), prompt);
        assertTrue(prompt.contains("H5|return key.length();"), prompt);
        assertEquals(prompt.indexOf("B5|"), prompt.lastIndexOf("B5|"));
        assertFalse(prompt.contains("666"));
        assertTrue(prompt.length() <= 5000);
    }

    @Test
    void doesNotInferContinuityWhenScopeOrSignatureDiffers() {
        String valid = previous;
        for (String other : Arrays.asList("not a class", valid.replace("String key", "Object key"),
                valid.replace("package app", "package other"), valid.replace("0 :", "1 :"),
                valid.replace("int key", "String key"), valid.replace("class Data", "class Other"))) {
            previous = other;
            assertEquals(0, collect(8).size(), other);
        }
        previous = valid;
        assertEquals(0, collect(1).size());
        file.setOldRef(HEAD);
        assertEquals(0, collect(8).size());
        file.setOldRef(BASE);
        context.setTargetType("merge_request");
        assertEquals(0, collect(8).size());
    }

    @Test
    void clipsToDeclarationAndRemovesCommentsAndLiteralValues() {
        previous = previous.replace("int len(String key) {",
            "int len(String key) { client.setPassword(\"dummy\"); /* private text */");
        String text = collect(8).instructions();
        assertTrue(text.contains("client.setPassword"), text);
        assertFalse(text.contains("dummy") || text.contains("private text"));
        file.setOldPath(null);
        file.setChangeType("RENAMED");
        assertTrue(collect(8).instructions().isEmpty());
    }

    @Test
    void centersLongReplacementsOnCorrespondingLinesAndSkipsAmbiguousBlocks() {
        StringBuilder old = new StringBuilder("class Data {\n void count(int v) {\n");
        StringBuilder now = new StringBuilder(old);
        StringBuilder patch = new StringBuilder("@@ -3,28 +3,28 @@\n");
        for (int i = 0; i < 28; i++) {
            String line = "  v += " + i + ";\n";
            old.append(line);
            patch.append('-').append(line);
        }
        for (int i = 0; i < 28; i++) {
            String line = "  v -= " + i + ";\n";
            now.append(line);
            patch.append('+').append(line);
        }
        previous = old + "}\n}";
        current = now + "}\n}";
        file.setDiffChunks(Collections.singletonList(patch.toString()));
        claim.setLine(28);
        String text = collect(8).instructions();
        assertTrue(text.contains("B28|v += 25;"), text);
        assertFalse(text.contains("B3|"));
        file.setDiffChunks(Collections.singletonList(patch.toString().replace("-3,28", "-3,27").replace("-  v += 27;\n", "")));
        assertTrue(collect(8).instructions().isEmpty());
    }

    @Test
    void skipsStaleUnanchoredOrMultiRevisionClaims() {
        claim.setLine(6);
        assertTrue(collect(8).instructions().isEmpty());
        claim.setLine(5);
        for (String diff : Arrays.asList(PATCH + "\n# commit x\n" + PATCH, PATCH.replace("+  return", "+  throw"),
                PATCH.replace("+5,2", "+5,3"))) {
            file.setDiffChunks(Collections.singletonList(diff));
            assertTrue(collect(8).instructions().isEmpty());
        }
        reads.clear();
        file.setDiffChunks(Collections.singletonList(PATCH));
        file.setChangeType("ADDED");
        assertTrue(collect(8).instructions().isEmpty());
        assertTrue(reads.isEmpty());
    }

    @Test
    void requiresDistinctOutcomesAndObservedBaseCoordinateOnlyForPairedConfirmations() {
        ReviewBaselineEvidence evidence = collect(8);
        ObjectNode result = mapper.createObjectNode();
        ObjectNode row = result.putArray("verdicts").addObject().put("id", 1).put("decision", "CONFIRM");
        ObjectNode delta = row.putObject("delta").put("kind", "REGRESSION").put("baseLine", 5)
            .put("input", "null").put("before", "returns zero").put("after", "throws NPE");
        ObjectNode good = delta.deepCopy();
        for (ObjectNode bad : Arrays.asList(mapper.createObjectNode(), good.deepCopy().put("kind", "SAME"),
                good.deepCopy().put("before", "throws NPE"), good.deepCopy().put("input", ""),
                good.deepCopy().put("baseLine", 3), good.deepCopy().put("baseLine", "5"))) {
            List<String> trace = new ArrayList<>();
            row.put("decision", "CONFIRM").set("delta", bad);
            evidence.check(result, trace);
            assertEquals("UNCERTAIN", row.get("decision").asText());
            assertFalse(row.has("gap"));
            assertTrue(trace.contains("BASE_UNSUPPORTED C1"));
            assertTrue(trace.stream().anyMatch(l -> l.startsWith("BASE_DETAIL C1 CONFIRM ")));
        }
        row.put("decision", "CONFIRM").set("delta", good);
        evidence.check(result, new ArrayList<>());
        assertEquals("CONFIRM", row.path("decision").asText());
        good.put("before", "ACTIVE").put("after", "active");
        evidence.check(result, new ArrayList<>());
        assertEquals("CONFIRM", row.path("decision").asText());
        good.put("kind", "NEW_CONTRACT").put("before", "active").put("rule", "状态失效后必须停止");
        evidence.check(result, new ArrayList<>());
        assertEquals("CONFIRM", row.path("decision").asText());
        good.remove("rule");
        evidence.check(result, new ArrayList<>());
        assertEquals("UNCERTAIN", row.path("decision").asText());
        row.remove("delta");
        row.put("decision", "REFUTE");
        evidence.check(result, new ArrayList<>());
        assertEquals("REFUTE", row.path("decision").asText());
        row.put("decision", "CONFIRM").put("id", 3);
        evidence.check(result, new ArrayList<>());
        assertEquals("CONFIRM", row.path("decision").asText());
    }

    @Test
    void permitsOnlyVisibleLinesOfTheRelatedDeclarationForThisClaim() {
        previous = "class Data {\n int value;\n void reset() {\n  value = 0;\n }\n"
            + " int getValue() {\n  return value;\n }\n int unrelated() { return 42; }\n}";
        current = previous.replace("  value = 0;", "  value++;").replace("return value;", "return value + 1;");
        file.setDiffChunks(Collections.singletonList("@@ -4,4 +4,4 @@\n-  value = 0;\n+  value++;\n  }\n  int getValue() {\n-  return value;\n+  return value + 1;"));
        claim.setLine(7);
        ReviewBaselineEvidence evidence = collect(8);
        assertFalse(evidence.instructions().contains("B4|value = 0;"));
        assertFalse(evidence.instructions(Collections.singleton(1), false).contains("B4|value = 0;"));
        assertTrue(evidence.instructions(Collections.singleton(1)).contains("B4|value = 0;"));
        assertFalse(evidence.instructions().contains("unrelated"));
        ObjectNode result = mapper.createObjectNode();
        ObjectNode row = result.putArray("verdicts").addObject().put("id", 1).put("decision", "CONFIRM");
        ObjectNode delta = row.putObject("delta").put("kind", "REGRESSION").put("baseLine", 4)
            .put("input", "reset then read").put("before", "zero").put("after", "nonzero");
        delta.putArray("baseLines").add(4).add(7);
        List<String> trace = new ArrayList<>();
        evidence.check(result, trace, true);
        assertEquals("CONFIRM", row.path("decision").asText());
        assertTrue(trace.contains("BASE_LINKED C1"));
        delta.withArray("baseLines").add(9);
        evidence.check(result, trace, true);
        assertEquals("UNCERTAIN", row.path("decision").asText());
        assertTrue(trace.contains("BASE_DETAIL C1 CONFIRM UNSEEN_LINE"));
    }

    @Test
    void reportsSpecificFailureCodesWithoutSourceOrModelText() {
        ReviewBaselineEvidence evidence = collect(8);
        ObjectNode result = mapper.createObjectNode();
        ObjectNode row = result.putArray("verdicts").addObject().put("id", 1).put("decision", "CONFIRM");
        List<String> trace = new ArrayList<>();
        evidence.check(result, trace);
        assertTrue(trace.contains("BASE_DETAIL C1 CONFIRM MISSING_DELTA"));
        ObjectNode delta = row.putObject("delta").put("kind", "REGRESSION").put("baseLine", 5)
            .put("input", "private input").put("before", "private text").put("after", "private text");
        row.put("decision", "CONFIRM");
        evidence.check(result, trace);
        assertTrue(trace.contains("BASE_DETAIL C1 CONFIRM SAME_OUTCOME"));
        row.put("decision", "CONFIRM");
        delta.put("kind", "NEW_CONTRACT");
        evidence.check(result, trace);
        assertTrue(trace.contains("BASE_DETAIL C1 CONFIRM MISSING_RULE"));
        delta.put("kind", "REGRESSION").put("baseLine", 3).put("after", "changed");
        row.put("decision", "CONFIRM");
        evidence.check(result, trace);
        assertTrue(trace.contains("BASE_DETAIL C1 CONFIRM UNSEEN_LINE"));
        assertFalse(trace.toString().contains("private"));
    }

    @Test
    void newFieldRequiresAUniqueInitializerAndAComparablyBoundContract() {
        previous = "class Data {\n int old;\n Data(int v) {\n  this.old = v;\n }\n"
            + " public boolean equals(Object o) {\n  return o instanceof Data && old == ((Data)o).old;\n }\n"
            + " public int hashCode() { return old; }\n}";
        current = previous.replace(" int old;", " int old;\n final int limit;")
            .replace("  this.old = v;", "  this.old = v;\n  this.limit = v;");
        file.setDiffChunks(Collections.singletonList(
            "@@ -2,4 +2,6 @@\n  int old;\n+ final int limit;\n  Data(int v) {\n   this.old = v;\n+  this.limit = v;\n  }"));
        claim.setLine(3);
        String packet = collect(8).instructions();
        assertTrue(packet.contains("H3|final int limit;"), packet);
        assertTrue(packet.contains("H6|this.limit = v;"));
        assertTrue(packet.contains("B7|return o instanceof Data"));
        assertFalse(packet.contains("B3|final int limit;"));
        // For a field the contract is the only primary B window, not an optional extra method.
        String flag = "review.experiment.baselineDisplay";
        String saved = System.setProperty(flag, "false");
        try {
            assertEquals(packet, collect(8).instructions());
        } finally {
            if (saved == null) System.clearProperty(flag);
            else System.setProperty(flag, saved);
        }
        current = current.replace("class Data {", "class Data { Data() { this.limit = 3; }");
        assertEquals(0, collect(8).size());
    }

    @Test
    void rejectsContradictoryRefutationsAndNonBehavioralCitations() {
        previous = previous.replace(" int len(int key) {return 666;}", " @Deprecated");
        current = current.replace(" int len(int key) {return 666;}", " @Deprecated");
        ReviewBaselineEvidence evidence = collect(8);
        assertEquals(2, evidence.size());
        ObjectNode result = mapper.createObjectNode();
        ObjectNode row = result.putArray("verdicts").addObject().put("id", 1).put("decision", "CONFIRM");
        ObjectNode delta = row.putObject("delta").put("kind", "REGRESSION").put("baseLine", 3)
            .put("input", "null key").put("before", "zero").put("after", "NPE");
        List<String> trace = new ArrayList<>();
        for (int line : Arrays.asList(3, 4)) {
            row.put("decision", "CONFIRM");
            delta.put("baseLine", line);
            evidence.check(result, trace);
            assertEquals("UNCERTAIN", row.path("decision").asText());
        }
        delta.put("baseLine", 5);
        row.put("decision", "REFUTE");
        evidence.check(result, trace);
        assertEquals("UNCERTAIN", row.path("decision").asText());
        assertTrue(trace.contains("BASE_DETAIL C1 REFUTE CONTRADICTION"));
        row.put("decision", "REFUTE");
        delta.put("kind", "SAME").put("before", "NPE");
        evidence.check(result, trace);
        assertEquals("REFUTE", row.path("decision").asText());
        assertTrue(trace.contains("BASE_SAME C1"));
    }
}
