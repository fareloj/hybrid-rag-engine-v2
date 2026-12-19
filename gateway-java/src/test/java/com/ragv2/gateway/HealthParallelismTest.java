package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.repository.DocumentRepository;
import com.ragv2.gateway.service.RagOrchestrator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class HealthParallelismTest {

    private static HttpServer startHealthServer(CountDownLatch bothArrived, AtomicBoolean concurrencyDetected,
                                               AtomicInteger hits) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/health", exchange -> {
            hits.incrementAndGet();
            bothArrived.countDown();
            boolean overlapped;
            try {
                overlapped = bothArrived.await(1500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                overlapped = false;
            }
            if (!overlapped) {
                concurrencyDetected.set(false);
            }
            byte[] body = "{\"status\":\"ok\",\"api_key_configured\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        return server;
    }

    @Test
    void healthChecksBothUpstreamsConcurrently() throws Exception {
        CountDownLatch bothArrived = new CountDownLatch(2);
        AtomicBoolean concurrencyDetected = new AtomicBoolean(true);
        AtomicInteger aiHits = new AtomicInteger();
        AtomicInteger rustHits = new AtomicInteger();
        HttpServer aiServer = startHealthServer(bothArrived, concurrencyDetected, aiHits);
        HttpServer rustServer = startHealthServer(bothArrived, concurrencyDetected, rustHits);
        try {
            String aiUrl = "http://127.0.0.1:" + aiServer.getAddress().getPort();
            String rustUrl = "http://127.0.0.1:" + rustServer.getAddress().getPort();
            DocumentRepository repo = new DocumentRepository(null) {
                @Override
                public List<Dtos.DocumentRecord> findAll(String tenantId) {
                    return List.of();
                }
            };
            RagOrchestrator orchestrator = new RagOrchestrator(
                    new AppProperties(aiUrl, rustUrl, 800, 120, 20L * 1024 * 1024),
                    repo,
                    new AiPythonClient(RestClient.builder().baseUrl(aiUrl).build()),
                    new EngineRustClient(RestClient.builder().baseUrl(rustUrl).build())
            );

            Map<String, Object> health = orchestrator.health();

            assertThat(health.get("status")).isEqualTo("ok");
            assertThat(concurrencyDetected).isTrue();
            assertThat(aiHits.get()).isEqualTo(1);
            assertThat(rustHits.get()).isEqualTo(1);
        } finally {
            aiServer.stop(0);
            rustServer.stop(0);
        }
    }
}
