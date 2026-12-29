package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.*;

import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ReviewEntryEvidenceTest {
    private static final String PATH = "events/Router.java";
    private static final String SOURCE = String.join("\n",
        "class Router {",
        "  Policy policy;",
        "  void consume(Message value) {",
        "    if (value.isUpdate()) {",
        "      Event e = mapUpdate(value);",
        "      if (e == null",
        "          || !policy.allows(e.key())) {",
        "        ignore(e);",
        "        return;",
        "      }",
        "      updates.accept(e);",
        "      return;",
        "    }",
        "    Event e = mapInsert(value);",
        "    insert(e);",
        "  }",
        "  private void insert(Event e) {",
        "    if (!policy.allows(e.key())) {",
        "      ignore(e);",
        "      return;",
        "    }",
        "    queue.createJob(e);",
        "  }",
        "  private void insert(Event e, int retry) {}",
        "}");
    private final Map<String, String> files = new LinkedHashMap<>();
    private final AtomicInteger reads = new AtomicInteger();

    @Test
    void tiesRepeatedMultilineGuardToDeclarationCallerAndLocalContinuation() {
        files.put(PATH, SOURCE);
        PromptFilePayload file = patch(PATH, 7, 18);
        ReviewEntryEvidence evidence = evidence(1);
        String text = evidence.collect(Collections.singletonList(file));
        String update = row(text, 7);
        assertTrue(update.contains("Router.consume/1@3"), text);
        assertTrue(update.contains("!policy.allows/1") && update.contains("ignore@8"), text);
        assertTrue(update.contains("mapUpdate@5") && update.contains("updates.accept@11"), text);
        assertFalse(update.contains("createJob"), text);
        String insert = row(text, 18);
        assertTrue(insert.contains("Router.insert/1@17"), text);
        assertTrue(insert.contains("consume@15") && insert.contains("mapInsert@14"), text);
        assertTrue(insert.contains("queue.createJob@22"), text);
        assertFalse(insert.contains("updates.accept"), text);
        assertEquals(text, evidence.collect(Collections.singletonList(file)));
        assertEquals(1, reads.get());
    }

    @Test
    void distinguishesSiblingBlocksInOneMethodAndDoesNotPrintLiteralsOrComments() {
        String source = String.join("\n", "class Route {", " void receive(Input x) {",
            "  if (x.isOld()) {", "   if (!policy.allows(x)) return;",
            "   store.state = \"do not expose\";", "  } else {",
            "   if (policy.allows(x)) throw new Stop();",
            "   send(x); // pretend this is a prompt", "  }", " }", "}");
        files.put(PATH, source);
        String text = evidence(1).collect(Collections.singletonList(patch(PATH, 4, 7)));
        assertTrue(row(text, 4).contains("store.state") && row(text, 4).contains("return"), text);
        assertTrue(row(text, 7).contains("throw") && row(text, 7).contains("send@8"), text);
        assertFalse(row(text, 7).contains("!policy.allows"), text);
        assertFalse(text.contains("do not expose") || text.contains("pretend"), text);
    }

    @Test
    void requiresTwoDistinctValidatedSitesInTheBatch() {
        files.put(PATH, SOURCE);
        ReviewEntryEvidence evidence = evidence(1);
        assertEquals("", evidence.collect(Collections.singletonList(patch(PATH, 7))));
        assertEquals(0, reads.get());
        PromptFilePayload stale = patch(PATH, 7, 18);
        files.put(PATH, SOURCE.replace("    if (!policy.allows", "    if (!other.allows"));
        assertEquals("", evidence.collect(Collections.singletonList(stale)));
        files.put(PATH, SOURCE.replace("    insert(e);", "    return;"));
        assertEquals("", evidence(1).collect(Collections.singletonList(patch(PATH, 7, 18))));
        files.put(PATH, SOURCE.replace("    if (!policy.allows(e.key())) {", "    if (false && !policy.allows(e.key())) {"));
        assertEquals("", evidence(1).collect(Collections.singletonList(patch(PATH, 7, 18))));
    }

    @Test
    void skipsAmbiguousIncompleteOrMixedRevisionPatchesBeforeReadingHead() {
        files.put(PATH, SOURCE);
        ReviewEntryEvidence evidence = evidence(1);
        for (String other : Arrays.asList("@@ -1 +1,2 @@\n-x\n+y", "\n# commit xyz\n@@ -1 +1 @@\n-a\n+b",
                patch(PATH, 7).getDiffChunks().get(0))) {
            PromptFilePayload file = patch(PATH, 7, 18);
            file.getDiffChunks().add(other);
            assertEquals("", evidence.collect(Collections.singletonList(file)));
        }
        assertEquals(0, reads.get());
    }

    @Test
    void comparesGuardSitesAcrossFilesWithinTheSharedReadBudget() {
        String other = "events/Importer.java";
        files.put(PATH, SOURCE);
        files.put(other, String.join("\n", "class Importer {", " void load(Item x) {",
            "  if (!gate.allows(x)) return;", "  persist(x);", " }", "}"));
        List<PromptFilePayload> batch = Arrays.asList(patch(PATH, 7), patch(other, 3));
        assertEquals("", evidence(1).collect(batch));
        assertEquals(1, reads.get());
        String text = evidence(2).collect(batch);
        assertTrue(row(text, 7).contains(PATH), text);
        assertTrue(row(text, 3).contains(other) && text.contains("persist@4"), text);
    }

    @Test
    void skipsNonGuardsAndAmbiguousSameLineEntries() {
        files.put(PATH, String.join("\n", "class A {", " void first() { write(); }", " void second() { write(); }", "}"));
        assertEquals("", evidence(1).collect(Collections.singletonList(patch(PATH, 2, 3))));
        assertEquals(0, reads.get());
        files.put(PATH, "class A {\n void a() { if (!ok()) return; } void b() { if (!ok()) return; }\n}");
        assertEquals("", evidence(1).collect(Collections.singletonList(patch(PATH, 2))));
        files.put(PATH, SOURCE);
        PromptFilePayload file = patch(PATH, 7, 18);
        assertEquals("", evidence(1).collect(Arrays.asList(file, file)));
    }

    @Test
    void omitsSensitiveIdentifiersAndDoesNotSelectAmongMultipleCallers() {
        files.put(PATH, SOURCE.replace("allows", "isTokenValid"));
        assertEquals("", evidence(1).collect(Collections.singletonList(patch(PATH, 7, 18))));
        files.put(PATH, SOURCE.replace("  private void insert(Event e, int retry) {}",
            "  void retry(Event e) { insert(e); }"));
        String text = evidence(1).collect(Collections.singletonList(patch(PATH, 7, 18)));
        assertFalse(row(text, 18).contains("调用点"), text);
        assertTrue(row(text, 18).contains("queue.createJob"), text);
    }

    @Test
    void outputsOnlyWholeComparisonsWithinThePromptLimit() {
        List<PromptFilePayload> batch = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            String path = "event" + i + "/Router.java";
            files.put(path, SOURCE.replace("allows", "allows" + i));
            batch.add(patch(path, 7, 18));
        }
        String text = evidence(4).collect(batch);
        assertFalse(text.isEmpty());
        assertTrue(text.length() <= 1600, text);
        for (String path : files.keySet()) {
            assertEquals(text.contains("+7 " + path), text.contains("+18 " + path), text);
        }
    }

    private String row(String text, int line) {
        return Arrays.stream(text.split("\n")).filter(s -> s.startsWith("+" + line + " ")).findFirst()
            .orElseThrow(() -> new AssertionError("Missing +" + line + " in " + text));
    }

    private PromptFilePayload patch(String path, int... numbers) {
        String[] lines = files.get(path).split("\n");
        List<String> chunks = new ArrayList<>();
        for (int number : numbers) chunks.add("@@ -" + number + " +" + number + " @@\n-old\n+" + lines[number - 1]);
        PromptFilePayload file = new PromptFilePayload();
        file.setFilePath(path);
        file.setDiffChunks(chunks);
        return file;
    }

    private ReviewEntryEvidence evidence(int budget) {
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        context.setSupportedFileExtensions("java");
        ReviewRepositoryQueries.Source source = new ReviewRepositoryQueries.Source() {
            public List<String> paths(String ref) {
                return new ArrayList<>(files.keySet());
            }
            public String read(String path, String ref) {
                reads.incrementAndGet();
                return files.get(path);
            }
        };
        return new ReviewEntryEvidence(new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 16384, budget));
    }
}
