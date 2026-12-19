package com.ragv2.gateway.controller;

import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.service.GatewayMetrics;

/**
 * Exactly-once sync-ingest outcome recording for one request. The public
 * entry point wraps the whole flow (validation/preparation plus the inner
 * ingest); the first of {@link #success} / {@link #failure} wins and later
 * calls are no-ops, so inner and outer handlers can never double count.
 * Confined to a single request thread.
 */
final class IngestOutcomeRecorder {
    private final GatewayMetrics metrics;
    private final long startNanos;
    private boolean recorded;

    IngestOutcomeRecorder(GatewayMetrics metrics) {
        this.metrics = metrics;
        this.startNanos = System.nanoTime();
    }

    void success(Dtos.IngestTimings timings) {
        record(true, timings);
    }

    void failure() {
        record(false, null);
    }

    private void record(boolean success, Dtos.IngestTimings timings) {
        if (recorded) {
            return;
        }
        recorded = true;
        if (metrics != null) {
            long measuredTotalMs = (System.nanoTime() - startNanos) / 1_000_000L;
            metrics.recordIngestOutcome(success, timings, measuredTotalMs);
        }
    }
}
