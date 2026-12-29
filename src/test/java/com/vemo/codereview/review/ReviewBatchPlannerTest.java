package com.vemo.codereview.review;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.vemo.codereview.common.config.AppProperties;
import com.vemo.codereview.common.exception.DomainException;
import com.vemo.codereview.review.model.ReviewCodeSnippet;
import com.vemo.codereview.review.service.ReviewContextBudgetService;
import com.vemo.codereview.review.model.ReviewExecutionBatch;
import com.vemo.codereview.review.model.ReviewSemanticUnit;
import com.vemo.codereview.review.service.ReviewBatchPlanner;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ReviewBatchPlannerTest {
    private final AppProperties properties = new AppProperties();
    private final ReviewBatchPlanner planner = new ReviewBatchPlanner(new ReviewContextBudgetService(properties));

    @Test
    void shouldKeepAllUnitsInOneInitialBatch() {
        List<ReviewSemanticUnit> units = units(9, false);

        List<ReviewExecutionBatch> batches = planner.plan(units, 8192);

        assertEquals(1, batches.size());
        assertEquals(9, batches.get(0).getUnits().size());
        assertEquals(keys(units), batches.stream().flatMap(batch -> batch.getUnits().stream())
            .map(ReviewSemanticUnit::getUnitKey).collect(Collectors.toList()));
    }

    @Test
    void shouldKeepSameFileUnitsInOneInitialBatch() {

        List<ReviewExecutionBatch> batches = planner.plan(units(7, true), 8192);

        assertEquals(1, batches.size());
        assertEquals(7, batches.get(0).getUnits().size());
        assertEquals(7, batches.stream().mapToInt(batch -> batch.getUnits().size()).sum());
    }

    @Test
    void shouldRejectInvalidModelOutputBudget() {
        for (Integer value : new Integer[] {null, 0, -1}) {
            DomainException exception = assertThrows(DomainException.class, () -> planner.plan(units(1, false), value));
            assertEquals("LLM_MAX_TOKENS_INVALID", exception.getCode());
        }
    }

    @Test
    void shouldPlanBeforeProviderRejectionUsingSeparateInputAndOutputBudgets() {
        properties.getReviewContext().setMaxBatchInputTokens(150);
        List<ReviewSemanticUnit> units = units(2, false);
        assertEquals(2, planner.plan(units, 8192).size());
        properties.getReviewContext().setMaxBatchInputTokens(24000);
        assertEquals(1, planner.plan(units, 8192).size());
        assertEquals(2, planner.plan(units, 1500).size());
    }

    @Test
    void shouldKeepAnInterfaceWithItsImplementationAndTest() {
        properties.getReviewContext().setMaxFiles(3);
        List<ReviewSemanticUnit> units = units(4, false);
        units.get(1).setFilePath("src/OrderService.java");
        units.get(2).setFilePath("test/OrderServiceImplTest.java");
        units.get(3).setFilePath("src/OrderServiceImpl.java");
        List<ReviewExecutionBatch> batches = planner.plan(units, 8192);
        assertEquals(2, batches.size());
        assertEquals(keys(units.subList(1, 4)), keys(batches.get(1).getUnits()));
    }

    @Test
    void shouldSplitOversizedFilesOnlyBetweenHunksAndPreserveOrder() {
        List<ReviewSemanticUnit> units = units(7, true);
        List<ReviewExecutionBatch> batches = planner.plan(units, 1500);
        assertEquals(4, batches.size());
        assertEquals(keys(units), batches.stream().flatMap(batch -> batch.getUnits().stream())
            .map(ReviewSemanticUnit::getUnitKey).collect(Collectors.toList()));
    }

    @Test
    void shouldOmitOversizedOptionalContextWithoutTrimmingTheHunk() {
        properties.getReviewContext().setMaxBatchInputTokens(100);
        List<ReviewSemanticUnit> units = units(1, false);
        ReviewCodeSnippet snippet = new ReviewCodeSnippet();
        snippet.setContent(String.join("", java.util.Collections.nCopies(1000, "方法")));
        units.get(0).getContextSnippets().add(snippet);
        ReviewExecutionBatch batch = planner.plan(units, 8192).get(0);
        assertTrue(batch.isContextOmitted());
        assertTrue(batch.getEstimatedInputTokens() <= 100);
        assertEquals("+change1", batch.getUnits().get(0).getDiff());
        assertEquals(1, units.get(0).getContextSnippets().size());
    }

    @Test
    void shouldPreferTheChangedCalleeWithMoreDistinctCallsWhenOnlyTwoFilesFit() {
        properties.getReviewContext().setMaxFiles(2);
        List<ReviewSemanticUnit> units = units(4, false);
        units.get(0).setFilePath("src/Store.java");
        units.get(1).setFilePath("src/Other.java");
        units.get(2).setFilePath("src/Log.java");
        units.get(3).setFilePath("src/Worker.java");
        units.get(3).setDiff("@@ -0,0 +1,3 @@\n+log.info();\n+store.load();\n+store.update();\n");
        List<ReviewExecutionBatch> batches = planner.plan(units, 8192);
        assertEquals(2, batches.size());
        assertTrue(batches.stream().anyMatch(batch -> batch.getFilePaths().contains("src/Worker.java")
            && batch.getFilePaths().contains("src/Store.java")));
        assertEquals(4, batches.stream().mapToInt(batch -> batch.getUnits().size()).sum());
    }

    @Test
    void shouldKeepSingleUnitIntact() {
        ReviewSemanticUnit unit = new ReviewSemanticUnit();
        unit.setUnitKey("large");
        unit.setFilePath("src/Large.java");
        unit.setDiff("0123456789abcdef");
        ReviewCodeSnippet snippet = new ReviewCodeSnippet();
        snippet.setContent("context");
        unit.getContextSnippets().add(snippet);

        List<ReviewSemanticUnit> units = new ArrayList<ReviewSemanticUnit>();
        units.add(unit);
        List<ReviewExecutionBatch> batches = planner.plan(units, 8192);

        ReviewSemanticUnit planned = batches.get(0).getUnits().get(0);
        assertEquals("0123456789abcdef", planned.getDiff());
        assertEquals("context", planned.getContextSnippets().get(0).getContent());
        assertTrue(!batches.get(0).isContextOmitted());
    }

    private List<ReviewSemanticUnit> units(int count, boolean sameFile) {
        List<ReviewSemanticUnit> units = new ArrayList<ReviewSemanticUnit>();
        for (int index = 1; index <= count; index++) {
            ReviewSemanticUnit unit = new ReviewSemanticUnit();
            unit.setUnitKey("u" + index);
            unit.setFilePath(sameFile ? "src/A.java" : "src/A" + index + ".java");
            unit.setDiff("+change" + index);
            units.add(unit);
        }
        return units;
    }

    private List<String> keys(List<ReviewSemanticUnit> units) {
        return units.stream().map(ReviewSemanticUnit::getUnitKey).collect(Collectors.toList());
    }
}
