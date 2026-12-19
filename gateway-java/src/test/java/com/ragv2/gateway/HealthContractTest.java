package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.controller.ApiController;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.repository.DocumentRepository;
import com.ragv2.gateway.service.RagOrchestrator;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HealthContractTest {
    private MockWebServer aiServer;
    private MockWebServer rustServer;

    @AfterEach
    void tearDown() throws Exception {
        if (aiServer != null) {
            aiServer.shutdown();
        }
        if (rustServer != null) {
            rustServer.shutdown();
        }
    }

    private RagOrchestrator orchestratorFor(String aiUrl, String rustUrl) {
        DocumentRepository repository = new DocumentRepository(null) {
            @Override
            public List<Dtos.DocumentRecord> findAll(String tenantId) {
                return List.of();
            }
        };
        AppProperties props = new AppProperties(aiUrl, rustUrl, 800, 120, 20L * 1024 * 1024);
        return new RagOrchestrator(
                props,
                repository,
                new AiPythonClient(RestClient.builder().baseUrl(aiUrl).build()),
                new EngineRustClient(RestClient.builder().baseUrl(rustUrl).build())
        );
    }

    @Test
    void reportsOkAnd200WhenDependenciesAreHealthy() throws Exception {
        aiServer = new MockWebServer();
        rustServer = new MockWebServer();
        aiServer.start();
        rustServer.start();
        aiServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("{\"status\":\"ok\",\"api_key_configured\":true}"));
        rustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("{\"status\":\"ok\",\"document_count\":0,\"chunk_count\":0,\"embedding_dim\":null}"));
        RagOrchestrator orchestrator = orchestratorFor(
                aiServer.url("/").toString(),
                rustServer.url("/").toString()
        );
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new ApiController(orchestrator)).build();

        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));
    }

    @Test
    void reportsDegradedAnd503WhenDependencyIsUnreachable() throws Exception {
        aiServer = new MockWebServer();
        rustServer = new MockWebServer();
        aiServer.start();
        rustServer.start();
        String aiUrl = aiServer.url("/").toString();
        String rustUrl = rustServer.url("/").toString();
        aiServer.shutdown();
        aiServer = null;
        rustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("{\"status\":\"ok\",\"document_count\":0,\"chunk_count\":0,\"embedding_dim\":null}"));
        RagOrchestrator orchestrator = orchestratorFor(aiUrl, rustUrl);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new ApiController(orchestrator)).build();

        mockMvc.perform(get("/api/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("degraded"))
                .andExpect(jsonPath("$.ai_python.status").value("unreachable"))
                .andExpect(jsonPath("$.engine_rust.status").value("ok"));
    }
}
