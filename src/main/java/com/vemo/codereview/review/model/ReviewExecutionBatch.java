package com.vemo.codereview.review.model;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import lombok.Getter;

@Getter
public class ReviewExecutionBatch {
    private final List<ReviewSemanticUnit> units = new ArrayList<>();
    private final Set<String> filePaths = new LinkedHashSet<>();
    private final Set<ReviewCodeSnippet> includedSnippets = new HashSet<>();
    private boolean contextOmitted;
    private int estimatedInputTokens;
    private int estimatedOutputTokens;

    public void add(ReviewSemanticUnit unit) {
        estimatedInputTokens += additionalInputTokens(unit);
        estimatedOutputTokens += additionalOutputTokens(unit);
        units.add(unit);
        filePaths.add(unit.getFilePath());
        if (!contextOmitted) {
            includedSnippets.addAll(unit.getContextSnippets());
            includedSnippets.addAll(unit.getOldSnippets());
            includedSnippets.addAll(unit.getRelatedSnippets());
        }
    }

    public int additionalInputTokens(ReviewSemanticUnit unit) {
        int input = tokens(unit.getDiff()) + 12;
        if (!filePaths.contains(unit.getFilePath())) input += tokens(unit.getFilePath()) + 64;
        if (contextOmitted) return input;
        return input + snippetTokens(unit.getContextSnippets()) + snippetTokens(unit.getOldSnippets())
            + snippetTokens(unit.getRelatedSnippets());
    }

    private int snippetTokens(List<ReviewCodeSnippet> snippets) {
        int result = 0;
        for (ReviewCodeSnippet snippet : snippets) {
            if (!includedSnippets.contains(snippet)) result += tokens(snippet.getContent()) + 24;
        }
        return result;
    }

    public int additionalOutputTokens(ReviewSemanticUnit unit) {
        return filePaths.contains(unit.getFilePath()) ? 100 : 600;
    }

    // A model-independent packing estimate. The executor also measures actual serialized bytes.
    private int tokens(String value) {
        return value == null ? 0 : (value.getBytes(StandardCharsets.UTF_8).length + 2) / 3;
    }

    public boolean isEmpty() {
        return units.isEmpty();
    }

    public ReviewExecutionBatch withoutContext() {
        ReviewExecutionBatch result = new ReviewExecutionBatch();
        result.contextOmitted = true;
        units.forEach(result::add);
        return result;
    }

    public Split splitHalf() {
        if (units.size() <= 1) {
            throw new IllegalStateException("Cannot split a batch with fewer than two units");
        }
        int middle = units.size() / 2;
        ReviewExecutionBatch left = new ReviewExecutionBatch();
        ReviewExecutionBatch right = new ReviewExecutionBatch();
        for (int index = 0; index < units.size(); index++) {
            (index < middle ? left : right).add(units.get(index));
        }
        return new Split(left, right);
    }

    @Getter
    public static class Split {
        private final ReviewExecutionBatch left;
        private final ReviewExecutionBatch right;
        public Split(ReviewExecutionBatch left, ReviewExecutionBatch right) {
            this.left = left;
            this.right = right;
        }
    }
}
