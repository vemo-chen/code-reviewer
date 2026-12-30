package com.vemo.codereview.review.engine.v1;

import com.vemo.codereview.common.exception.DomainException;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

@Service("v1ReviewBatchPlanner")
class ReviewBatchPlanner {
    public List<ReviewExecutionBatch> plan(List<ReviewSemanticUnit> units, Integer maxOutputTokens) {
        if (maxOutputTokens == null || maxOutputTokens <= 0) {
            throw new DomainException("LLM_MAX_TOKENS_INVALID", "Model maxTokens must be positive");
        }
        List<ReviewExecutionBatch> result = new ArrayList<ReviewExecutionBatch>();
        if (units == null) return result;
        ReviewExecutionBatch batch = new ReviewExecutionBatch();
        for (ReviewSemanticUnit original : units) {
            batch.add(original);
        }
        if (!batch.isEmpty()) result.add(batch);
        return result;
    }
}
