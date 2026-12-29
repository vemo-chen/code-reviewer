package com.vemo.codereview.review.service;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ReviewRepositoryHeadSourceTest {
    @Test
    void pairedBaseCanUseOneReservedSlotWhileKeepingTheLastOneForRecheck() {
        String head = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        String base = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef(head);
        context.setTargetRef(base);
        context.setSupportedFileExtensions("java");
        AtomicInteger reads = new AtomicInteger();
        ReviewRepositoryQueries.Source source = new ReviewRepositoryQueries.Source() {
            public List<String> paths(String ref) {
                return Arrays.asList("A.java", "B.java", "C.java", "D.java", "E.java", "F.java", "G.java");
            }
            public String read(String path, String ref) {
                reads.incrementAndGet();
                return path;
            }
        };
        ReviewRepositoryQueries queries = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 4096, 8);
        queries.reserveForVerification();
        for (String path : queries.headPaths()) queries.readHeadSource(path);
        assertEquals(6, reads.get());
        assertEquals("A.java", queries.readBaseSource("A.java", base));
        assertNull(queries.readBaseSource("B.java", base));
        assertEquals("G.java", queries.verificationSource("G.java", false));
        assertNull(queries.verificationSource("B.java", true));
        assertEquals(8, reads.get());
    }

    @Test
    void localAnalyzerSharesPinnedIndexCacheAndLimitsWithInvestigation() {
        String head = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        AtomicInteger reads = new AtomicInteger();
        AtomicInteger listings = new AtomicInteger();
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef(head);
        context.setSupportedFileExtensions("java");
        ReviewRepositoryQueries.Source source = new ReviewRepositoryQueries.Source() {
            public List<String> paths(String ref) {
                assertEquals(head, ref);
                listings.incrementAndGet();
                return Arrays.asList("A.java", "B.java", "config/Hidden.java", "../C.java", "Module.ts");
            }
            public String read(String path, String ref) {
                assertEquals(head, ref);
                assertEquals("A.java", path);
                reads.incrementAndGet();
                return "class A {\n String apiKey = \"hidden\";\n}";
            }
        };
        ReviewRepositoryQueries queries = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 4096, 1);
        assertEquals(Arrays.asList("A.java", "B.java"), queries.headPaths());
        assertThrows(UnsupportedOperationException.class, () -> queries.headPaths().add("Unlisted.java"));
        assertNull(queries.readHeadSource("Unlisted.java"));
        assertNull(queries.readHeadSource("config/Hidden.java"));
        assertFalse(queries.readHeadSource("A.java").contains("hidden"));
        assertNull(queries.readHeadSource("B.java"));
        PromptFilePayload target = new PromptFilePayload();
        target.setFilePath("A.java");
        String status = queries.execute(new ObjectMapper().createObjectNode().put("op", "READ_FILE")
            .put("targetId", 1).put("path", "A.java"), Collections.singletonList(target), "R");
        assertTrue(status.contains("MATCH 1"));
        assertFalse(target.getRelatedSnippets().get(0).getContent().contains("hidden"));
        assertEquals(1, reads.get());
        assertEquals(1, listings.get());
        context.setSourceRef("branch");
        ReviewRepositoryQueries unpinned = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 4096, 1);
        assertTrue(unpinned.headPaths().isEmpty());
        assertNull(unpinned.readHeadSource("A.java"));
    }
}
