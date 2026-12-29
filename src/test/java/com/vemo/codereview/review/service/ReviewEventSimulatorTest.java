package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.*;

import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ReviewEventSimulatorTest {
    private final ReviewEventSimulator simulator = new ReviewEventSimulator();

    private static final String ROUTER =
        "class Router {\n"
        + " void receive(Input input) {\n"
        + "  Ticket item = convert(input);\n"
        + "  if (!rules.isEligible(item.getRegion())) { blocked(item); return; }\n"
        + "  worker.process(item);\n"
        + " }\n"
        + " Ticket convert(Input input) { Ticket o = new Ticket(); o.setRegion(input.getZone());"
        + " o.setKey(identity(input)); return o; }\n"
        + " String identity(Input input) { return input.getCode(); }\n"
        + " void blocked(Ticket item) { archive.setVersion(item.getVersion());"
        + " try { store.insert(item); } catch (DuplicateKeyException collision) { return; } }\n"
        + "}";
    private static final String WORKER =
        "class Worker {\n"
        + " void process(Ticket incoming) {\n"
        + "  Ticket previous = store.find(incoming.getKey());\n"
        + "  if (previous == null) { createJob(incoming); return; }\n"
        + "  boolean revised = !incoming.getVersion().equals(previous.getVersion());\n"
        + "  Job job = queue.lookup(previous);\n"
        + "  if (job == null) { if (revised) createJob(incoming); return; }\n"
        + "  if (!revised) { sync(job, incoming); return; }\n"
        + " }\n"
        + " void sync(Job job, Ticket incoming) {\n"
        + "  boolean different = !Objects.equals(job.getLabel(), incoming.getLabel());\n"
        + "  if (!different) return;\n"
        + "  patch.set(\"label\", incoming.getLabel());\n"
        + "  queue.update(patch);\n"
        + " }\n"
        + "}";

    private String route(String router, String worker) {
        Map<String, String> sources = new HashMap<>();
        sources.put("Router.java", router);
        sources.put("Worker.java", worker);
        sources.put("Poll.java", "class Poll { void run(){ queue.eq(\"state\", \"PENDING\").or(\"FAILED\", retryAt); queue.selectList(); }}");
        return simulator.simulate(sources, Collections.singletonMap("Router.java", Collections.singleton(4)));
    }

    @Test
    void replaysBothDirectionsAndReferencesRealStatements() {
        String text = route(ROUTER, WORKER);
        assertTrue(text.contains("A→B") && text.contains("终态无任务"), text);
        assertTrue(text.contains("B→A") && text.contains("PENDING") && text.contains("RETRY"), text);
        assertTrue(text.contains("Router.java:4") && text.contains("Worker.java:7"), text);
        assertTrue(text.contains("getCode") && text.contains("getZone"), text);
        assertFalse(text.contains("乱序回放"));
        assertTrue(text.contains("未证实") && text.length() <= 4800);
        assertEquals(text, route(ROUTER, WORKER));
    }

    @Test
    void changesInIdentityOrControlFlowRemoveInvalidCounterexamples() {
        assertEquals("", route(ROUTER.replace("return input.getCode()", "return input.getCode() + input.getZone()"), WORKER));
        String resumed = route(ROUTER, WORKER.replace("if (revised) createJob", "createJob"));
        assertFalse(resumed.contains("A→B"), resumed);
        assertTrue(resumed.contains("B→A"), resumed);
        String canceled = route(ROUTER.replace("collision) { return;", "collision) { cancelJob(item); return;"), WORKER);
        assertTrue(canceled.contains("A→B"), canceled);
        assertFalse(canceled.contains("B→A"), canceled);
    }

    @Test
    void limitsDelayedUpdatesToChangedSameVersionWritesWithoutAnOrderingGuard() {
        Map<String, Set<Integer>> changed = Collections.singletonMap("Worker.java", Collections.singleton(8));
        String text = simulator.simulate(Collections.singletonMap("Worker.java", WORKER), changed);
        assertTrue(text.contains("Worker.java:13") && text.contains("Worker.java:14"), text);
        assertTrue(text.contains("V0→V2") && text.contains("V2→V1") && text.contains("Label=V1"), text);
        String guarded = WORKER.replace("if (!different)", "if (isStale(incoming) || !different)");
        assertEquals("", simulator.simulate(Collections.singletonMap("Worker.java", guarded), changed));
        assertEquals("", simulator.simulate(Collections.singletonMap("Worker.java", WORKER.replace("if (!revised)", "if (revised)")), changed));
        assertEquals("", simulator.simulate(Collections.singletonMap("Worker.java", WORKER),
            Collections.singletonMap("Worker.java", Collections.singleton(1))));
    }

    @Test
    void replaysSameVersionWritesEvenWhenTheJobIsMandatory() {
        String body = WORKER.replace("if (previous == null)", "if (invalid)")
            .replace("if (job == null)", "if (unavailable)");
        String text = simulator.simulate(Collections.singletonMap("Worker.java", body),
            Collections.singletonMap("Worker.java", Collections.singleton(8)));
        assertTrue(text.contains("V2→V1"), text);
    }

    @Test
    void boundedSelectionLeavesRoomForActualConsumersAmongTestDoubles() {
        ReviewPathEvidence evidence = collectRoute();
        assertTrue(evidence.canReview(new ArrayList<>()));
    }

    @Test
    void samplesRemainAvailableToVerifierWhenNoTargetSurvivesBatchFiltering() {
        List<String> log = new ArrayList<>();
        assertFalse(new ReviewPathEvidence().canReview(log));
        assertTrue(log.isEmpty());
        ReviewPathEvidence evidence = collectRoute();
        evidence.targets.clear();
        assertFalse(evidence.canReview(log));
        assertEquals(Collections.singletonList("PATH_NO_TARGET"), log);
        assertTrue(evidence.text().contains("RetryService.java"));
    }

    private ReviewPathEvidence collectRoute() {
        String head = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef(head);
        List<String> reads = new ArrayList<>();
        ReviewRepositoryQueries.Source source = new ReviewRepositoryQueries.Source() {
            public List<String> paths(String ref) {
                List<String> paths = new ArrayList<>();
                for (int i = 0; i < 20; i++) paths.add("src/test/java/Identity" + i + "Test.java");
                Collections.addAll(paths, "Router.java", "Worker.java", "RetryService.java");
                return paths;
            }
            public String read(String path, String ref) {
                assertEquals(head, ref);
                reads.add(path);
                if (path.equals("Router.java")) return ROUTER.replace("class Router {", "class Router { Worker worker;");
                if (path.equals("Worker.java")) return WORKER;
                return "class RetryService {void poll() { query.eq(\"status\",\"PENDING\").or(\"FAILED\",retry);"
                    + " query.selectList(); }}";
            }
        };
        PromptFilePayload file = new PromptFilePayload();
        file.setFilePath("Router.java");
        file.setDiffChunks(Collections.singletonList("@@ -3,0 +4 @@\n+" + ROUTER.split("\n")[3] + "\n"));
        ReviewPathEvidence evidence = new ReviewPathEvidence();
        evidence.collect(new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 4096, 3),
            Collections.singletonList(file));
        assertEquals(3, reads.size());
        assertTrue(evidence.text().contains("A→B") && evidence.text().contains("B→A"), evidence.text());
        assertTrue(evidence.text().contains("RetryService.java"));
        assertEquals(Collections.singletonList(file), evidence.targets);
        return evidence;
    }

    @Test
    void avoidsRawLiteralsAndSkipsIncompleteSnapshots() {
        String text = route(ROUTER.replace("input.getCode()", "\"private-literal-marker\" + input.getCode()"), WORKER);
        assertFalse(text.contains("private-literal-marker"));
        assertTrue(text.contains("A→B"));
        assertEquals("", route(ROUTER, "class Incomplete {"));
        assertEquals("", route("", WORKER));
        assertEquals("", simulator.simulate(null, null));
    }
}
