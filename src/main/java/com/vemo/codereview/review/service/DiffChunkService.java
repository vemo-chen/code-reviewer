package com.vemo.codereview.review.service;

import java.util.Collections;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class DiffChunkService {

    public List<String> chunk(String diff) {
        if (diff == null || diff.isEmpty()) {
            return Collections.emptyList();
        }
        return Collections.singletonList(diff);
    }
}
