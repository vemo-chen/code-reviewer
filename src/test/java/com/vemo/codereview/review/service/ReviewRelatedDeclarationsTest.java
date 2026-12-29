package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.*;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReviewRelatedDeclarationsTest {
    private Map<String, CallableDeclaration<?>> methods(String source) {
        Map<String, CallableDeclaration<?>> methods = new HashMap<>();
        for (CallableDeclaration<?> m : StaticJavaParser.parse(source).findAll(CallableDeclaration.class)) {
            TypeDeclaration<?> owner = (TypeDeclaration<?>) m.getParentNode().get();
            String key = owner.getFullyQualifiedName().get() + "." + m.getSignature().asString();
            methods.put(key, methods.containsKey(key) ? null : m);
        }
        return methods;
    }

    private List<ReviewRelatedDeclarations.Link> links(String before, String after, String key, int b, int h) {
        return ReviewRelatedDeclarations.find(methods(before), methods(after), "X." + key, b, h);
    }

    @Test
    void findsTheCallerWithTheMatchingArityAndRetainsAnEarlierExit() {
        String code = "class X {\n public void run() {\n if (done()) {\n send();\n return;\n }\n"
            + " this.task(1);\n }\n void run(X other) {other.task(1);}\n"
            + " void task(String s) {}\n void task(int i) {\n if (stop(i)) return;\n }\n"
            + " class Inner {void run(){ task(1); }}\n}";
        List<ReviewRelatedDeclarations.Link> result = links(code, code, "task(int)", 12, 12);
        assertEquals(1, result.size());
        assertEquals("X.run()", result.get(0).key);
        assertTrue(result.get(0).headLine >= 3 && result.get(0).headLine <= 7);
        assertEquals(result.get(0).headLine, result.get(0).baseLine);
    }

    @Test
    void selectsOnlyTheUnambiguousLocalCallee() {
        String code = "class X { void run() {\n this.act(1);\n }\n"
            + " void act(int n){\n send(n);\n }\n void act(String s){ ignore(); } }";
        List<ReviewRelatedDeclarations.Link> result = links(code, code, "run()", 2, 2);
        assertEquals(1, result.size());
        assertEquals("X.act(int)", result.get(0).key);
        assertEquals(5, result.get(0).baseLine);
        for (String call : new String[] {"act(unknown)", "other.act(1)", "delayed(() -> act(1))"}) {
            String test = code.replace("this.act(1)", call);
            assertTrue(links(test, test, "run()", 2, 2).isEmpty());
        }
        assertTrue(links(code, code.replace("act(int", "act(long"), "run()", 2, 2).isEmpty());
    }

    @Test
    void distinguishesAnObjectContractFromUnrelatedOverloads() {
        String code = "class X {\n public int hashCode() {\n return 1;\n }\n"
            + " public boolean equals(String s) {return false;}\n"
            + " public boolean equals(Object obj) {\n if (obj == null) return false;\n return check(obj);\n } }";
        List<ReviewRelatedDeclarations.Link> result = links(code, code, "hashCode()", 3, 3);
        assertEquals(1, result.size());
        assertEquals("X.equals(Object)", result.get(0).key);
        assertEquals(8, result.get(0).headLine);
        assertTrue(links(code, code.replace("equals(Object", "equals(Long"), "hashCode()", 3, 3).isEmpty());
    }

    @Test
    void followsOnlyRealFieldWritersIncludingTheConstructor() {
        String before = "class X {int n;\n X(int n) {this.n = n;}\n int read() {\n return n;\n }\n"
            + " void fake(int n){n++;} void local() {int n = 1; n++;}\n"
            + " void other(X owner){owner.n++;} void later(){run(() -> n++);}\n"
            + " void rewind() {\n n = 0;\n sync();\n } }";
        String after = before.replace(" n = 0;\n", "");
        List<ReviewRelatedDeclarations.Link> result = links(before, after, "read()", 4, 4);
        assertEquals(2, result.size());
        assertEquals("X.rewind()", result.get(0).key);
        assertEquals(9, result.get(0).baseLine);
        assertEquals(9, result.get(0).headLine);
        assertEquals("X.X(int)", result.get(1).key);
    }

    @Test
    void connectsReplacedSuperclassDelegateToFormerStateAndItsWriter() {
        String before = "class X extends Stream {\n X(Input s){\n super(s);\n }\n int total, mirror;\n"
            + " int size(){\n return total;\n }\n void restore(){\n in.restore();\n total = read();\n }\n"
            + " void unrelated(){mirror++;}\n}";
        String after = before.replace("super(s)", "super(new Meter(s))").replace("int total, mirror;", "Meter meter(){return (Meter) in;}")
            .replace("return total;", "return meter().value();").replace(" total = read();", "").replace("mirror++;", "");
        List<ReviewRelatedDeclarations.Link> result = links(before, after, "X(Input)", 3, 3);
        assertEquals(2, result.size());
        assertTrue(result.stream().anyMatch(l -> l.key.equals("X.restore()") && l.baseLine == 11 && l.headLine == 10));
        assertTrue(result.stream().anyMatch(l -> l.key.equals("X.size()") && l.baseLine == 7 && l.headLine == 7));
        assertTrue(links(before, after.replace("new Meter", "new Wrapper"), "X(Input)", 3, 3).isEmpty());
    }

    @Test
    void prefersTheLostWriterOverUnchangedCallersAndSkipsAmbiguousFields() {
        String b = "class X {int pos;\n int at(){\n return pos;\n }\n void save(){\n pos = 1;\n log();\n }\n"
            + " int caller1(){return at();} int caller2(){return at();} }";
        String h = b.replace("return pos;", "return stream.tell();").replace(" pos = 1;\n", "");
        List<ReviewRelatedDeclarations.Link> result = links(b, h, "at()", 3, 3);
        assertEquals(2, result.size());
        assertEquals("X.save()", result.get(0).key);
        assertEquals("X.caller1()", result.get(1).key);
        String duplicate = b.replace("int pos;", "int pos;int pos;");
        assertTrue(links(duplicate, duplicate, "at()", 3, 3).stream().noneMatch(l -> l.key.equals("X.save()")));
    }

    @Test
    void centersConstructorEvidenceOnTheNewStateBesideTheSharedFields() {
        String code = "class X {int a,b;\n X(int seed){\n a=seed;\n b=10;\n }\n"
            + " public int hashCode(){\n return a+b;\n } }";
        String after = code.replace("int a,b;", "int a,b,c;").replace(" b=10;", " c=20;\n b=10;");
        List<ReviewRelatedDeclarations.Link> result = links(code, after, "hashCode()", 7, 8);
        assertEquals(1, result.size());
        assertEquals("X.X(int)", result.get(0).key);
        assertEquals(4, result.get(0).headLine);
        assertEquals(3, result.get(0).baseLine);
    }

    @Test
    void rejectsImpossibleCallsAndFieldsInAnonymousBodies() {
        String code = "class X {int a; void run(){\n if(false){act();}\n }\n void act(){send();}\n"
            + " int read(){\n return a;\n }\n void bad(){if(true) return; else a++;}\n"
            + " void other(){new Object(){int x=a++;};}}";
        assertTrue(links(code, code, "run()", 2, 2).isEmpty());
        assertTrue(links(code, code, "read()", 6, 6).isEmpty());
    }

    @Test
    void followsAnExplicitStaticCallUnlessTheClassNameIsShadowed() {
        String code = "class X { void run(){\n X.act();\n } static void act(){send();} }";
        assertEquals("X.act()", links(code, code, "run()", 2, 2).get(0).key);
        String shadowed = code.replace("run()", "run(Service X)");
        assertTrue(links(shadowed, shadowed, "run(Service)", 2, 2).isEmpty());
    }

    @Test
    void ignoresUnreachableCallersAndUnreferencedPrivateEntrypoints() {
        String code = "class X { void run(){ if(true) return; act(); }\n"
            + " private void dead(){ act(); }\n void act(){ emit(); } }";
        assertTrue(links(code, code, "act()", 3, 3).isEmpty());
    }
}
