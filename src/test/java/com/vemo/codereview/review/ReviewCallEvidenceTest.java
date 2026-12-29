package com.vemo.codereview.review.service;

import com.vemo.codereview.review.model.ReviewExecutionContext;
import com.vemo.codereview.review.model.ReviewPromptPayload.PromptFilePayload;
import java.util.Arrays;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReviewCallEvidenceTest {
    @Test
    void tracesTypedCalleesAcrossFilesAndKeepsSourceBounds() {
        String head = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef(head);
        context.setSupportedFileExtensions("java");
        ReviewRepositoryQueries.Source source = mock(ReviewRepositoryQueries.Source.class);
        when(source.paths(head)).thenReturn(Arrays.asList("Order.java", "Gate.java", "Queue.java", "private/Key.yml"));
        when(source.read("Order.java", head)).thenReturn("class Order { Gate gate;\n"
            + " void submit() {\n  if (gate.allowed()) return;\n }\n}");
        when(source.read("Gate.java", head)).thenReturn("class Gate { Queue queue;\n"
            + " boolean allowed() {\n  String password=\"redaction-marker\";\n  return queue.available();\n }\n}");
        when(source.read("Queue.java", head)).thenReturn("class Queue {\n boolean available() { return false; }\n}");
        PromptFilePayload file = new PromptFilePayload();
        file.setFilePath("Order.java");
        file.setDiffChunks(Collections.singletonList("@@ -2,0 +3 @@\n+  if (gate.allowed()) return;\n"));
        ReviewRepositoryQueries repository = new ReviewRepositoryQueries(context, new ChangeReviewFilter(), source, 10000, 3);
        String evidence = new ReviewCallEvidence(repository).collect(Collections.singletonList(file));
        assertTrue(evidence.contains("Gate.java"), evidence);
        assertTrue(evidence.contains("Queue.java"), evidence);
        assertTrue(evidence.contains("return false"));
        assertFalse(evidence.contains("redaction-marker"));
        verify(source, never()).read("private/Key.yml", head);
        assertTrue(evidence.length() <= 8000);
        String limited = new ReviewCallEvidence(new ReviewRepositoryQueries(context, new ChangeReviewFilter(),
            source, 10000, 1)).collect(Collections.singletonList(file));
        assertTrue(limited.isEmpty());
    }

    @Test
    void followsOnlyTheInvokedOverloadAndReceiver() {
        String head = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef(head);
        context.setSupportedFileExtensions("java");
        ReviewRepositoryQueries.Source source = mock(ReviewRepositoryQueries.Source.class);
        when(source.paths(head)).thenReturn(Arrays.asList("Route.java", "Gate.java", "Decoy.java"));
        when(source.read("Route.java", head)).thenReturn("class Route { Decoy gate;\n"
            + " void enter(Gate gate, String name) {\n  if (gate.accept(name)) return;\n"
            + "  if(false) this.gate.accept(name);\n }\n"
            + " private void disconnected(){ if(gate.accept(1)) return; }\n}");
        when(source.read("Gate.java", head)).thenReturn("class Gate {\n"
            + " boolean accept(int number) { return false; }"
            + " boolean accept(String name) { return true; } void ignored(){publish();}\n}\n"
            + "class Extra { boolean accept(String name) {return false;} }");
        PromptFilePayload file = new PromptFilePayload();
        file.setFilePath("Route.java");
        file.setDiffChunks(Collections.singletonList("@@ -2,0 +3,4 @@\n+  if (gate.accept(name)) return;\n"
            + "+  if(false) this.gate.accept(name);\n+ }\n+ private void disconnected(){ if(gate.accept(1)) return; }\n"));
        String evidence = new ReviewCallEvidence(new ReviewRepositoryQueries(context, new ChangeReviewFilter(),
            source, 10000, 3)).collect(Collections.singletonList(file));
        assertTrue(evidence.contains("return true"), evidence);
        assertFalse(evidence.contains("return false") || evidence.contains("publish"), evidence);
        verify(source, never()).read("Decoy.java", head);
    }

    @Test
    void malformedOrNonJavaDiffDoesNotCauseReads() {
        ReviewRepositoryQueries.Source source = mock(ReviewRepositoryQueries.Source.class);
        ReviewExecutionContext context = new ReviewExecutionContext();
        context.setSourceRef("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        PromptFilePayload file = new PromptFilePayload();
        file.setFilePath("Queue.java");
        file.setDiffChunks(Collections.singletonList("@@ -0,0 +1,2 @@\n+ if (!allowed()) return;\n"));
        String evidence = new ReviewCallEvidence(new ReviewRepositoryQueries(context, new ChangeReviewFilter(),
            source, 5000, 2)).collect(Collections.singletonList(file));
        assertTrue(evidence.isEmpty());
        verifyNoInteractions(source);
    }
}
