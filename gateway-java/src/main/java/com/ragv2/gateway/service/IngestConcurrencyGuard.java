package com.ragv2.gateway.service;

import com.ragv2.gateway.config.LimitsProperties;
import org.springframework.stereotype.Service;

import java.util.concurrent.Semaphore;

@Service
public class IngestConcurrencyGuard {
    private final Semaphore semaphore;

    public IngestConcurrencyGuard(LimitsProperties limits) {
        int permits = Math.max(1, limits.maxConcurrentIngests());
        this.semaphore = new Semaphore(permits, true);
    }

    public boolean tryAcquire() {
        return semaphore.tryAcquire();
    }

    public void acquire() throws InterruptedException {
        semaphore.acquire();
    }

    public void release() {
        semaphore.release();
    }
}
