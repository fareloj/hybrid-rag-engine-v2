package com.ragv2.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.controller.RateLimitService;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.service.GatewayMetrics;
import com.ragv2.gateway.service.IngestJobService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GatewayMetricsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @SuppressWarnings("unchecked")
    private static ObjectProvider<IngestJobService> providerOf(IngestJobService service) {
        ObjectProvider<IngestJobService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(service);
        when(provider.getIfAvailable(org.mockito.ArgumentMatchers.<Supplier<IngestJobService>>any()))
                .thenAnswer(invocation -> {
                    Supplier<IngestJobService> fallback = invocation.getArgument(0);
                    return service != null ? service : fallback.get();
                });
        return provider;
    }

    private static IngestJobService jobServiceStub(AtomicInteger queued, AtomicInteger running) {
        IngestJobService service = mock(IngestJobService.class);
        when(service.queuedCount()).thenAnswer(invocation -> queued.get());
        when(service.runningCount()).thenAnswer(invocation -> running.get());
        return service;
    }

    private static double counter(MeterRegistry registry, String name, String tagKey, String tagValue) {
        var counter = registry.find(name).tag(tagKey, tagValue).counter();
        return counter == null ? 0.0 : counter.count();
    }

    @Test
    void successfulIngestRecordsAllStagesAndCounter() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry, providerOf(null));

        metrics.recordIngestOutcome(true, new Dtos.IngestTimings(10, 20, 30, 40, 105), 999);

        assertThat(counter(registry, "rag.ingest.requests", "outcome", "success")).isEqualTo(1.0);
        assertThat(counter(registry, "rag.ingest.requests", "outcome", "failure")).isEqualTo(0.0);
        assertThat(registry.find("rag.ingest.stage").tag("stage", "parse").timer().count()).isEqualTo(1);
        assertThat(registry.find("rag.ingest.stage").tag("stage", "parse").timer()
                .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(10.0);
        assertThat(registry.find("rag.ingest.stage").tag("stage", "chunk").timer()
                .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(20.0);
        assertThat(registry.find("rag.ingest.stage").tag("stage", "embed").timer()
                .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(30.0);
        assertThat(registry.find("rag.ingest.stage").tag("stage", "index").timer()
                .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(40.0);
        assertThat(registry.find("rag.ingest.stage").tag("stage", "total").timer()
                .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(105.0);
    }

    @Test
    void failedIngestRecordsOnlyTotalStageFromMeasuredDuration() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry, providerOf(null));

        metrics.recordIngestOutcome(false, new Dtos.IngestTimings(10, 20, 30, 40, 105), 42);

        assertThat(counter(registry, "rag.ingest.requests", "outcome", "failure")).isEqualTo(1.0);
        assertThat(registry.find("rag.ingest.stage").tag("stage", "parse").timer()).isNull();
        assertThat(registry.find("rag.ingest.stage").tag("stage", "total").timer()
                .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(42.0);
    }

    @Test
    void successfulIngestWithoutTimingsRecordsOnlyMeasuredTotal() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry, providerOf(null));

        metrics.recordIngestOutcome(true, null, 7);

        assertThat(counter(registry, "rag.ingest.requests", "outcome", "success")).isEqualTo(1.0);
        assertThat(registry.find("rag.ingest.stage").tag("stage", "embed").timer()).isNull();
        assertThat(registry.find("rag.ingest.stage").tag("stage", "total").timer()
                .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(7.0);
    }

    @Test
    void queryStagesRecordOnlyNonNullValues() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry, providerOf(null));

        metrics.recordQueryStages(5L, null, 15L);
        metrics.recordQueryStages(null, null, null);

        assertThat(registry.find("rag.query.stage").tag("stage", "embed").timer().count()).isEqualTo(1);
        assertThat(registry.find("rag.query.stage").tag("stage", "search").timer()).isNull();
        assertThat(registry.find("rag.query.stage").tag("stage", "generate").timer().count()).isEqualTo(1);
        assertThat(registry.find("rag.query.stage").tag("stage", "generate").timer()
                .totalTime(TimeUnit.MILLISECONDS)).isEqualTo(15.0);
    }

    @Test
    void upstreamJobAndRateLimitCountersUsePinnedTags() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry, providerOf(null));

        metrics.recordUpstreamFailure("ai-python");
        metrics.recordUpstreamFailure("engine-rust");
        metrics.recordUpstreamFailure("ai-python");
        metrics.recordJobOutcome("succeeded");
        metrics.recordJobOutcome("failed");
        metrics.recordRateLimitRejection(RateLimitService.Category.QUERY);
        metrics.recordRateLimitRejection(RateLimitService.Category.AUTH_FAILURE);

        assertThat(counter(registry, "rag.upstream.failures", "service", "ai-python")).isEqualTo(2.0);
        assertThat(counter(registry, "rag.upstream.failures", "service", "engine-rust")).isEqualTo(1.0);
        assertThat(counter(registry, "rag.ingest.jobs", "outcome", "succeeded")).isEqualTo(1.0);
        assertThat(counter(registry, "rag.ingest.jobs", "outcome", "failed")).isEqualTo(1.0);
        assertThat(counter(registry, "rag.rate.limit.rejections", "category", "query")).isEqualTo(1.0);
        assertThat(counter(registry, "rag.rate.limit.rejections", "category", "auth_failure")).isEqualTo(1.0);
        assertThat(counter(registry, "rag.rate.limit.rejections", "category", "ingest")).isEqualTo(0.0);
    }

    @Test
    void gaugesReflectLiveJobCountsAndDefaultToZeroWithoutService() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AtomicInteger queued = new AtomicInteger(3);
        AtomicInteger running = new AtomicInteger(1);
        GatewayMetrics metrics = new GatewayMetrics(registry, providerOf(jobServiceStub(queued, running)));

        assertThat(registry.get("rag.ingest.jobs.queued").gauge().value()).isEqualTo(3.0);
        assertThat(registry.get("rag.ingest.jobs.running").gauge().value()).isEqualTo(1.0);
        queued.set(9);
        assertThat(registry.get("rag.ingest.jobs.queued").gauge().value()).isEqualTo(9.0);
        metrics.recordJobOutcome("succeeded");

        SimpleMeterRegistry emptyRegistry = new SimpleMeterRegistry();
        new GatewayMetrics(emptyRegistry, providerOf(null));
        assertThat(emptyRegistry.get("rag.ingest.jobs.queued").gauge().value()).isEqualTo(0.0);
        assertThat(emptyRegistry.get("rag.ingest.jobs.running").gauge().value()).isEqualTo(0.0);
    }

    @Test
    void rateLimitRejectionCountsOnlyDeniedConsumptions() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry, providerOf(null));
        LimitsProperties limits = new LimitsProperties(4000, 65536, 22020096, 100, 1, 1, 1, 1);
        RateLimitService service = new RateLimitService(limits, MAPPER, System::nanoTime, metrics);

        // Allowed consumptions (including an allowed AUTH_FAILURE/401 attempt) never count.
        assertThat(service.tryConsume(RateLimitService.Category.QUERY, "client").allowed()).isTrue();
        assertThat(service.tryConsume(RateLimitService.Category.AUTH_FAILURE, "client").allowed()).isTrue();
        assertThat(counter(registry, "rag.rate.limit.rejections", "category", "query")).isEqualTo(0.0);
        assertThat(counter(registry, "rag.rate.limit.rejections", "category", "auth_failure")).isEqualTo(0.0);

        assertThat(service.tryConsume(RateLimitService.Category.QUERY, "client").allowed()).isFalse();
        assertThat(service.tryConsume(RateLimitService.Category.AUTH_FAILURE, "client").allowed()).isFalse();
        assertThat(counter(registry, "rag.rate.limit.rejections", "category", "query")).isEqualTo(1.0);
        assertThat(counter(registry, "rag.rate.limit.rejections", "category", "auth_failure")).isEqualTo(1.0);
    }

    @Test
    void clientErrorPathsRecordUpstreamFailures() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry, providerOf(null));

        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(500).setBody("{\"detail\":\"boom\"}"));
            AiPythonClient aiClient = new AiPythonClient(
                    RestClient.builder().baseUrl(server.url("/").toString()).build(), metrics);
            assertThatThrownBy(() -> aiClient.embed(List.of("hello")))
                    .isInstanceOf(com.ragv2.gateway.model.UpstreamServiceException.class);
        }
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(503).setBody("{\"detail\":\"down\"}"));
            EngineRustClient rustClient = new EngineRustClient(
                    RestClient.builder().baseUrl(server.url("/").toString()).build(), metrics);
            assertThatThrownBy(() -> rustClient.search(
                    new Dtos.SearchRequest("default", "q", null, 5, "bm25", null)))
                    .isInstanceOf(com.ragv2.gateway.model.UpstreamServiceException.class);
        }

        assertThat(counter(registry, "rag.upstream.failures", "service", "ai-python")).isEqualTo(1.0);
        assertThat(counter(registry, "rag.upstream.failures", "service", "engine-rust")).isEqualTo(1.0);
    }
}
