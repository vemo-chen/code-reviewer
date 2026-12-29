package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.service.JavaSemanticContextExpansionStrategy;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class JavaSemanticContextExpansionStrategyTest {

    private final JavaSemanticContextExpansionStrategy strategy = new JavaSemanticContextExpansionStrategy();

    @Test
    void shouldKeepSmallestEnclosingDeclarationsInSourceOrder() {
        String source = "class Account {\n"
            + "    int balance;\n"
            + "    Account() { balance = 1; }\n"
            + "    int read() {\n"
            + "        class Offset {\n"
            + "            int delta() { return 2; }\n"
            + "        }\n"
            + "        return balance + new Offset().delta();\n"
            + "    }\n"
            + "}";
        List<ReviewCodeSnippet> snippets = strategy.expand(null, source, Arrays.asList(8, 6, 6, 3, 2), null);
        assertEquals(Arrays.asList("field", "constructor Account", "method read", "method delta"),
            snippets.stream().map(ReviewCodeSnippet::getTitle).collect(Collectors.toList()));
        assertEquals(4, snippets.get(2).getStartLine());
        assertEquals(9, snippets.get(2).getEndLine());
        assertEquals("            int delta() { return 2; }", snippets.get(3).getContent());
    }

    @Test
    void shouldLeaveAnInterMethodGapInALargeClassToTheLocalWindow() {
        String source = "class A {\n\n" + IntStream.range(0, 100).mapToObj(i -> "    void f" + i + "() {}")
            .collect(Collectors.joining("\n")) + "\n}";
        List<ReviewCodeSnippet> snippets = strategy.expand(null, source, Arrays.asList(2, 3), null);
        assertEquals(1, snippets.size());
        assertEquals("method f0", snippets.get(0).getTitle());
    }

    @Test
    void shouldPreferMethodOverOtherDeclarationsWhenAllShareOneLine() {
        String source = "class A { int i; A() {} int count() { return i; } }";
        List<ReviewCodeSnippet> snippets = strategy.expand(null, source, Arrays.asList(1, 1), null);
        assertEquals(1, snippets.size());
        assertEquals("method count", snippets.get(0).getTitle());
        assertEquals(source, snippets.get(0).getContent());
    }

    @Test
    void shouldCreateOnlyOneSnippetForManyChangesInOneMethod() {
        String body = IntStream.range(0, 500).mapToObj(i -> "        int v" + i + " = " + i + ";")
            .collect(Collectors.joining("\n"));
        String method = "    void init() {\n" + body + "\n    }";
        List<ReviewCodeSnippet> snippets = strategy.expand(null, "class A {\n" + method + "\n}",
            IntStream.rangeClosed(3, 502).boxed().collect(Collectors.toList()), null);
        assertEquals(1, snippets.size());
        assertEquals(method, snippets.get(0).getContent());
        assertTrue(strategy.expand(null, "class {", Arrays.asList(1), null).isEmpty());
    }
}
