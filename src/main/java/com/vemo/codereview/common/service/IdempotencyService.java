package com.vemo.codereview.common.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.vemo.codereview.review.entity.CodeReviewEventEntity;
import com.vemo.codereview.review.mapper.ReviewEventStoreMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
public class IdempotencyService {

    private final ReviewEventStoreMapper events;

    // Check legacy keys only within this project. The unique index arbitrates concurrent inserts.
    public boolean insertPushIfAbsent(CodeReviewEventEntity event, String legacyKey) {
        if (events.selectCount(new QueryWrapper<CodeReviewEventEntity>()
            .eq("project_id", event.getProjectId())
            .in("idempotent_key", legacyKey, event.getIdempotentKey())) > 0) {
            return false;
        }
        try {
            events.insert(event);
            return true;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }
}
