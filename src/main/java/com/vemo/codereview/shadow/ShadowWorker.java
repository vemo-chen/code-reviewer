package com.vemo.codereview.shadow;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;
import org.springframework.stereotype.Service;

/** The shadow scheduler never uses the formal executor or the report scheduler. */
@Service
@Slf4j
@ConditionalOnProperty(prefix = "code-reviewer.shadow", name = {"enabled", "worker-enabled"}, havingValue = "true")
class ShadowWorker implements SmartInitializingSingleton {
    private final ShadowScanner scanner;
    private final ShadowQueue queue;
    private final int workers;
    private final long scanMs;
    private final ScheduledThreadPoolExecutor pool;

    ShadowWorker(ShadowScanner scanner, ShadowQueue queue,
                 @Value("${code-reviewer.shadow.worker-count:1}") int count,
                 @Value("${code-reviewer.shadow.scan-interval-ms:15000}") long interval) {
        this.scanner = scanner;
        this.queue = queue;
        workers = Math.max(1, Math.min(4, count));
        scanMs = Math.max(1000L, interval);
        pool = new ScheduledThreadPoolExecutor(workers + 2, new CustomizableThreadFactory("shadow-review-"));
        pool.setRemoveOnCancelPolicy(true);
    }

    @Override
    public void afterSingletonsInstantiated() {
        pool.scheduleWithFixedDelay(() -> safely(scanner::scan), 0, scanMs, TimeUnit.MILLISECONDS);
        for (int i = 0; i < workers; i++) {
            pool.scheduleWithFixedDelay(() -> safely(this::consume), 0, 1, TimeUnit.SECONDS);
        }
        log.info("Shadow worker started with {} consumers, scan interval {} ms", workers, scanMs);
    }

    private void consume() {
        ShadowQueue.Claim claim = queue.claim();
        if (claim == null) return;
        ScheduledFuture<?> heartbeat = pool.scheduleWithFixedDelay(
            () -> safely(() -> queue.renew(claim)), 30, 30, TimeUnit.SECONDS);
        try {
            queue.execute(claim);
        } finally {
            heartbeat.cancel(false);
        }
    }

    private void safely(Runnable work) {
        try {
            work.run();
        } catch (RuntimeException ex) {
            log.warn("Shadow worker iteration failed ({})", ex.getClass().getSimpleName());
        }
    }

    @PreDestroy
    public void shutdown() {
        pool.shutdownNow();
    }
}
