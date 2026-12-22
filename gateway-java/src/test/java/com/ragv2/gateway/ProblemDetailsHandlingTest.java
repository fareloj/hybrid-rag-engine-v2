package com.ragv2.gateway;

import com.ragv2.gateway.controller.ApiExceptionHandler;
import com.ragv2.gateway.controller.ProblemDetails;
import com.ragv2.gateway.controller.RequestContextFilter;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.service.PayloadTooLargeException;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProblemDetailsHandlingTest {

    @RestController
    static class TestController {
        @GetMapping("/v1/test/illegal")
        Map<String, Object> illegal() {
            throw new IllegalArgumentException("bad input");
        }

        @GetMapping("/v1/test/payload")
        Map<String, Object> payload() {
            throw new PayloadTooLargeException("too many chunks");
        }

        @GetMapping("/v1/test/multipart")
        Map<String, Object> multipart() {
            throw new MultipartException("broken multipart");
        }

        @GetMapping("/v1/test/max-upload")
        Map<String, Object> maxUpload() {
            throw new MaxUploadSizeExceededException(100L);
        }

        @PostMapping(value = "/v1/test/json", consumes = MediaType.APPLICATION_JSON_VALUE)
        Map<String, Object> json(@RequestBody Map<String, Object> body) {
            return Map.of("ok", true);
        }

        @GetMapping("/v1/test/upstream402")
        Map<String, Object> upstream402() {
            throw new UpstreamServiceException(402, "ai-python", "Your balance is empty for key sk-xyz http://internal:8001");
        }

        @GetMapping("/v1/test/upstream429")
        Map<String, Object> upstream429() {
            throw new UpstreamServiceException(429, "ai-python", "provider rate limit raw details");
        }

        @GetMapping("/v1/test/upstream500")
        Map<String, Object> upstream500() {
            throw new UpstreamServiceException(500, "ai-python", "upstream stack trace /secret");
        }

        @GetMapping("/v1/test/upstream503")
        Map<String, Object> upstream503() {
            throw new UpstreamServiceException(503, "ai-python", "provider down raw details");
        }

        @PostMapping("/v1/ingest")
        Map<String, Object> ingestUpstream(@org.springframework.web.bind.annotation.RequestHeader(value = "X-Test-Status", defaultValue = "415") int status) {
            throw new UpstreamServiceException(status, "ai-python", "raw upstream detail sk-secret");
        }

        @PostMapping("/v1/query")
        Map<String, Object> queryUpstream(@org.springframework.web.bind.annotation.RequestHeader(value = "X-Test-Status", defaultValue = "422") int status) {
            throw new UpstreamServiceException(status, "ai-python", "raw query upstream detail");
        }

        @GetMapping("/v1/test/upstream409")
        Map<String, Object> upstream409() {
            throw new UpstreamServiceException(409, "engine-rust", "dimension mismatch 384 vs 768");
        }

        @GetMapping("/v1/test/boom")
        Map<String, Object> boom() {
            throw new RuntimeException("secret SQL SELECT * FROM documents; http://internal:8002");
        }

        @GetMapping("/api/test/illegal")
        Map<String, Object> legacyIllegal() {
            throw new IllegalArgumentException("bad input");
        }

        @GetMapping("/api/test/upstream402")
        Map<String, Object> legacyUpstream402() {
            throw new UpstreamServiceException(402, "ai-python", "Your balance is empty");
        }

        @GetMapping("/api/test/upstream422")
        Map<String, Object> legacyUpstream422() {
            throw new UpstreamServiceException(422, "ai-python", "legacy raw parse detail");
        }

        @GetMapping("/api/test/multipart")
        Map<String, Object> legacyMultipart() {
            throw new MultipartException("broken multipart");
        }

        @GetMapping("/api/test/max-upload")
        Map<String, Object> legacyMaxUpload() {
            throw new MaxUploadSizeExceededException(100L);
        }

        @PostMapping(value = "/api/test/json", consumes = MediaType.APPLICATION_JSON_VALUE)
        Map<String, Object> legacyJson(@RequestBody Map<String, Object> body) {
            return Map.of("ok", true);
        }

        @GetMapping("/api/test/boom")
        Map<String, Object> legacyBoom() {
            throw new IllegalStateException("secret SQL failed; http://internal:8002");
        }
    }

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new TestController())
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new RequestContextFilter())
                .build();
    }

    @Test
    void v1IllegalArgumentReturnsValidationProblemWithRequestIdAndHeaders() throws Exception {
        mockMvc.perform(get("/v1/test/illegal").header("X-Request-Id", "req-123"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("X-Request-Id", "req-123"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(jsonPath("$.type").value("https://ragv2.local/problems/validation-error"))
                .andExpect(jsonPath("$.title").value("Bad Request"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("bad input"))
                .andExpect(jsonPath("$.code").value("validation_error"))
                .andExpect(jsonPath("$.request_id").value("req-123"))
                .andExpect(jsonPath("$.instance").value("/v1/test/illegal"));
    }

    @Test
    void v1PayloadTooLargeAndMultipartExceptionsAreMapped() throws Exception {
        mockMvc.perform(get("/v1/test/payload"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("payload_too_large"))
                .andExpect(jsonPath("$.status").value(413));

        mockMvc.perform(get("/v1/test/max-upload"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("payload_too_large"))
                .andExpect(jsonPath("$.detail").isString());

        mockMvc.perform(get("/v1/test/multipart"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_error"))
                .andExpect(jsonPath("$.detail").value("Malformed multipart request."));
    }

    @Test
    void v1MalformedJsonReturns400AndUnsupportedMediaTypeReturns415() throws Exception {
        mockMvc.perform(post("/v1/test/json")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("validation_error"))
                .andExpect(jsonPath("$.detail").isString());

        mockMvc.perform(post("/v1/test/json")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("not json"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("unsupported_media_type"))
                .andExpect(jsonPath("$.detail").isString());
    }

    @Test
    void v1WrongMethodReturns405ProblemWithAllowHeader() throws Exception {
        mockMvc.perform(get("/v1/test/json"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().exists("Allow"))
                .andExpect(jsonPath("$.code").value("method_not_allowed"))
                .andExpect(jsonPath("$.status").value(405));
    }

    @Test
    void v1UpstreamErrorsAreMappedSafelyWithoutServiceOrRawDetails() throws Exception {
        mockMvc.perform(get("/v1/test/upstream402"))
                .andExpect(status().isBadGateway())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("upstream_unavailable"))
                .andExpect(jsonPath("$.service").doesNotExist())
                .andExpect(jsonPath("$.detail").value("Upstream service returned an error."))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("balance"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("internal"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("ai-python"))));

        mockMvc.perform(get("/v1/test/upstream500"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("upstream_unavailable"))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("/secret"))));

        mockMvc.perform(get("/v1/test/upstream429"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("service_unavailable"))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("raw details"))));

        mockMvc.perform(get("/v1/test/upstream503"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("service_unavailable"));

        // Assert the exact safe detail instead of a whole-body substring check:
        // a random UUID request_id can legitimately contain "384".
        mockMvc.perform(get("/v1/test/upstream409").header("X-Request-Id", "req-upstream409"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("conflict"))
                .andExpect(jsonPath("$.detail").value("Embedding dimension mismatch."))
                .andExpect(jsonPath("$.request_id").value("req-upstream409"))
                .andExpect(jsonPath("$.service").doesNotExist());
    }

    @Test
    void v1IngestUpstreamParseFailuresMapToClientErrorsOnlyOnIngestPath() throws Exception {
        mockMvc.perform(post("/v1/ingest").header("X-Test-Status", "415"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("unsupported_media_type"))
                .andExpect(jsonPath("$.detail").value("Unsupported file type."))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("sk-secret"))));

        mockMvc.perform(post("/v1/ingest").header("X-Test-Status", "422"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("unprocessable_entity"))
                .andExpect(jsonPath("$.detail").value("The document could not be parsed."));

        mockMvc.perform(post("/v1/ingest").header("X-Test-Status", "501"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("unprocessable_entity"))
                .andExpect(jsonPath("$.detail").value(
                        "Image ingestion is not supported in demo mode; configure a vision-capable provider."));

        mockMvc.perform(post("/v1/ingest").header("X-Test-Status", "400"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("upstream_unavailable"))
                .andExpect(jsonPath("$.detail").value("Upstream service returned an error."));

        mockMvc.perform(post("/v1/query").header("X-Test-Status", "422"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("upstream_unavailable"))
                .andExpect(jsonPath("$.detail").value("Upstream service returned an error."));
    }

    @Test
    void legacyApiPreservesRawUpstream422StatusAndDetail() throws Exception {
        mockMvc.perform(get("/api/test/upstream422"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.service").value("ai-python"))
                .andExpect(jsonPath("$.detail").value("legacy raw parse detail"));
    }

    @Test
    void v1CatchAllReturnsSanitized500Problem() throws Exception {
        MvcResult result = mockMvc.perform(get("/v1/test/boom")
                        .queryParam("token", "query-secret-789")
                        .header("X-Request-Id", "req-boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("internal_error"))
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred."))
                .andExpect(jsonPath("$.request_id").value("req-boom"))
                .andExpect(jsonPath("$.instance").value("/v1/test/boom"))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body)
                .doesNotContain("secret")
                .doesNotContain("SQL")
                .doesNotContain("RuntimeException")
                .doesNotContain("internal:8002")
                .doesNotContain("query-secret-789")
                .doesNotContain("at com.ragv2");
    }

    @Test
    void unexpectedErrorLogAndInstanceUseCanonicalPathWithoutQuery() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(ApiExceptionHandler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            MockHttpServletRequest raw = new MockHttpServletRequest("GET", "/v1/test/boom") {
                @Override
                public String getRequestURI() {
                    return "/v1;matrix=1/test/boom?token=query-secret-raw";
                }
            };
            raw.setAttribute(ProblemDetails.REQUEST_ID_ATTRIBUTE, "req-raw-boom");
            ResponseEntity<Map<String, Object>> response = new ApiExceptionHandler()
                    .handleUnexpected(new IllegalStateException("secret detail"), raw);

            assertThat(response.getBody()).isNotNull();
            assertThat(response.getBody().get("instance")).isEqualTo("/v1/test/boom");
            assertThat(String.valueOf(response.getBody()))
                    .doesNotContain("query-secret-raw")
                    .doesNotContain("matrix=1");
            assertThat(appender.list).isNotEmpty();
            for (ILoggingEvent event : appender.list) {
                assertThat(event.getFormattedMessage())
                        .contains("request_id=req-raw-boom")
                        .contains("path=/v1/test/boom")
                        .doesNotContain("query-secret-raw")
                        .doesNotContain("?");
            }
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(ProblemDetails.instance(null)).isEqualTo("/");
    }

    @Test
    void legacyApiKeepsDetailAndServiceWithOriginalStatus() throws Exception {
        mockMvc.perform(get("/api/test/illegal").header("X-Request-Id", "req-legacy"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("bad input"))
                .andExpect(jsonPath("$.code").value("validation_error"))
                .andExpect(jsonPath("$.request_id").value("req-legacy"))
                .andExpect(jsonPath("$.status").value(400));

        mockMvc.perform(get("/api/test/upstream402"))
                .andExpect(status().isPaymentRequired())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.service").value("ai-python"))
                .andExpect(jsonPath("$.detail").value("Your balance is empty"))
                .andExpect(jsonPath("$.status").value(402))
                .andExpect(jsonPath("$.request_id").isString());

        mockMvc.perform(get("/api/test/multipart"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Malformed multipart request."));

        mockMvc.perform(get("/api/test/max-upload"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.detail").isString());

        mockMvc.perform(post("/api/test/json")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").isString());

        MvcResult boom = mockMvc.perform(get("/api/test/boom"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.detail").value("An unexpected error occurred."))
                .andExpect(jsonPath("$.code").value("internal_error"))
                .andReturn();
        assertThat(boom.getResponse().getContentAsString())
                .doesNotContain("secret")
                .doesNotContain("SQL")
                .doesNotContain("IllegalStateException")
                .doesNotContain("internal:8002");
    }
}
