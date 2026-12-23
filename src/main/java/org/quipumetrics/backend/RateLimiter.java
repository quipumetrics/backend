package org.quipumetrics.backend;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Counts submissions per key over one 30 minute cycle. The ceilings are high
 * because one host may run many instances with many plugins under one
 * serverUUID, and many hosts may share one address.
 */
@Component
class RateLimiter {

    static final int PER_SERVER = 1_000;
    static final int PER_ADDRESS = 5_000;

    // Memory only, so source addresses never reach the disk.
    private final Map<String, Integer> counts = new ConcurrentHashMap<>();

    boolean allow(String key, int limit) {
        return counts.merge(key, 1, Integer::sum) <= limit;
    }

    @Scheduled(fixedRate = 30, timeUnit = TimeUnit.MINUTES)
    void reset() {
        counts.clear();
    }
}
