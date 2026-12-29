package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Collections;
import org.junit.jupiter.api.Test;

class ReviewControlFlowAnalyzerTest {
    private final ReviewControlFlowAnalyzer analyzer = new ReviewControlFlowAnalyzer();

    @Test
    void findsNestedExitBeforeUniqueLocalGuardAndKeepsItsConditions() {
        String source = "class Flow { void route(){\n"
            + " if(other){ publishOther(); return; }\n"
            + " if(active){\n"
            + "  if(decision == Kind.DONE){\n"
            + "   boolean first = insertLog();\n"
            + "   if(first && enabled()) publishNote();\n"
            + "   return; }\n"
            + "  handle(1); } }\n"
            + " void handle(){} void handle(int value){\n"
            + "  if(!policy.permits(value)) { saveSkip(); return; }\n"
            + "  persistTask(); } }";
        String evidence = analyzer.analyze("src/Flow.java", source, Collections.singleton(10));
        for (String part : new String[]{"Flow.java", "route", "Kind.DONE", "first", "enabled", "publishNote",
            "L7 return", "L8 handle", "L10", "policy.permits", "persistTask"}) {
            assertTrue(evidence.contains(part), part + " in " + evidence);
        }
        assertEquals(evidence, analyzer.analyzeBypasses("src/Flow.java", source, Collections.singleton(10)));
        assertFalse(evidence.contains("publishOther"), evidence);
        assertTrue(evidence.length() <= 2400);
    }

    @Test
    void bypassOnlyModeOmitsOrdinaryGuardsAndIncludesTheComparisonWhenAnExitExists() {
        String plain = "class Flow {void route(){ if(!allowed) return; save(); }}";
        assertTrue(analyzer.analyze("Flow.java", plain, Collections.singleton(1)).contains("save"));
        assertEquals("", analyzer.analyzeBypasses("Flow.java", plain, Collections.singleton(1)));
        String early = "class Flow {void route(){ if(done){createEntry(); return;}\n"
            + "if(!allowed) return; save(); }}";
        String evidence = analyzer.analyzeBypasses("Flow.java", early, Collections.singleton(2));
        assertTrue(evidence.contains("createEntry") && evidence.contains("save"), evidence);
        assertEquals(analyzer.analyze("Flow.java", early, Collections.singleton(2)), evidence);
    }

    @Test
    void prunesContradictionsAndKeepsElsePathsSeparate() {
        String evidence = analyze("if(flag){ if(!flag){publishDead(); return;} } else { writeOther(); }\n"
            + "if(false){sendDead(); return;} Runnable r=()->{ sendDeferred(); };\n"
            + "if(!permitted) return;\nsaveLive();", 3);
        assertTrue(evidence.contains("saveLive"), evidence);
        assertFalse(evidence.contains("Dead") || evidence.contains("Deferred"), evidence);
        assertFalse(evidence.contains("提前返回"), evidence);
    }

    @Test
    void deadGuardsAndAmbiguousCallsHaveNoBypass() {
        assertEquals("", analyze("if(flag) return; else throw new Error();\nif(!valid) return; save();", 2));
        assertEquals("", analyze("while(true){ continue; }\nif(!valid) return; save();", 2));
        String source = "class Flow {void route(){if(done){send();return;} handle(x);}\n"
            + "void handle(String x){if(!allowed) return; save();}\nvoid handle(Integer x){} }";
        assertFalse(analyzer.analyze("Flow.java", source, Collections.singleton(2)).contains("send"));
    }

    @Test
    void distinguishesLoopControlFinallyAndRealReturns() {
        String evidence = analyze("while(active){ if(skip){send(); continue;} break; }\n"
            + "try { if(done){ publish(); return; } } finally { close(); }\n"
            + "if(!allowed) return;\n save();", 3);
        assertTrue(evidence.contains("save"), evidence);
        assertFalse(evidence.contains("send"), evidence);
        assertEquals("", analyze("try { ping(); } finally { return; }\nif(!valid)return; save();", 2));
    }

    @Test
    void samplesLoopGuardsButDoesNotInventAnExitOrContradictAnEnum() {
        String loop = analyze("for(Item item : items){\nif(!allowed(item)) continue;\n save(item); }", 2);
        assertTrue(loop.contains("save"), loop);
        String arms = analyze("if(k==Kind.ONE){ if(k==Kind.TWO){publishDead();return;} }\n"
            + "if(active){ writeAllowed(); return; }\nif(!active) return; save();", 3);
        assertFalse(arms.contains("publishDead") || arms.contains("提前返回"), arms);
    }

    @Test
    void comparesOnlyDistinctEffectsInTheSameBusinessRoute() {
        assertEquals("", bypass("if (\"CREATE\".equals(kind)) {publish();return;}\n"
            + "if (kind.equals(\"UPDATE\") && allowed) save();"));
        assertEquals("", bypass("if (Kind.ADD == action) {publish();return;}\n"
            + "if (action == Kind.REMOVE && allowed) save();"));
        assertEquals("", bypass("if (Objects.equals(input.getKind(), \"A\")) {publish(); return;}\n"
            + "if (\"B\".equals(input.getKind())) save();"));
        assertEquals("", bypass("publishShared(); if (empty) return;\nif (!allowed) return; save();"));
        assertTrue(bypass("if (done) {publish();return;}\nif (!allowed) return; save();").contains("publish"));
    }

    @Test
    void privateEntrypointsRequireAnActualCallAndTheRightOverload() {
        String source = "class Flow { void run(String name){ CALL }\n"
            + "private void route(int count){}\n"
            + "private void route(String name){if(done){send();return;}\n"
            + "if(!allowed) return; save(); }\n"
            + "private void unused(){route(\"unused\");} }";
        for (String call : new String[]{"route(1);", "Runnable later=()->route(name);",
            "if(false) route(name);", "other.route(name);", "if(false && check(route(name))) return;"}) {
            assertEquals("", analyzer.analyze("Flow.java", source.replace("CALL", call), Collections.singleton(4)), call);
        }
        assertTrue(analyzer.analyzeBypasses("Flow.java", source.replace("CALL", "this.route(name);"),
            Collections.singleton(4)).contains("send"));
    }

    @Test
    void unresolvedOverloadAndDisconnectedPrivateCycleDoNotBecomeEntrypoints() {
        String source = "class Flow { void enter(){ route(null); }\n"
            + "private void route(String input){ helper(); }\n"
            + "private void route(Integer input){}\n"
            + "private void helper(){ if(done){publish();return;}\n"
            + "if (!permitted) return; save(); route(\"again\"); }}";
        assertEquals("", analyzer.analyzeBypasses("Flow.java", source, Collections.singleton(5)));
        assertTrue(analyzer.analyzeBypasses("Flow.java", source.replace("route(null)", "route(\"start\")"),
            Collections.singleton(5)).contains("publish"));
    }

    @Test
    void privateGuardCanOnlyCompareCompatibleCallInputs() {
        String source = "class Flow { void run(String kind){ if (\"A\".equals(kind)){send();return;} verify(kind); }\n"
            + "private void verify(int value){}\n"
            + "private void verify(String type){\nif (type.equals(\"B\") && allowed) save(); }}";
        assertEquals("", analyzer.analyzeBypasses("Flow.java", source, Collections.singleton(4)));
        String independent = source.replace("type.equals(\"B\") && ", "");
        assertTrue(analyzer.analyzeBypasses("Flow.java", independent, Collections.singleton(4)).contains("send"));
        String nested = independent.replace("if (allowed)", "if(type.equals(\"B\"))\n if (allowed)");
        assertEquals("", analyzer.analyzeBypasses("Flow.java", nested, Collections.singleton(5)));
    }

    @Test
    void bypassComparisonOmitsOtherEntrypointsEvenIfBothGuardsChanged() {
        String source = "class Flow { void create(){ if(ready) writeOther(); }\n"
            + "void update(){ if(cached){ publish(); return; }\n"
            + "if(!allowed) return; save(); }}";
        String evidence = analyzer.analyzeBypasses("Flow.java", source,
            new java.util.HashSet<>(java.util.Arrays.asList(1, 3)));
        assertTrue(evidence.contains("publish") && evidence.contains("save"), evidence);
        assertFalse(evidence.contains("writeOther"), evidence);
    }

    private String bypass(String body) {
        return analyzer.analyzeBypasses("Flow.java", "class Flow {void run(){\n" + body + "\n}}",
            Collections.singleton(3));
    }

    @Test
    void escapesNeitherLiteralsNorCommentsAndLimitsWork() {
        String evidence = analyze("if(early){publish(\"private text\"); return;}\n"
            + "if(!permit(\"secret text\")) return; // bogus()\nwriteData();", 2);
        assertTrue(evidence.contains("提前返回"), evidence);
        assertFalse(evidence.contains("text") || evidence.contains("bogus"), evidence);
        assertEquals("", analyze("if(!invalid", 1));
        assertEquals("", analyzer.analyze("Flow.js", "class Flow {}", Collections.singleton(1)));
        assertEquals("", analyze(new String(new char[300000]), 1));
    }

    private String analyze(String body, int line) {
        return analyzer.analyze("Flow.java", "class Flow {void run(){\n" + body + "\n}}",
            Collections.singleton(line + 1));
    }
}
