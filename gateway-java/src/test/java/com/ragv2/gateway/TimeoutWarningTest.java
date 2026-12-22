package com.ragv2.gateway;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.ragv2.gateway.config.TimeoutProperties;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

class TimeoutWarningTest {

    @Test
    void logsWarningWhenStreamTimeoutIsBelowAiPythonTimeout() {
        Logger logger = (Logger) LoggerFactory.getLogger(TimeoutProperties.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            new TimeoutProperties(120000, 60000, 2000, 1000);
        } finally {
            logger.detachAppender(appender);
        }
        assertThat(appender.list)
                .anySatisfy(event -> assertThat(event.getFormattedMessage())
                        .contains("stream-timeout-ms")
                        .contains("ai-python-ms"));
    }
}
