package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.*;

import com.vemo.codereview.review.model.ReviewCommentDraft;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload;
import com.vemo.codereview.review.model.ReviewSummary;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReviewDataFlowEvidenceTest {
    private final Map<String, String> sources = new LinkedHashMap<>();
    private final List<String> reads = new ArrayList<>();
    private final ReviewExecutionContext context = new ReviewExecutionContext();

    private ReviewDataFlowEvidence evidence(int slots) {
        context.setSourceRef("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        context.setSupportedFileExtensions("java");
        return new ReviewDataFlowEvidence(new ReviewRepositoryQueries(context, new ChangeReviewFilter(),
            new ReviewRepositoryQueries.Source() {
                public List<String> paths(String ref) {
                    return new ArrayList<>(sources.keySet());
                }

                public String read(String path, String ref) {
                    assertEquals(context.getSourceRef(), ref);
                    reads.add(path);
                    return sources.get(path);
                }
            }, 8192, slots));
    }

    private PromptFilePayload changed(String path, int line) {
        PromptFilePayload file = new PromptFilePayload();
        file.setFilePath(path);
        file.setDiffChunks(Collections.singletonList("@@ -0,0 +" + line + " @@\n+"
            + sources.get(path).split("\n")[line - 1] + "\n"));
        return file;
    }

    private String collect(int line) {
        return evidence(8).collect(Collections.singletonList(changed("Work.java", line)));
    }

    @Test
    void comparesTheNewFieldOnlyWithTheMatchingOwnersValueContractAndClearsTheWitness() {
        sources.put("Work.java", "class Work {\n final int window;\n Work(int x) {\n  this.window = x;\n }\n"
            + " public boolean equals(Object other) { return other instanceof Work; }\n"
            + " class Inner { public boolean equals(Object o) { return false; } }\n}");
        PromptFilePayload file = changed("Work.java", 2);
        file.setDiffChunks(Collections.singletonList("@@ -2 +2,3 @@\n+ final int window;\n  Work(int x) {\n+  this.window = x;"));
        ReviewDataFlowEvidence analyzer = evidence(8);
        assertFalse(analyzer.collect(Collections.singletonList(file)).contains("instanceof Work"));
        String witness = analyzer.valueEvidence();
        assertTrue(witness.contains("window") && witness.contains("instanceof Work"), witness);
        assertFalse(witness.contains("return false"));
        assertEquals(Collections.singletonList("Work.java"), reads);
        analyzer.collect(Collections.singletonList(changed("Work.java", 4)));
        assertEquals("", analyzer.valueEvidence());
    }

    private static final String PLAN = "class Plan {\n int key;\n final long window;\n Plan(long input) {\n"
        + "  this.window = input;\n }\n @Override\n public boolean equals(Object obj) {\n"
        + "  if (!(obj instanceof Plan)) return false;\n  Plan other = (Plan) obj;\n  return key == other.key;\n }\n"
        + " class Builder { long window; }\n}";
    private static final String PATCH = "@@ -3 +3,3 @@\n+ final long window;\n  Plan(long input) {\n+  this.window = input;";
    private static final String CLAIM = "equals 未比较新增的 window，仅 window 不同的实例判定相等，放入 Map 时会覆盖。";

    private final ReviewPromptPayload prompt = new ReviewPromptPayload();

    private ReviewDataFlowEvidence plan(String source, String patch) {
        sources.put("Plan.java", source);
        PromptFilePayload file = changed("Plan.java", 3);
        file.setDiffChunks(Collections.singletonList(patch));
        prompt.setFiles(Collections.singletonList(file));
        ReviewDataFlowEvidence analyzer = evidence(8);
        analyzer.collect(prompt.getFiles());
        return analyzer;
    }

    private ReviewCommentDraft candidate(int line, String claim) {
        ReviewCommentDraft comment = new ReviewCommentDraft();
        comment.setFilePath("Plan.java");
        comment.setLine(line);
        comment.setMessage(claim);
        comment.setEvidenceType("DIFF_WITH_CONTEXT");
        return comment;
    }

    private List<String> validate(ReviewCommentDraft comment, List<ReviewValueAnchor> anchors) {
        ReviewSummary summary = new ReviewSummary();
        summary.setComments(Collections.singletonList(comment));
        ReviewCandidateTrace trace = new ReviewCandidateTrace(summary, prompt);
        new ReviewCommentLocator(new DiffHunkParser()).validate(summary, prompt, true, trace, anchors);
        List<String> events = new ArrayList<>();
        trace.record(events, "GAP", summary, summary, 0);
        return events;
    }

    @Test
    void distinguishesTheCompleteContractFromItsAddedCommentRowWithoutReadingAnotherFile() {
        String longBody = String.join(" && ", Collections.nCopies(65, "key == other.key"));
        ReviewDataFlowEvidence analyzer = plan(PLAN.replace("key == other.key", longBody), PATCH);
        String sample = analyzer.valueEvidence();
        assertTrue(sample.contains("H7-12|") && sample.contains(longBody) && sample.contains("line=3"), sample);
        assertTrue(sample.contains("+3| final long window;") && sample.contains("H5|this.window = input"));
        assertTrue(sample.length() < 2500);
        ReviewValueAnchor witness = analyzer.valueAnchors().get(0);
        assertTrue(witness.verificationEvidence().contains(longBody));
        assertFalse(witness.verificationEvidence().contains("line="));
        assertTrue(witness.relevant(candidate(7, CLAIM)));
        assertFalse(witness.relevant(candidate(7, CLAIM.replace("window", "windowSize"))));
        assertFalse(witness.relevant(candidate(7, CLAIM.replace("equals", "hashCode"))));
        ReviewCommentDraft foreign = candidate(7, CLAIM);
        foreign.setFilePath("Other.java");
        assertFalse(witness.relevant(foreign));
        assertEquals(Collections.singletonList("Plan.java"), reads);
        for (int reported : new int[]{7, 8}) {
            ReviewCommentDraft comment = candidate(reported, CLAIM);
            List<String> events = validate(comment, analyzer.valueAnchors());
            assertEquals(3, comment.getLine());
            assertEquals(3, comment.getCodeStartLine());
            assertEquals(3, comment.getCodeEndLine());
            assertEquals(" final long window;", comment.getVerifiedCurrentCode());
            assertEquals("DIFF_WITH_CONTEXT", comment.getEvidenceType());
            assertTrue(events.contains("SOURCE GAP 1 C1 OLD 0 RAW " + reported + " NEW 3 LOCATED READY FILE 1"));
            assertTrue(events.contains("ANCHOR GAP 1 C1 VALUE_EVIDENCE FIELD_DECLARATION"));
            assertFalse(events.toString().contains("window"));
        }
        ReviewCommentDraft correct = candidate(3, CLAIM);
        validate(correct, analyzer.valueAnchors());
        assertEquals("DIFF_WITH_CONTEXT", correct.getEvidenceType());
        analyzer.collect(null);
        assertTrue(analyzer.valueAnchors().isEmpty());
        assertEquals("", analyzer.valueEvidence());
    }

    @Test
    void neverMapsUnrelatedSpeculativeAmbiguousOrConflictingHints() {
        List<ReviewValueAnchor> anchors = plan(PLAN, PATCH).valueAnchors();
        assertEquals(1, anchors.size());
        ReviewCommentDraft quoted = candidate(7, CLAIM);
        quoted.setExistingCode("  this.window = input;");
        ReviewCommentDraft pending = candidate(7, CLAIM);
        pending.setEvidenceType("NEEDS_CONFIRMATION");
        ReviewCommentDraft deletion = candidate(7, CLAIM);
        deletion.setOldLine(6);
        ReviewCommentDraft uncertain = candidate(7, CLAIM);
        uncertain.setConfidence("LOW");
        for (ReviewCommentDraft comment : Arrays.asList(quoted, pending, deletion, uncertain,
                candidate(6, CLAIM), candidate(9, CLAIM), candidate(7, CLAIM.replace("window", "windowSize")),
                candidate(7, CLAIM.replace("equals", "hashCode")), candidate(8, "如果" + CLAIM),
                candidate(7, "equals 未比较 window 时两个实例可能判定相等。"),
                candidate(8, "equals 已检查 window，其他字段不同导致不相等，hashCode 却遗漏该字段。"))) {
            validate(comment, anchors);
            assertNull(comment.getLine(), comment.getMessage());
            assertNull(comment.getVerifiedCurrentCode());
            assertEquals("NEEDS_CONFIRMATION", comment.getEvidenceType());
        }
        ReviewCommentDraft ambiguous = candidate(7, CLAIM);
        validate(ambiguous, Arrays.asList(anchors.get(0), anchors.get(0)));
        assertNull(ambiguous.getLine());
        ReviewCommentDraft stale = candidate(7, CLAIM);
        prompt.getFiles().get(0).setDiffChunks(Collections.singletonList(PATCH.replace("window", "width")));
        validate(stale, anchors);
        assertNull(stale.getLine());
    }

    @Test
    void neverInfersALinkFromAnExistingAmbiguousRedactedOrDelegatedField() {
        for (String source : Arrays.asList(PLAN.replace("key == other.key", "window == other.window"),
                PLAN.replace("key == other.key", "secretCheck()"), PLAN.replace("key == other.key", "delegate(obj)"),
                PLAN.replace("key == other.key", "this == obj"), PLAN.replace("Object obj", "String obj"),
                PLAN.replace("key == other.key", String.join(" && ", Collections.nCopies(100, "key == other.key"))))) {
            ReviewCommentDraft comment = candidate(8, CLAIM);
            validate(comment, plan(source, PATCH).valueAnchors());
            assertNull(comment.getLine());
        }
        assertTrue(plan(PLAN, PATCH.replace("-3 +", "-3,2 +").replace("\n+ final", "\n- long window;\n+ final"))
            .valueAnchors().isEmpty());
        assertTrue(plan(PLAN, PATCH.replace("Plan(long", "Plan(int")).valueAnchors().isEmpty());
        assertTrue(plan(PLAN.replace(" int key;", " final int key;"),
            PATCH.replace("@@ -3 +3,3 @@\n", "@@ -2 +2,4 @@\n+ final int key;\n")).valueAnchors().isEmpty());
    }

    @Test
    void theValueWindowAndPublicationMappingCanBeAblatedIndependently() {
        String name = "review.experiment.evidenceAnchor";
        String size = "review.experiment.valueWindow";
        String oldName = System.setProperty(name, "false");
        String oldSize = System.setProperty(size, "true");
        try {
            String source = PLAN.replace("key == other.key", String.join(" && ", Collections.nCopies(65, "key == other.key")));
            ReviewDataFlowEvidence wide = plan(source, PATCH);
            assertTrue(wide.valueEvidence().contains("other.key") && wide.valueAnchors().isEmpty());
            System.setProperty(size, "false");
            assertEquals("", plan(source, PATCH).valueEvidence());
            System.setProperty(name, "true");
            assertEquals("", plan(source, PATCH).valueEvidence());
            assertEquals(1, plan(PLAN, PATCH).valueAnchors().size());
        } finally {
            if (oldName == null) System.clearProperty(name);
            else System.setProperty(name, oldName);
            if (oldSize == null) System.clearProperty(size);
            else System.setProperty(size, oldSize);
        }
    }

    @Test
    void distinguishesOuterCounterFromBuilderAndParameterWrites() {
        sources.put("Work.java", "class Work {\n long offset; Limit limit;\n"
            + " Work(long start) { warm(); this.offset = start - 1; }\n"
            + " void consume() { offset++; }\n void unrelated(long offset) { offset += 56; }\n"
            + " static class Builder { long offset; void reset() { offset = 99; } }\n"
            + " class Cursor { public boolean advance() { return read(); }\n"
            + " private boolean read() {\n if (limit.within(offset + 1)) return true;\n return false; } }\n}");
        sources.put("Limit.java", "class Limit { boolean within(long n) { return !enabled() || n <= bound(); } }");
        String proof = collect(9);
        assertTrue(proof.contains("Work.java:9"), proof);
        assertTrue(proof.contains("warm()") && proof.contains("this.offset = start - 1"), proof);
        assertTrue(proof.contains("offset++") && proof.contains("n <= bound()"), proof);
        assertFalse(proof.contains("56") || proof.contains("99"), proof);
    }

    @Test
    void tracesParameterAndLocalBoundsAndEagerArgumentsEvenInLoops() {
        sources.put("Work.java", "class Work { Limit limit; void scan(Cursor stream) {\n"
            + " final long cap = limit.bound();\n"
            + " while (stream.step() && (cap < 1 || stream.position() <= cap)) {}\n"
            + " while (stream.step() && limit.allows(stream.position())) {}\n} }");
        sources.put("Limit.java", "class Limit { boolean allows(long n) { return !enabled() || n <= bound(); } }");
        String old = collect(3);
        assertTrue(old.contains("cap = limit.bound()") && old.contains("Cursor stream"), old);
        assertFalse(old.contains("allows"), old);
        String proof = collect(4);
        assertTrue(proof.contains("stream.position()") && proof.contains("实参") && proof.contains("短路"), proof);
        assertTrue(proof.contains("Limit.java:1") && proof.contains("!enabled() || n <= bound()"), proof);
    }

    @Test
    void followsExactThrowThroughTypedCallToClassifierRethrowAndRecovery() {
        sources.put("Work.java", "class Work { Port port;\n"
            + " void run() { try { send(); } catch (Fault f) {\n"
            + " if (!recoverable(f)) throw f;\n replay(); } }\n"
            + " void send() { port.write(); }\n"
            + " private boolean recoverable(Fault f) {\n"
            + " return f.getMessage().contains(\"busy\");\n }\n"
            + " boolean recoverable(String f) { return false; }\n}");
        sources.put("Port.java", "class Port { void write() { throw new Fault(code(), details()); }\n"
            + " void unrelated() { throw new Fault(\"unrelated\"); } }");
        // The catch variable has no inferred overload type in the conservative resolver.
        assertFalse(collect(7).contains("return false"));
        sources.put("Work.java", sources.get("Work.java").replace("boolean recoverable(String", "boolean other(String"));
        String proof = collect(7);
        assertTrue(proof.contains("Port.java:1") && proof.contains("new Fault(code(), details())"), proof);
        assertTrue(proof.contains("send()") && proof.contains("port.write()") && proof.contains("catch (Fault f)"), proof);
        assertTrue(proof.contains("!recoverable(f)") && proof.contains("\"busy\""), proof);
        assertTrue(proof.contains("throw f") && proof.contains("replay()"), proof);
        assertFalse(proof.contains("unrelated"), proof);
    }

    @Test
    void identifiesUnresolvedFactoryBoundaryWithoutGuessingAnImplementation() {
        sources.put("Work.java", "class Work { Bridge bridge;\n"
            + " void run() { try { deliver(send()); } catch (Fault f) {\n"
            + " if (!canRetry(f)) throw f; retry(); } }\n"
            + " String send() { return bridge.submit(); }\n"
            + " boolean canRetry(Fault f) { return f.getMessage().contains(\"busy\"); } }");
        sources.put("Bridge.java", "class Bridge { String submit() { return factory.get().invoke(); } }");
        sources.put("Driver.java", "class Driver { String invoke() { throw new Fault(\"unproven\"); } }");
        String proof = collect(3);
        assertTrue(proof.contains("bridge.submit()") && proof.contains("分派待查"), proof);
        assertFalse(proof.contains("unproven") || reads.contains("Driver.java"), proof);
    }

    @Test
    void boundsSourceReadsAndPromptEvenWhenManyFilesMatch() {
        List<PromptFilePayload> files = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            String path = "Task" + i + ".java";
            sources.put(path, "class Task" + i + " { int current; void run(int max) {\n"
                + " if (current >= max) return; current++; } }");
            files.add(changed(path, 2));
        }
        String proof = evidence(8).collect(files);
        assertTrue(proof.contains("current >= max") && proof.length() <= 2600, proof);
        assertTrue(reads.size() <= 4, reads.toString());
    }

    @Test
    void avoidsDeadHelpersAmbiguousReceiversAndNestedHandlers() {
        sources.put("Work.java", "class Work { Limit limit;\n private void dead(Cursor c) {\n"
            + " if (limit.allows(c.position())) run(); }\n void live(Cursor c) {\n"
            + " if (limit.allows(c.position())) run(); } }");
        sources.put("a/Limit.java", "package a; class Limit { boolean allows(long n) { return wrong(); } }");
        sources.put("b/Limit.java", "package b; class Limit { boolean allows(long n) { return wrong(); } }");
        assertEquals("", collect(3));
        assertFalse(collect(5).contains("wrong"));
        sources.put("Work.java", "class Work { void invoke() { try { hidden(); } catch (Fault f) {\n"
            + " if (!accept(f)) throw f;\n retry(); } }\n"
            + " void hidden() { try { throw new Fault(\"swallowed\"); } catch (Fault e) {} }\n"
            + " boolean accept(Fault err) { return err.check(); } }");
        String proof = collect(2);
        assertTrue(proof.contains("accept(f)"), proof);
        assertFalse(proof.contains("swallowed"), proof);
    }

    @Test
    void tracesUnguardedNumericFieldsAndLocalsFromEitherEndOfTheChange() {
        sources.put("Work.java", "class Work { long count;\n"
            + " Work(long start) { this.count = start; }\n"
            + " void reset() { count = 0; }\n"
            + " void accept() { ++count; }\n"
            + " boolean full(long limit) {\n if (count >= limit) return true;\n return false; }\n"
            + " void consume(int max) {\n int offset = 7;\n while (offset < max) {\n offset += 2; } }\n"
            + " private void dead() { count = 78; } }");
        for (int line : new int[]{2, 4, 6}) {
            String proof = collect(line);
            assertTrue(proof.contains("this.count = start") && proof.contains("count >= limit"), proof);
            assertTrue(proof.contains("reset 写 count = 0") && proof.contains("accept 写 ++count"), proof);
            assertFalse(proof.contains("78") || proof.contains("offset"), proof);
        }
        String proof = collect(11);
        assertTrue(proof.contains("offset = 7") && proof.contains("offset < max") && proof.contains("offset += 2"), proof);
        assertFalse(proof.contains("count"), proof);
    }

    @Test
    void rejectsWholeFileOnMixedCommitDuplicateAnchorOrMalformedSiblingHunk() {
        sources.put("Work.java", "class Work { int count; void check() {\n if (count > 1) stop(); } }");
        PromptFilePayload patch = changed("Work.java", 2);
        String good = patch.getDiffChunks().get(0);
        assertTrue(collect(2).contains("count > 1"));
        reads.clear();
        for (String bad : Arrays.asList(good, "# commit another\n@@ -0,0 +3 @@\n+ x\n",
                "not a patch", "@@ -0,0 +3,2 @@\n+ x\n")) {
            patch.setDiffChunks(Arrays.asList(good, bad));
            assertEquals("", evidence(8).collect(Collections.singletonList(patch)));
        }
        assertTrue(reads.isEmpty());
    }

    @Test
    void rejectsOrdinaryNestedGettersWithoutShortCircuitAndRedactsSensitiveExcerpts() {
        sources.put("Work.java", "class Work { Limit limit; void run(Cursor c) {\n"
            + " if (limit.test(c.position())) run(c); } }");
        sources.put("Limit.java", "class Limit { boolean test(long n) { return n <= max(); } }");
        assertEquals("", collect(2));
        sources.put("Limit.java", "class Limit { boolean test(long n) { return isDisabled() || secretCheck(n); } }");
        String proof = collect(2);
        assertTrue(proof.contains("c.position()"), proof);
        assertFalse(proof.contains("secretCheck"), proof);
    }

    @Test
    void rejectsStaleIncompleteOrNonJavaAnchorsAndHonorsSharedReadBudget() {
        sources.put("Work.java", "class Work { Limit limit; void run(Cursor c) {\n"
            + " if (c.step() && limit.test(c.position())) run(c); } }");
        sources.put("Limit.java", "class Limit { boolean test(long n) { return n <= max(); } }");
        PromptFilePayload patch = changed("Work.java", 2);
        String proof = evidence(1).collect(Collections.singletonList(patch));
        assertTrue(proof.contains("c.position()"), proof);
        assertEquals(Collections.singletonList("Work.java"), reads);
        patch.setDiffChunks(Collections.singletonList("@@ -0,0 +2 @@\n+ if (other()) {}\n"));
        assertEquals("", evidence(8).collect(Collections.singletonList(patch)));
        reads.clear();
        patch.setDiffChunks(Collections.singletonList("@@ -0,0 +2,2 @@\n+ if (other()) {}\n"));
        assertEquals("", evidence(8).collect(Collections.singletonList(patch)));
        patch.setFilePath("Work.ts");
        assertEquals("", evidence(8).collect(Collections.singletonList(patch)));
        assertTrue(reads.isEmpty());
    }
}
