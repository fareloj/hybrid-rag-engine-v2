package com.ragv2.gateway;

import com.ragv2.gateway.config.QueryStreamingReturnValueHandler;
import com.ragv2.gateway.controller.V1Controller;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.HttpEntityMethodProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QueryStreamingReturnValueHandlerTest {
    @Test
    void supportsReturnTypeReturnsFalseWhenMethodIsMissing() {
        QueryStreamingReturnValueHandler handler =
                new QueryStreamingReturnValueHandler(mock(HttpEntityMethodProcessor.class));
        MethodParameter parameter = mock(MethodParameter.class);
        when(parameter.getParameterType()).thenReturn((Class) ResponseEntity.class);
        when(parameter.getContainingClass()).thenReturn((Class) V1Controller.class);
        when(parameter.getMethod()).thenReturn(null);

        assertThat(handler.supportsReturnType(parameter)).isFalse();
    }
}
