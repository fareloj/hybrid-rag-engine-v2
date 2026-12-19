package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.repository.DocumentRepository;
import com.ragv2.gateway.service.RagOrchestrator;
import com.sun.net.httpserver.HttpServer;
import org.h2.Driver;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.web.client.RestClient;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class HealthCountQueryTest {

    private static HttpServer startHealthyServer() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/health", exchange -> {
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
    void countReturnsAggregateNumberOfDocuments() {
        SimpleDriverDataSource dataSource = new SimpleDriverDataSource(
                new Driver(),
                "jdbc:h2:mem:health_count_query_test;DB_CLOSE_DELAY=-1",
                "sa",
                ""
        );
        try (Connection connection = dataSource.getConnection();
             Statement st = connection.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS documents (
                        doc_id VARCHAR(64) PRIMARY KEY,
                        filename VARCHAR(255) NOT NULL,
                        content_type VARCHAR(128),
                        size_bytes BIGINT NOT NULL,
                        status VARCHAR(32) NOT NULL,
                        chunk_count INT NOT NULL DEFAULT 0,
                        error_message TEXT,
                        created_at TIMESTAMP WITH TIME ZONE NOT NULL
                    )
                    """);
            st.execute("DELETE FROM documents");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        DocumentRepository repository = new DocumentRepository(JdbcClient.create(dataSource));
        assertThat(repository.count()).isZero();

        repository.insertProcessing("d1", "a.md", "text/markdown", 10L);
        repository.insertProcessing("d2", "b.md", "text/markdown", 20L);
        repository.insertProcessing("d3", "c.md", "text/markdown", 30L);
        assertThat(repository.count()).isEqualTo(3);

        repository.markReady("d1", 2);
        repository.markFailed("d2", "error");
        assertThat(repository.count()).isEqualTo(3);
        assertThat(repository.findAll()).hasSize(3);

        repository.deleteById("d2");
        assertThat(repository.count()).isEqualTo(2);
    }

    @Test
    void healthUsesCountInsteadOfLoadingAllDocuments() throws Exception {
        AtomicInteger countCalls = new AtomicInteger();
        DocumentRepository repository = new DocumentRepository(null) {
            @Override
            public int count() {
                countCalls.incrementAndGet();
                return 42;
            }

            @Override
            public List<Dtos.DocumentRecord> findAll() {
                throw new AssertionError("health must not load every document row");
            }
        };
        HttpServer aiServer = startHealthyServer();
        HttpServer rustServer = startHealthyServer();
        try {
            String aiUrl = "http://127.0.0.1:" + aiServer.getAddress().getPort();
            String rustUrl = "http://127.0.0.1:" + rustServer.getAddress().getPort();
            RagOrchestrator orchestrator = new RagOrchestrator(
                    new AppProperties(aiUrl, rustUrl, 800, 120, 20L * 1024 * 1024),
                    repository,
                    new AiPythonClient(RestClient.builder().baseUrl(aiUrl).build()),
                    new EngineRustClient(RestClient.builder().baseUrl(rustUrl).build())
            );

            Map<String, Object> health = orchestrator.health();

            assertThat(health.get("status")).isEqualTo("ok");
            @SuppressWarnings("unchecked")
            Map<String, Object> gateway = (Map<String, Object>) health.get("gateway");
            assertThat(gateway.get("documents_in_db")).isEqualTo(42);
            assertThat(countCalls.get()).isEqualTo(1);
        } finally {
            aiServer.stop(0);
            rustServer.stop(0);
        }
    }
}
