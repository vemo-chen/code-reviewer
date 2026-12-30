package com.vemo.codereview.review.engine.v1;

import java.util.ArrayList;
import java.util.List;
import lombok.Getter;

@Getter
class ReviewExecutionBatch {
    private final List<ReviewSemanticUnit> units = new ArrayList<>();

    public void add(ReviewSemanticUnit unit) {
        units.add(unit);
    }

    public boolean isEmpty() {
        return units.isEmpty();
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
