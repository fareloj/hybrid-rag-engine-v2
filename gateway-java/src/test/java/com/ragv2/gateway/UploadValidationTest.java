package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:upload_validation_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local"
})
class UploadValidationTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    @Test
    void rejectsOverlongFilenameWith400InsteadOfDatabaseError() throws Exception {
        String filename = "a".repeat(256) + ".md";
        MockMultipartFile file = new MockMultipartFile(
                "file", filename, "text/markdown", "hello".getBytes(StandardCharsets.UTF_8)
        );

        mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").isString());
    }

    @Test
    void rejectsOverlongContentTypeWith400InsteadOfDatabaseError() throws Exception {
        String contentType = "text/plain;" + "x".repeat(130);
        MockMultipartFile file = new MockMultipartFile(
                "file", "notes.md", contentType, "hello".getBytes(StandardCharsets.UTF_8)
        );

        mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").isString());
    }
}
