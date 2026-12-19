package com.ragv2.gateway.service;

import com.ragv2.gateway.controller.RateLimitService;
import com.ragv2.gateway.model.Dtos;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Locale;

@Component
public class GatewayMetrics {
    private final MeterRegistry registry;
    private final ObjectProvider<IngestJobService> jobServiceProvider;

    public GatewayMetrics(MeterRegistry registry, ObjectProvider<IngestJobService> jobServiceProvider) {
        this.registry = registry;
        this.jobServiceProvider = jobServiceProvider;
        Gauge.builder("rag.ingest.jobs.queued", this::queuedCount)
                .description("Queued async ingest jobs")
                .register(registry);
        Gauge.builder("rag.ingest.jobs.running", this::runningCount)
                .description("Running async ingest jobs")
                .register(registry);
    }

    private double queuedCount() {
        try {
            IngestJobService service = jobServiceProvider == null ? null : jobServiceProvider.getIfAvailable();
            return service == null ? 0.0 : service.queuedCount();
        } catch (RuntimeException ex) {
            return 0.0;
        }
    }

    private double runningCount() {
        try {
            IngestJobService service = jobServiceProvider == null ? null : jobServiceProvider.getIfAvailable();
            return service == null ? 0.0 : service.runningCount();
        } catch (RuntimeException ex) {
            return 0.0;
        }
    }

    public void recordIngestOutcome(boolean success, Dtos.IngestTimings timings, long measuredTotalMs) {
        Counter.builder("rag.ingest.requests")
                .tag("outcome", success ? "success" : "failure")
                .register(registry)
                .increment();
        if (success && timings != null) {
            recordStage("parse", timings.parse());
            recordStage("chunk", timings.chunk());
            recordStage("embed", timings.embed());
            recordStage("index", timings.index());
            recordStage("total", timings.total());
        } else {
            recordStage("total", measuredTotalMs);
        }
    }

    public void recordQueryStages(Long embedMs, Long searchMs, Long generateMs) {
        if (embedMs != null) {
            recordQueryStage("embed", embedMs);
        }
        if (searchMs != null) {
            recordQueryStage("search", searchMs);
        }
        if (generateMs != null) {
            recordQueryStage("generate", generateMs);
        }
    }

    public void recordUpstreamFailure(String service) {
        if (service == null || service.isBlank()) {
            return;
        }
        Counter.builder("rag.upstream.failures")
                .tag("service", service)
                .register(registry)
                .increment();
    }

    public void recordRateLimitRejection(RateLimitService.Category category) {
        if (category == null) {
            return;
        }
        Counter.builder("rag.rate.limit.rejections")
                .tag("category", category.name().toLowerCase(Locale.ROOT))
                .register(registry)
                .increment();
    }

    public void recordJobOutcome(String status) {
        if (status == null || status.isBlank()) {
            return;
        }
        Counter.builder("rag.ingest.jobs")
                .tag("outcome", status)
                .register(registry)
                .increment();
    }

    private void recordStage(String stage, long durationMs) {
        Timer.builder("rag.ingest.stage")
                .tag("stage", stage)
                .register(registry)
                .record(Duration.ofMillis(Math.max(0L, durationMs)));
    }

    private void recordQueryStage(String stage, long durationMs) {
        Timer.builder("rag.query.stage")
                .tag("stage", stage)
                .register(registry)
                .record(Duration.ofMillis(Math.max(0L, durationMs)));
    }
}
