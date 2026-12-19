package com.ragv2.gateway;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ragv2.gateway.controller.RequestContextFilter;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestContextFilterTest {
    private Logger filterLogger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        MDC.clear();
        filterLogger = (Logger) LoggerFactory.getLogger(RequestContextFilter.class);
        appender = new ListAppender<>();
        appender.start();
        filterLogger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        filterLogger.detachAppender(appender);
        appender.stop();
        MDC.clear();
    }

    @Test
    void logsCompletionEventWithRequestIdMethodPathStatusAndDurationWhileMdcIsSet() throws Exception {
        RequestContextFilter filter = new RequestContextFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/health");
        request.setQueryString("token=query-secret-123");
        request.addHeader("X-Request-Id", "req-filter-log");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) ->
                ((jakarta.servlet.http.HttpServletResponse) res).setStatus(201);

        filter.doFilter(request, response, chain);

        assertThat(MDC.get("request_id")).isNull();
        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.get(0);
        assertThat(event.getLevel()).isEqualTo(Level.INFO);
        assertThat(event.getMDCPropertyMap()).containsEntry("request_id", "req-filter-log");
        String message = event.getFormattedMessage();
        assertThat(message)
                .startsWith("request completed ")
                .contains("method=GET")
                .contains("path=/api/health")
                .contains("status=201")
                .containsPattern("duration_ms=\\d+")
                .doesNotContain("query-secret-123");
    }

    @Test
    void completionLogStripsQueryStringEmbeddedInRequestUri() throws Exception {
        RequestContextFilter filter = new RequestContextFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/healthz?token=query-secret-456");
        request.addHeader("X-Request-Id", "req-filter-query");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
        });

        assertThat(appender.list).hasSize(1);
        assertThat(appender.list.get(0).getFormattedMessage())
                .contains("request completed method=GET path=/healthz status=200")
                .doesNotContain("query-secret-456");
    }

    @Test
    void logsCompletionEventAndClearsMdcWhenChainThrows() {
        RequestContextFilter filter = new RequestContextFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/ingest");
        request.setQueryString("debug=secret");
        request.addHeader("X-Request-Id", "req-filter-error");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {
            assertThat(MDC.get("request_id")).isEqualTo("req-filter-error");
            throw new IllegalStateException("boom");
        };

        assertThatThrownBy(() -> filter.doFilter(request, response, chain))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("boom");

        assertThat(MDC.get("request_id")).isNull();
        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.get(0);
        assertThat(event.getMDCPropertyMap()).containsEntry("request_id", "req-filter-error");
        assertThat(event.getFormattedMessage())
                .contains("request completed method=POST path=/v1/ingest")
                .doesNotContain("debug=secret");
    }

    @Test
    void completionLogUsesGeneratedRequestIdWhenIncomingHeaderIsInvalid() throws Exception {
        RequestContextFilter filter = new RequestContextFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/healthz");
        request.addHeader("X-Request-Id", "bad id!");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {
        });

        String generated = response.getHeader("X-Request-Id");
        assertThat(generated).isNotBlank();
        List<ILoggingEvent> events = appender.list;
        assertThat(events).hasSize(1);
        assertThat(events.get(0).getMDCPropertyMap()).containsEntry("request_id", generated);
        assertThat(events.get(0).getFormattedMessage())
                .contains("method=GET path=/healthz status=200")
                .containsPattern("duration_ms=\\d+");
    }
}
