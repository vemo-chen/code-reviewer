package com.vemo.codereview.review.engine;

import com.vemo.codereview.common.model.ReviewEngine;

/** The worker retains ownership of the claim, MR validation, persistence and publication. */
public interface ReviewEngineExecutor {
    ReviewEngine version();

    ReviewChangeSource changes();

    ReviewEngineOutput execute(ReviewEngineInput input);
}
