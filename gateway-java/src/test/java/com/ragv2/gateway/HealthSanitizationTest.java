package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.controller.ApiController;
import com.ragv2.gateway.controller.HealthController;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.repository.DocumentRepository;
import com.ragv2.gateway.service.RagOrchestrator;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HealthSanitizationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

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
            public int countAll() {
                return 5;
            }

            @Override
            public List<Dtos.DocumentRecord> findAll(String tenantId) {
                throw new AssertionError("health must not load every document row");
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
    void orchestratorHealthKeepsOnlySanitizedFields() throws Exception {
        aiServer = new MockWebServer();
        rustServer = new MockWebServer();
        aiServer.start();
        rustServer.start();
        aiServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {
                          "status":"ok",
                          "api_key_configured":true,
                          "llm_api_key_configured":true,
                          "embedding_api_key_configured":false,
                          "mode":"demo",
                          "embedding_mode":"ollama",
                          "generation_mode":"demo",
                          "text_model":"secret-text-model",
                          "embedding_model":"secret-embedding-model",
                          "embedding_url":"http://10.1.2.3:9999/secret",
                          "chat_url":"http://10.1.2.3:8888/secret",
                          "ollama_base_url":"http://10.1.2.3:11434/secret",
                          "api_key":"secret-api-key",
                          "error":"raw upstream stack trace"
                        }
                        """));
        rustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {
                          "status":"ok",
                          "document_count":3,
                          "chunk_count":7,
                          "embedding_dim":384,
                          "error":"raw rust error",
                          "data_path":"/data/index.json"
                        }
                        """));

        RagOrchestrator orchestrator = orchestratorFor(aiServer.url("/").toString(), rustServer.url("/").toString());
        Map<String, Object> health = orchestrator.health();
        String json = MAPPER.writeValueAsString(health);
        JsonNode node = MAPPER.readTree(json);

        assertThat(health.get("status")).isEqualTo("ok");
        assertThat(node.path("gateway").fieldNames()).toIterable()
                .containsExactlyInAnyOrder("status", "documents_in_db");
        assertThat(node.path("gateway").path("documents_in_db").asInt()).isEqualTo(5);

        assertThat(node.path("ai_python").fieldNames()).toIterable()
                .containsExactlyInAnyOrder(
                        "status",
                        "api_key_configured",
                        "llm_api_key_configured",
                        "embedding_api_key_configured",
                        "mode",
                        "embedding_mode",
                        "generation_mode"
                );
        assertThat(node.path("ai_python").path("status").asText()).isEqualTo("ok");
        assertThat(node.path("ai_python").path("api_key_configured").asBoolean()).isTrue();
        assertThat(node.path("ai_python").path("llm_api_key_configured").asBoolean()).isTrue();
        assertThat(node.path("ai_python").path("embedding_api_key_configured").asBoolean()).isFalse();
        assertThat(node.path("ai_python").path("mode").asText()).isEqualTo("demo");
        assertThat(node.path("ai_python").path("embedding_mode").asText()).isEqualTo("ollama");
        assertThat(node.path("ai_python").path("generation_mode").asText()).isEqualTo("demo");

        assertThat(node.path("engine_rust").fieldNames()).toIterable()
                .containsExactlyInAnyOrder("status", "document_count", "chunk_count", "embedding_dim");
        assertThat(node.path("engine_rust").path("status").asText()).isEqualTo("ok");
        assertThat(node.path("engine_rust").path("document_count").asInt()).isEqualTo(3);
        assertThat(node.path("engine_rust").path("chunk_count").asInt()).isEqualTo(7);
        assertThat(node.path("engine_rust").path("embedding_dim").asInt()).isEqualTo(384);

        assertThat(json)
                .doesNotContain("secret-text-model")
                .doesNotContain("secret-embedding-model")
                .doesNotContain("secret-api-key")
                .doesNotContain("10.1.2.3")
                .doesNotContain("11434")
                .doesNotContain("ollama_base_url")
                .doesNotContain("raw upstream stack trace")
                .doesNotContain("raw rust error")
                .doesNotContain("index.json");
    }

    @Test
    void unreachableUpstreamHealthHidesRawErrorAndKeepsShape() throws Exception {
        aiServer = new MockWebServer();
        rustServer = new MockWebServer();
        aiServer.start();
        rustServer.start();
        String aiUrl = aiServer.url("/").toString();
        aiServer.shutdown();
        aiServer = null;
        rustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"status":"ok","document_count":1,"chunk_count":2,"embedding_dim":384,"error":"raw secret error"}
                        """));

        RagOrchestrator orchestrator = orchestratorFor(aiUrl, rustServer.url("/").toString());
        Map<String, Object> health = orchestrator.health();
        String json = MAPPER.writeValueAsString(health);
        JsonNode node = MAPPER.readTree(json);

        assertThat(health.get("status")).isEqualTo("degraded");
        assertThat(node.path("ai_python").fieldNames()).toIterable()
                .containsExactlyInAnyOrder(
                        "status",
                        "api_key_configured",
                        "llm_api_key_configured",
                        "embedding_api_key_configured",
                        "mode",
                        "embedding_mode",
                        "generation_mode"
                );
        assertThat(node.path("ai_python").path("status").asText()).isEqualTo("unreachable");
        assertThat(node.path("ai_python").path("api_key_configured").asBoolean()).isFalse();
        assertThat(node.path("ai_python").path("llm_api_key_configured").asBoolean()).isFalse();
        assertThat(node.path("ai_python").path("embedding_api_key_configured").asBoolean()).isFalse();
        assertThat(node.path("ai_python").has("mode")).isTrue();
        assertThat(node.path("ai_python").path("mode").isNull()).isTrue();
        assertThat(node.path("ai_python").has("embedding_mode")).isTrue();
        assertThat(node.path("ai_python").path("embedding_mode").isNull()).isTrue();
        assertThat(node.path("ai_python").has("generation_mode")).isTrue();
        assertThat(node.path("ai_python").path("generation_mode").isNull()).isTrue();
        assertThat(node.path("engine_rust").path("status").asText()).isEqualTo("ok");
        assertThat(json)
                .doesNotContain("error")
                .doesNotContain("Connection refused")
                .doesNotContain(aiUrl)
                .doesNotContain("raw secret error");
    }

    @Test
    void apiHealthEndpointReturnsSanitizedBodyWith200WhenHealthy() throws Exception {
        aiServer = new MockWebServer();
        rustServer = new MockWebServer();
        aiServer.start();
        rustServer.start();
        aiServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"status":"ok","api_key_configured":false,"mode":"demo","embedding_url":"http://internal-ai:8001"}
                        """));
        rustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"status":"ok","document_count":0,"chunk_count":0,"embedding_dim":null,"error":"internal"}
                        """));
        RagOrchestrator orchestrator = orchestratorFor(aiServer.url("/").toString(), rustServer.url("/").toString());
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new ApiController(orchestrator)).build();

        MvcResult result = mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        JsonNode node = MAPPER.readTree(body);
        assertThat(node.path("status").asText()).isEqualTo("ok");
        assertThat(node.path("ai_python").path("mode").asText()).isEqualTo("demo");
        assertThat(node.path("ai_python").path("api_key_configured").asBoolean()).isFalse();
        assertThat(node.path("ai_python").path("llm_api_key_configured").asBoolean()).isFalse();
        assertThat(node.path("ai_python").path("embedding_api_key_configured").asBoolean()).isFalse();
        assertThat(node.path("ai_python").has("embedding_url")).isFalse();
        assertThat(node.path("engine_rust").has("error")).isFalse();
        assertThat(body).doesNotContain("internal-ai").doesNotContain("internal");
    }

    @Test
    void apiHealthEndpointExposesEmbeddingAndGenerationModesSafely() throws Exception {
        aiServer = new MockWebServer();
        rustServer = new MockWebServer();
        aiServer.start();
        rustServer.start();
        aiServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {
                          "status":"ok",
                          "api_key_configured":true,
                          "llm_api_key_configured":true,
                          "embedding_api_key_configured":false,
                          "mode":"demo",
                          "embedding_mode":"ollama",
                          "generation_mode":"demo",
                          "embedding_model":"secret-embedding-model",
                          "text_model":"secret-text-model",
                          "embedding_url":"http://internal-ai:8001",
                          "ollama_base_url":"http://internal-ollama:11434",
                          "api_key":"secret-api-key",
                          "error":"raw upstream stack trace"
                        }
                        """));
        rustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"status":"ok","document_count":2,"chunk_count":4,"embedding_dim":384,"error":"raw rust error"}
                        """));
        RagOrchestrator orchestrator = orchestratorFor(aiServer.url("/").toString(), rustServer.url("/").toString());
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new ApiController(orchestrator)).build();

        MvcResult result = mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        JsonNode node = MAPPER.readTree(body);
        JsonNode aiPython = node.path("ai_python");
        assertThat(aiPython.fieldNames()).toIterable()
                .containsExactlyInAnyOrder(
                        "status",
                        "api_key_configured",
                        "llm_api_key_configured",
                        "embedding_api_key_configured",
                        "mode",
                        "embedding_mode",
                        "generation_mode"
                );
        assertThat(aiPython.path("llm_api_key_configured").asBoolean()).isTrue();
        assertThat(aiPython.path("embedding_api_key_configured").asBoolean()).isFalse();
        assertThat(aiPython.path("embedding_mode").asText()).isEqualTo("ollama");
        assertThat(aiPython.path("generation_mode").asText()).isEqualTo("demo");
        assertThat(body)
                .doesNotContain("internal-ai")
                .doesNotContain("internal-ollama")
                .doesNotContain("11434")
                .doesNotContain("secret-embedding-model")
                .doesNotContain("secret-text-model")
                .doesNotContain("secret-api-key")
                .doesNotContain("raw upstream stack trace")
                .doesNotContain("raw rust error");
    }

    @Test
    void nonStringOrBlankModesBecomeNullAndUnknownFieldsAreDropped() throws Exception {
        aiServer = new MockWebServer();
        rustServer = new MockWebServer();
        aiServer.start();
        rustServer.start();
        aiServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {
                          "status":"ok",
                          "api_key_configured":false,
                          "llm_api_key_configured":"true",
                          "embedding_api_key_configured":1,
                          "mode":"demo",
                          "embedding_mode":123,
                          "generation_mode":"   ",
                          "embedding_url":"http://hidden-upstream:8001",
                          "unknown_field":"surprise-value"
                        }
                        """));
        rustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"status":"ok","document_count":0,"chunk_count":0,"embedding_dim":null}
                        """));
        RagOrchestrator orchestrator = orchestratorFor(aiServer.url("/").toString(), rustServer.url("/").toString());
        Map<String, Object> health = orchestrator.health();
        String json = MAPPER.writeValueAsString(health);
        JsonNode node = MAPPER.readTree(json);

        JsonNode aiPython = node.path("ai_python");
        assertThat(aiPython.fieldNames()).toIterable()
                .containsExactlyInAnyOrder(
                        "status",
                        "api_key_configured",
                        "llm_api_key_configured",
                        "embedding_api_key_configured",
                        "mode",
                        "embedding_mode",
                        "generation_mode"
                );
        assertThat(aiPython.path("llm_api_key_configured").asBoolean()).isFalse();
        assertThat(aiPython.path("embedding_api_key_configured").asBoolean()).isFalse();
        assertThat(aiPython.has("embedding_mode")).isTrue();
        assertThat(aiPython.path("embedding_mode").isNull()).isTrue();
        assertThat(aiPython.has("generation_mode")).isTrue();
        assertThat(aiPython.path("generation_mode").isNull()).isTrue();
        assertThat(json)
                .doesNotContain("hidden-upstream")
                .doesNotContain("unknown_field")
                .doesNotContain("surprise-value");
    }

    @Test
    void apiHealthEndpointReturns503WhenDegraded() throws Exception {
        aiServer = new MockWebServer();
        rustServer = new MockWebServer();
        aiServer.start();
        rustServer.start();
        String aiUrl = aiServer.url("/").toString();
        aiServer.shutdown();
        aiServer = null;
        rustServer.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"status":"ok","document_count":0,"chunk_count":0,"embedding_dim":null}
                        """));
        RagOrchestrator orchestrator = orchestratorFor(aiUrl, rustServer.url("/").toString());
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new ApiController(orchestrator)).build();

        MvcResult result = mockMvc.perform(get("/api/health"))
                .andExpect(status().isServiceUnavailable())
                .andReturn();

        JsonNode node = MAPPER.readTree(result.getResponse().getContentAsString());
        assertThat(node.path("status").asText()).isEqualTo("degraded");
        assertThat(node.path("ai_python").path("status").asText()).isEqualTo("unreachable");
        assertThat(node.path("ai_python").has("error")).isFalse();
    }

    @Test
    void healthzReturnsMinimalOkBody() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(
                new HealthController(org.mockito.Mockito.mock(com.ragv2.gateway.service.ReadinessService.class))).build();

        MvcResult result = mockMvc.perform(get("/healthz"))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode node = MAPPER.readTree(result.getResponse().getContentAsString());
        assertThat(node.size()).isEqualTo(1);
        assertThat(node.path("status").asText()).isEqualTo("ok");
    }
}
