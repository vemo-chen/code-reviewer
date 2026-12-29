package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.service.ReviewBaselineChain.Packet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReviewBaselineChainTest {
    private static final String HEAD = "1111111111111111111111111111111111111111";
    private static final String BASE = "2222222222222222222222222222222222222222";
    private static final String ROOT = "src/app/Entry.java";
    private static final String OTHER = "src/tools/Store.java";
    private static final String ENTRY = "package app; import tools.Store; class Entry {\n"
        + " void start(Path path) { if (!path.ready()) open(path, false).close(); }\n"
        + " static Stream open(Path path, boolean append) {\n"
        + "  return Store.open(path, append);\n }\n}";
    private static final String STORE = "package tools; public class Store {\n"
        + " static final Mode DEFAULT = null;\n"
        + " public static Stream open(Path path, boolean append) {\n"
        + "  return open(path, new Mode[0], append);\n }\n"
        + " static Stream open(Path path, Mode[] modes, boolean append) {\n"
        + "  if (!known(path)) {\n"
        + "   createParents(path, modes.length > 0 ? modes[0] : DEFAULT);\n  }\n"
        + "  return Files.open(path);\n }\n"
        + " static boolean known(Path path) { return Files.exists(path); }\n"
        + " static void createParents(Path path, Attr... attrs) { wrongTarget(); }\n"
        + " static void createParents(Path path, Mode mode, Attr... attrs) {\n"
        + "  if (path != null) Files.createDirectories(path); // private note\n }\n}";
    private final Map<String, String> files = new LinkedHashMap<>();
    private final List<String> reads = new ArrayList<>();

    private ReviewBaselineChain chain(String base, int budget) {
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef(HEAD);
        context.setTargetRef(base);
        context.setSupportedFileExtensions("java");
        ReviewRepositoryQueries.Source source = new ReviewRepositoryQueries.Source() {
            public List<String> paths(String ref) {
                return new ArrayList<>(files.keySet());
            }

            public String read(String path, String ref) {
                reads.add(ref + ":" + path);
                return files.get(path);
            }
        };
        return new ReviewBaselineChain(new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 8192, budget));
    }

    private MethodDeclaration method(String source, String name) {
        return new JavaParser().parse(source).getResult().get().getType(0).getMethodsByName(name).get(0);
    }

    @Test
    void followsDelegationAcrossPinnedBaseOnlyThroughTheTypedVarargsOverloadAndGuard() {
        files.put(OTHER, STORE);
        files.put("src/other/Store.java", "package other; class Store {}");
        Packet packet = chain(BASE, 2).collect(ROOT, method(ENTRY, "start"), 2, 2200);
        assertEquals(Collections.singletonList(BASE + ":" + OTHER), reads);
        assertEquals("return Store.open(path, append);", packet.lines.get(4));
        assertEquals("if (!known(path)) {", packet.external.get("X1:7"));
        assertEquals("if (path != null) Files.createDirectories(path);", packet.external.get("X1:15"));
        assertFalse(packet.lines.containsKey(15));
        assertTrue(packet.text.contains("X1:10|return Files.open(path);"), packet.text);
        assertTrue(packet.text.contains(OTHER));
        assertFalse(packet.text.contains("wrongTarget") || packet.text.contains("private note"));
        assertTrue(packet.text.length() <= 2200);
    }

    @Test
    void resolvesSharedUnknownArgumentButNeverUsesAHeadWitnessAsBaseEvidence() {
        files.put(OTHER, STORE.replace("boolean append) {\n  if", "boolean... append) {\n  if"));
        String source = ENTRY.replace("Store.open(path,", "Store.open(path.convert(),");
        Packet packet = chain(BASE, 1).collectHead(ROOT, method(source, "start"), 2, 2200);
        assertEquals(Collections.singletonList(HEAD + ":" + OTHER), reads);
        assertTrue(packet.text.contains("XH1:15|if (path != null) Files.createDirectories(path);"), packet.text);
        assertFalse(packet.external.containsKey("X1:15") || packet.lines.containsKey(15));
    }

    @Test
    void includesEarlierAlternativeExitAndItsEffectForPrivateGuard() {
        String code = "class Entry {\n public void event(boolean known, boolean enabled) {\n"
            + "  if (known) {\n   if (enabled) publishResult();\n   return;\n  }\n"
            + "  review();\n }\n private void review() { if (allowed()) send(); }\n"
            + " private void publishResult() {\n  client.post(\"sensitive\");\n }\n}";
        Packet packet = chain(BASE, 0).collect(ROOT, method(code, "review"), 9, 1400);
        assertEquals("if (enabled) publishResult();", packet.lines.get(4));
        assertEquals("return;", packet.lines.get(5));
        assertEquals("review();", packet.lines.get(7));
        assertEquals("client.post(<literal>);", packet.lines.get(11));
        assertFalse(packet.text.contains("sensitive"));
    }

    @Test
    void addedEntryRetainsLoopCatchBoundariesAndClaimSideEffectOnHeadOnly() {
        String code = "class Entry {\n public void loop() {\n"
            + "  while (running) {\n   try { once(); } catch (RuntimeException ex) { retry(); }\n  }\n }\n"
            + " boolean once() {\n  Task t = next();\n  worker.run(t);\n  return true;\n }\n"
            + " private Task next() { return reserve(); }\n"
            + " private Task reserve() { store.claim(); return task; }\n}";
        Packet packet = chain(BASE, 0).collectHead(ROOT, method(code, "once"), 9, 1600);
        assertTrue(packet.text.contains("H3|while (running)"), packet.text);
        assertTrue(packet.lines.get(4).contains("catch (RuntimeException"));
        assertTrue(packet.lines.get(13).contains("store.claim()"));
        assertFalse(packet.text.contains("B3|"));
    }

    @Test
    void neverSubstitutesASecondModuleAnotherRevisionOrAnUnverifiedPackage() {
        MethodDeclaration site = method(ENTRY, "start");
        files.put(OTHER, STORE);
        files.put("alt/tools/Store.java", STORE);
        assertTrue(chain(BASE, 3).collect(ROOT, site, 2, 2100).external.isEmpty());
        assertTrue(reads.isEmpty());
        files.clear();
        files.put(OTHER, STORE);
        for (String base : new String[] {null, HEAD, "main"}) {
            Packet packet = chain(base, 3).collect(ROOT, site, 2, 2100);
            assertTrue(packet.external.isEmpty());
            assertFalse(packet.complete);
        }
        assertTrue(chain(BASE, 0).collect(ROOT, site, 2, 2100).external.isEmpty());
        assertTrue(reads.isEmpty());
        files.put(OTHER, STORE.replace("package tools", "package other"));
        assertTrue(chain(BASE, 3).collect(ROOT, site, 2, 2100).external.isEmpty());
    }

    @Test
    void doesNotDispatchAnAmbiguousRecursiveDeadOrDeferredCall() {
        String code = "class Entry {\n void start() {\n"
            + "  if (false) never();\n  Runnable r = () -> never();\n"
            + "  choose(null);\n  start();\n }\n"
            + " void choose(Integer a) { wrong(); }\n void choose(Long a) { wrong(); }\n"
            + " void never() { wrong(); }\n}";
        Packet packet = chain(BASE, 1).collect(ROOT, method(code, "start"), 5, 2100);
        assertFalse(packet.complete);
        assertTrue(packet.text.isEmpty(), packet.text);
    }

    @Test
    void referencesOnlyDisplayedExecutableLinesAndTracksTruncation() {
        String code = "class Entry {\n boolean start() { return ready(); }\n"
            + " boolean ready() {\n  /* comment */\n  return true;\n }\n}";
        MethodDeclaration start = method(code, "start");
        Packet full = chain(BASE, 0).collect(ROOT, start, 2, 1024);
        assertTrue(full.complete);
        assertEquals(Collections.singletonMap(5, "return true;"), full.lines);
        Packet tiny = chain(BASE, 0).collect(ROOT, start, 2, 10);
        assertFalse(tiny.complete);
        assertTrue(tiny.text.length() <= 10 && tiny.lines.isEmpty());
    }
}
