package com.ragv2.gateway;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.controller.RequestContextFilter;
import com.ragv2.gateway.controller.StreamClientDisconnectedException;
import com.ragv2.gateway.controller.V1Controller;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.service.RagOrchestrator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:v1_query_stream_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.limits.rate-limit-query-per-minute=10000",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000"
})
class V1QueryStreamTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private V1Controller v1Controller;

    @Autowired
    private org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter handlerAdapter;

    @MockitoBean
    private RagOrchestrator orchestrator;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    private static RagOrchestrator.RetrievalResult resultWithHit() {
        Dtos.SearchHit hit = new Dtos.SearchHit(
                "doc-a#chunk-0", "doc-a", "faq.md", 0, "Warranty: 12 months.", 0.91, 0.8, 0.7);
        return new RagOrchestrator.RetrievalResult(
                "What is the warranty?",
                "hybrid",
                List.of(hit),
                List.of(new Dtos.SourceCitation(
                        1, "doc-a", "faq.md", 0, 0.91, 0.8, 0.7, "Warranty: 12 months.")),
                4L,
                6L
        );
    }

    private static RagOrchestrator.RetrievalResult resultWithoutHits() {
        return new RagOrchestrator.RetrievalResult(
                "Nothing?", "bm25", List.of(), List.of(), 0L, 5L);
    }

    @Test
    void streamingQueryWritesSourcesDeltasDoneAndRestoresMdc() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = resultWithHit();
        when(orchestrator.retrieve(anyString(), any())).thenReturn(retrieval);
        AtomicReference<String> mdcInsideStream = new AtomicReference<>("unset");
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", 1);
        usage.put("completion_tokens", 2);
        usage.put("total_tokens", 3);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(1);
            mdcInsideStream.set(MDC.get("request_id"));
            handler.onDelta("Hello ");
            handler.onDelta("world");
            handler.onDone("demo-extractive", usage);
            return null;
        }).when(orchestrator).streamAnswer(eq(retrieval), any());

        MvcResult asyncResult = mockMvc.perform(post("/v1/query")
                        .header("X-Request-Id", "req-stream-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"What is the warranty?\",\"stream\":true}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        MvcResult result = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(header().string("X-Accel-Buffering", "no"))
                .andExpect(header().string("X-Request-Id", "req-stream-1"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn();

        assertThat(asyncResult.getRequest().isAsyncStarted()).isFalse();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).isEqualTo(
                "event: sources\n"
                        + "data: {\"mode\":\"hybrid\",\"sources\":[{\"citation_id\":1,\"doc_id\":\"doc-a\","
                        + "\"filename\":\"faq.md\",\"chunk_index\":0,\"snippet\":\"Warranty: 12 months.\",\"score\":0.91}]}\n\n"
                        + "event: delta\n"
                        + "data: {\"text\":\"Hello \"}\n\n"
                        + "event: delta\n"
                        + "data: {\"text\":\"world\"}\n\n"
                        + "event: done\n"
                        + "data: {\"model\":\"demo-extractive\",\"mode\":\"hybrid\","
                        + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":2,\"total_tokens\":3}}\n\n"
        );
        assertThat(mdcInsideStream.get()).isEqualTo("req-stream-1");
        assertThat(MDC.get("request_id")).isNull();

        ArgumentCaptor<Dtos.QueryRequest> requestCaptor = ArgumentCaptor.forClass(Dtos.QueryRequest.class);
        verify(orchestrator).retrieve(eq("default"), requestCaptor.capture());
        assertThat(requestCaptor.getValue().question()).isEqualTo("What is the warranty?");
    }

    @Test
    void streamingWithZeroHitsEmitsFallbackDeltaAndDoneWithoutGeneration() throws Exception {
        when(orchestrator.retrieve(anyString(), any())).thenReturn(resultWithoutHits());

        MvcResult asyncResult = mockMvc.perform(post("/v1/query")
                        .header("X-Request-Id", "req-zero")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Nothing?\",\"mode\":\"bm25\",\"stream\":true}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult result = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(header().string("X-Accel-Buffering", "no"))
                .andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).isEqualTo(
                "event: sources\n"
                        + "data: {\"mode\":\"bm25\",\"sources\":[]}\n\n"
                        + "event: delta\n"
                        + "data: {\"text\":\"" + RagOrchestrator.NO_HITS_ANSWER + "\"}\n\n"
                        + "event: done\n"
                        + "data: {\"model\":null,\"mode\":\"bm25\",\"usage\":null}\n\n"
        );
        verify(orchestrator, never()).streamAnswer(any(), any());
        verify(orchestrator, never()).query(anyString(), any());
        assertThat(MDC.get("request_id")).isNull();
    }

    @Test
    void midStreamUpstreamErrorWritesSanitizedErrorEventAndNoDone() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = resultWithHit();
        when(orchestrator.retrieve(anyString(), any())).thenReturn(retrieval);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(1);
            handler.onDelta("partial");
            throw new UpstreamServiceException(502, "ai-python", "secret provider detail sk-xyz");
        }).when(orchestrator).streamAnswer(eq(retrieval), any());

        MvcResult asyncResult = mockMvc.perform(post("/v1/query")
                        .header("X-Request-Id", "req-mid-error")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"stream\":true}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult result = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body)
                .contains("event: sources\n")
                .contains("event: delta\ndata: {\"text\":\"partial\"}\n\n")
                .endsWith("event: error\ndata: {\"code\":\"upstream_unavailable\","
                        + "\"detail\":\"Upstream generation failed.\"}\n\n")
                .doesNotContain("event: done")
                .doesNotContain("secret")
                .doesNotContain("sk-xyz");
    }

    @Test
    void clientDisconnectDuringStreamingIsSilentWithoutErrorEventOrDone() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = resultWithHit();
        when(orchestrator.retrieve(anyString(), any())).thenReturn(retrieval);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(1);
            handler.onDelta("partial");
            throw new StreamClientDisconnectedException("client went away");
        }).when(orchestrator).streamAnswer(eq(retrieval), any());

        MvcResult asyncResult = mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"stream\":true}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult result = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andReturn();

        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body)
                .contains("event: sources\n")
                .contains("event: delta\ndata: {\"text\":\"partial\"}\n\n")
                .doesNotContain("event: error")
                .doesNotContain("event: done");
    }

    private static final class FailingOutputStream extends OutputStream {
        int writes;

        @Override
        public void write(int b) throws IOException {
            writes++;
            throw new IOException("broken pipe");
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            writes++;
            throw new IOException("broken pipe");
        }
    }

    @Test
    void outputStreamIOExceptionOnFirstWriteIsWrappedAndHandledSilently() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = resultWithHit();
        when(orchestrator.retrieve(anyString(), any())).thenReturn(retrieval);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/query");
        request.setAttribute(com.ragv2.gateway.controller.ProblemDetails.REQUEST_ID_ATTRIBUTE, "req-direct");
        JsonNode body = MAPPER.readTree("{\"question\":\"q\",\"stream\":true}");
        org.springframework.http.ResponseEntity<?> response = v1Controller.query(body, request);
        assertThat(response.getBody()).isInstanceOf(StreamingResponseBody.class);
        FailingOutputStream failing = new FailingOutputStream();
        assertThatCode(() -> ((StreamingResponseBody) response.getBody()).writeTo(failing))
                .doesNotThrowAnyException();
        assertThat(failing.writes).isEqualTo(1);
        verify(orchestrator, never()).streamAnswer(any(), any());
        assertThat(MDC.get("request_id")).isNull();
    }

    @Test
    void nonStreamRequestKeepsOriginalJsonResponse() throws Exception {
        Dtos.QueryResponse response = new Dtos.QueryResponse(
                "Original answer",
                "demo-extractive",
                "hybrid",
                List.of(new Dtos.SourceCitation(
                        1, "doc-a", "faq.md", 0, 0.9, 0.8, 0.7, "snippet")),
                new Dtos.QueryTimings(1, 2, 3, 6)
        );
        when(orchestrator.query(eq("default"), any())).thenReturn(response);

        for (String suffix : new String[]{"", ",\"stream\":false", ",\"stream\":null"}) {
            mockMvc.perform(post("/v1/query")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"q\"" + suffix + "}"))
                    .andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.answer").value("Original answer"))
                    .andExpect(jsonPath("$.model").value("demo-extractive"))
                    .andExpect(jsonPath("$.mode").value("hybrid"))
                    .andExpect(jsonPath("$.sources[0].doc_id").value("doc-a"))
                    .andExpect(jsonPath("$.timings_ms").doesNotExist());
        }
        verify(orchestrator, never()).retrieve(anyString(), any());
    }

    @Test
    void retrievalErrorBeforeStreamReturnsNormalProblemDetailsStatus() throws Exception {
        when(orchestrator.retrieve(anyString(), any()))
                .thenThrow(new UpstreamServiceException(503, "ai-python", "secret upstream detail"));

        mockMvc.perform(post("/v1/query")
                        .header("X-Request-Id", "req-retrieve-error")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"stream\":true}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.code").value("service_unavailable"))
                .andExpect(jsonPath("$.detail").value("Upstream service is temporarily unavailable."))
                .andExpect(jsonPath("$.request_id").value("req-retrieve-error"));
    }

    @Test
    void syncQueryRejectsUnsupportedAcceptWith406() throws Exception {
        when(orchestrator.query(eq("default"), any())).thenReturn(new Dtos.QueryResponse(
                "Answer", "demo-extractive", "hybrid", List.of(),
                new Dtos.QueryTimings(1, 1, 1, 3)));

        mockMvc.perform(post("/v1/query")
                        .header("Accept", "text/plain")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\"}"))
                .andExpect(status().isNotAcceptable());
    }

    @Test
    void asyncTimeoutConfigurationRemainsWired() {
        Object timeout = org.springframework.test.util.ReflectionTestUtils.getField(
                handlerAdapter, "asyncRequestTimeout");
        assertThat(timeout).isEqualTo(180000L);
    }

    private static ListAppender<ILoggingEvent> attachCompletionAppender() {
        Logger logger = (Logger) LoggerFactory.getLogger(RequestContextFilter.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        return appender;
    }

    private static void detachCompletionAppender(ListAppender<ILoggingEvent> appender) {
        Logger logger = (Logger) LoggerFactory.getLogger(RequestContextFilter.class);
        logger.detachAppender(appender);
        appender.stop();
    }

    @Test
    void streamingQueryEmitsExactlyOneCompletionLogOnlyAfterStreamCompletes() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = resultWithHit();
        when(orchestrator.retrieve(anyString(), any())).thenReturn(retrieval);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(1);
            handler.onDelta("Complete answer");
            handler.onDone("demo-extractive", null);
            return null;
        }).when(orchestrator).streamAnswer(eq(retrieval), any());

        ListAppender<ILoggingEvent> completionLogs = attachCompletionAppender();
        try {
            MvcResult asyncResult = mockMvc.perform(post("/v1/query")
                            .header("X-Request-Id", "req-stream-completion")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"q\",\"stream\":true}"))
                    .andExpect(request().asyncStarted())
                    .andReturn();
            assertThat(completionLogs.list).isEmpty();

            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .asyncDispatch(asyncResult))
                    .andExpect(status().isOk())
                    .andReturn();

            assertThat(completionLogs.list).hasSize(1);
            ILoggingEvent event = completionLogs.list.get(0);
            assertThat(event.getLevel()).isEqualTo(Level.INFO);
            assertThat(event.getMDCPropertyMap()).containsEntry("request_id", "req-stream-completion");
            assertThat(event.getFormattedMessage())
                    .startsWith("request completed method=POST path=/v1/query status=200 duration_ms=");
            assertThat(MDC.get("request_id")).isNull();
        } finally {
            detachCompletionAppender(completionLogs);
        }
    }

    @Test
    void streamingQueryMidStreamErrorStillEmitsExactlyOneCompletionLog() throws Exception {
        RagOrchestrator.RetrievalResult retrieval = resultWithHit();
        when(orchestrator.retrieve(anyString(), any())).thenReturn(retrieval);
        doAnswer(invocation -> {
            AiPythonClient.StreamHandler handler = invocation.getArgument(1);
            handler.onDelta("partial");
            throw new UpstreamServiceException(502, "ai-python", "secret provider detail");
        }).when(orchestrator).streamAnswer(eq(retrieval), any());

        ListAppender<ILoggingEvent> completionLogs = attachCompletionAppender();
        try {
            MvcResult asyncResult = mockMvc.perform(post("/v1/query")
                            .header("X-Request-Id", "req-stream-error-log")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"q\",\"stream\":true}"))
                    .andExpect(request().asyncStarted())
                    .andReturn();
            assertThat(completionLogs.list).isEmpty();

            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .asyncDispatch(asyncResult))
                    .andExpect(status().isOk())
                    .andReturn();

            assertThat(completionLogs.list).hasSize(1);
            ILoggingEvent event = completionLogs.list.get(0);
            assertThat(event.getMDCPropertyMap()).containsEntry("request_id", "req-stream-error-log");
            assertThat(event.getFormattedMessage())
                    .startsWith("request completed method=POST path=/v1/query status=200 duration_ms=");
        } finally {
            detachCompletionAppender(completionLogs);
        }
    }

    @Test
    void invalidStreamTypeReturns400ProblemDetailsBeforeRetrieval() throws Exception {
        mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"stream\":\"yes\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("validation_error"))
                .andExpect(jsonPath("$.detail").value("Field 'stream' must be a boolean."));
        verify(orchestrator, never()).retrieve(anyString(), any());
        verify(orchestrator, never()).query(anyString(), any());
    }
}
