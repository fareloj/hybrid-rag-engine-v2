package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ragv2.gateway.controller.OpenAiValidation;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenAiValidationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode json(String raw) throws Exception {
        return MAPPER.readTree(raw);
    }

    @Test
    void acceptsStringAndArrayInputsWithOptionalFields() throws Exception {
        OpenAiValidation.EmbeddingInput single = OpenAiValidation.parseEmbeddingRequest(
                json("{\"input\":\"hello\",\"model\":\"alias\",\"encoding_format\":\"float\",\"user\":\"u\"}"));
        assertThat(single.inputs()).containsExactly("hello");
        assertThat(single.model()).isEqualTo("alias");

        OpenAiValidation.EmbeddingInput array = OpenAiValidation.parseEmbeddingRequest(
                json("{\"input\":[\"a\",\" b \"],\"model\":null,\"encoding_format\":null,"
                        + "\"dimensions\":null,\"user\":null}"));
        assertThat(array.inputs()).containsExactly("a", " b ");
        assertThat(array.model()).isNull();

        List<String> maxInputs = java.util.Collections.nCopies(256, "x");
        ObjectNode maxNode = MAPPER.createObjectNode();
        maxNode.set("input", MAPPER.valueToTree(maxInputs));
        assertThat(OpenAiValidation.parseEmbeddingRequest(maxNode).inputs()).hasSize(256);
    }

    @Test
    void rejectsNonObjectBodyAndUnknownFieldsWithSafeNames() throws Exception {
        assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Request body must be a JSON object.");
        assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(json("[]")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Request body must be a JSON object.");

        assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(json("{\"input\":\"x\",\"extra\":1}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown field 'extra' is not allowed.");
        assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(json("{\"input\":\"x\",\"bad field!\":1}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown field '<invalid>' is not allowed.");
    }

    @Test
    void rejectsInvalidInputsAndTooManyItems() throws Exception {
        String expected = "Field 'input' must be a non-empty string or array of non-empty strings.";
        for (String raw : new String[]{
                "{}",
                "{\"input\":null}",
                "{\"input\":123}",
                "{\"input\":true}",
                "{\"input\":{}}",
                "{\"input\":\"\"}",
                "{\"input\":\"   \"}",
                "{\"input\":[]}",
                "{\"input\":[\"ok\",\"\"]}",
                "{\"input\":[\"ok\",\"   \"]}",
                "{\"input\":[\"ok\",1]}",
                "{\"input\":[\"ok\",null]}"
        }) {
            assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(json(raw)))
                    .as("input=%s", raw)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage(expected);
        }

        List<String> tooMany = java.util.Collections.nCopies(257, "x");
        ObjectNode tooManyNode = MAPPER.createObjectNode();
        tooManyNode.set("input", MAPPER.valueToTree(tooMany));
        assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(tooManyNode))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Too many embedding inputs. Maximum is 256.");
    }

    @Test
    void validatesModelEncodingFormatDimensionsAndUser() throws Exception {
        assertThat(OpenAiValidation.parseEmbeddingRequest(json("{\"input\":\"x\",\"model\":\"" + "m".repeat(128) + "\"}")).model())
                .hasSize(128);
        for (String raw : new String[]{
                "{\"input\":\"x\",\"model\":\"\"}",
                "{\"input\":\"x\",\"model\":\"   \"}",
                "{\"input\":\"x\",\"model\":\"" + "m".repeat(129) + "\"}",
                "{\"input\":\"x\",\"model\":123}"
        }) {
            assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(json(raw)))
                    .as("model case %s", raw)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Field 'model' must be a string of 1 to 128 characters.");
        }

        for (String raw : new String[]{
                "{\"input\":\"x\",\"encoding_format\":123}",
                "{\"input\":\"x\",\"encoding_format\":true}",
                "{\"input\":\"x\",\"encoding_format\":{}}"
        }) {
            assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(json(raw)))
                    .as("encoding_format=%s", raw)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Field 'encoding_format' must be a string.");
        }

        assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(
                json("{\"input\":\"x\",\"encoding_format\":\"base64\"}")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("encoding_format 'base64' is not supported; use 'float'.");

        ObjectNode weird = MAPPER.createObjectNode();
        weird.put("input", "x");
        weird.put("encoding_format", "a\nb\u0000c" + "x".repeat(40));
        String expectedSafe = "abc" + "x".repeat(29);
        assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(weird))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("encoding_format '" + expectedSafe + "' is not supported; use 'float'.")
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain("\n").doesNotContain("\u0000"));

        for (String raw : new String[]{
                "{\"input\":\"x\",\"dimensions\":0}",
                "{\"input\":\"x\",\"dimensions\":1536}",
                "{\"input\":\"x\",\"dimensions\":false}",
                "{\"input\":\"x\",\"dimensions\":\"1536\"}",
                "{\"input\":\"x\",\"dimensions\":[]}"
        }) {
            assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(json(raw)))
                    .as("dimensions=%s", raw)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("dimensions is not supported by this embedding model.");
        }

        String user256 = "u".repeat(256);
        assertThat(OpenAiValidation.parseEmbeddingRequest(json("{\"input\":\"x\",\"user\":\"" + user256 + "\"}")))
                .isNotNull();
        for (String raw : new String[]{
                "{\"input\":\"x\",\"user\":\"" + "u".repeat(257) + "\"}",
                "{\"input\":\"x\",\"user\":1}",
                "{\"input\":\"x\",\"user\":false}"
        }) {
            assertThatThrownBy(() -> OpenAiValidation.parseEmbeddingRequest(json(raw)))
                    .as("user=%s", raw)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Field 'user' must be a string of at most 256 characters.");
        }
    }
}
