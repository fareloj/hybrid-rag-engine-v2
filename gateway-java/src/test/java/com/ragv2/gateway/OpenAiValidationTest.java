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
    private static final com.ragv2.gateway.config.LimitsProperties LIMITS =
            new com.ragv2.gateway.config.LimitsProperties(4000, 65536, 22020096, 100, 1, 60, 10, 30);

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

    @Test
    void chatParsesMinimalRequestAndPicksLastUserMessage() throws Exception {
        OpenAiValidation.ChatInput minimal = OpenAiValidation.parseChatRequest(
                json("{\"messages\":[{\"role\":\"user\",\"content\":\"Hello\"}]}"), LIMITS);
        assertThat(minimal.question()).isEqualTo("Hello");
        assertThat(minimal.model()).isNull();
        assertThat(minimal.stream()).isFalse();

        OpenAiValidation.ChatInput lastUser = OpenAiValidation.parseChatRequest(json("""
                {"model":"chat-model","stream":true,"stream_options":{"include_usage":true},
                 "temperature":0.7,"top_p":0.9,"presence_penalty":-0.5,"frequency_penalty":1,
                 "max_tokens":16,"max_completion_tokens":32,"seed":-9223372036854775808,
                 "stop":["a","b"],"user":"u","n":1,
                 "messages":[
                   {"role":"system","content":"sys"},
                   {"role":"user","content":"first"},
                   {"role":"assistant","content":"reply"},
                   {"role":"user","content":"  last question  "}]}
                """), LIMITS);
        assertThat(lastUser.question()).isEqualTo("  last question  ");
        assertThat(lastUser.model()).isEqualTo("chat-model");
        assertThat(lastUser.stream()).isTrue();

        OpenAiValidation.ChatInput nulls = OpenAiValidation.parseChatRequest(json("""
                {"model":null,"stream":null,"stream_options":null,"temperature":null,"top_p":null,
                 "presence_penalty":null,"frequency_penalty":null,"max_tokens":null,
                 "max_completion_tokens":null,"seed":null,"stop":null,"user":null,"n":null,
                 "messages":[{"role":"user","content":"ok"}]}
                """), LIMITS);
        assertThat(nulls.stream()).isFalse();
        assertThat(nulls.model()).isNull();
        assertThat(nulls.question()).isEqualTo("ok");

        OpenAiValidation.parseChatRequest(
                json("{\"messages\":[{\"role\":\"user\",\"content\":\"ok\"}],"
                        + "\"temperature\":-2,\"top_p\":0,\"presence_penalty\":0,"
                        + "\"frequency_penalty\":2.5,\"max_tokens\":1,\"max_completion_tokens\":1,"
                        + "\"seed\":9223372036854775807,\"stop\":\"one\",\"user\":\"u\",\"n\":1}"),
                LIMITS);
    }

    @Test
    void chatRejectsUnknownUnsupportedAndMalformedFields() throws Exception {
        assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(null, LIMITS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Request body must be a JSON object.");
        assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(json("[]"), LIMITS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Request body must be a JSON object.");

        for (String field : List.of("tools", "functions", "response_format", "logprobs", "modalities", "audio")) {
            for (String value : List.of("{}", "null", "[]")) {
                assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(
                        json("{\"messages\":[{\"role\":\"user\",\"content\":\"ok\"}],\""
                                + field + "\":" + value + "}"), LIMITS))
                        .as("field=%s value=%s", field, value)
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessage("Field '" + field + "' is not supported.");
            }
        }
        assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(
                json("{\"messages\":[{\"role\":\"user\",\"content\":\"ok\"}],\"extra\":1}"), LIMITS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown field 'extra' is not allowed.");
        assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(
                json("{\"messages\":[{\"role\":\"user\",\"content\":\"ok\"}],\"bad field!\":1}"), LIMITS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown field '<invalid>' is not allowed.");

        for (String body : List.of(
                "{}",
                "{\"messages\":null}",
                "{\"messages\":{}}",
                "{\"messages\":[]}",
                "{\"messages\":[1]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"ok\",\"extra\":1}]}",
                "{\"messages\":[{\"role\":\"user\"}]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":[\"part\"]}]}",
                "{\"messages\":[{\"role\":\"tool\",\"content\":\"x\"}]}",
                "{\"messages\":[{\"role\":\"developer\",\"content\":\"x\"}]}",
                "{\"messages\":[{\"content\":\"x\"}]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":1}]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"\"}]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"   \"}]}",
                "{\"messages\":[{\"role\":\"system\",\"content\":\"sys\"}]}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"ok\"},{\"role\":\"user\",\"content\":\"   \"}]}",
                "{\"messages\":[{\"role\":\"assistant\",\"content\":\"reply\"}]}"
        )) {
            assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(json(body), LIMITS))
                    .as("body=%s", body)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        StringBuilder tooMany = new StringBuilder("{\"messages\":[");
        for (int i = 0; i < 33; i++) {
            if (i > 0) {
                tooMany.append(',');
            }
            tooMany.append("{\"role\":\"user\",\"content\":\"m").append(i).append("\"}");
        }
        tooMany.append("]}");
        assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(json(tooMany.toString()), LIMITS))
                .isInstanceOf(IllegalArgumentException.class);

        String hugeContent = "{\"messages\":[{\"role\":\"user\",\"content\":\"" + "x".repeat(32001) + "\"}]}";
        assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(json(hugeContent), LIMITS))
                .isInstanceOf(IllegalArgumentException.class);
        OpenAiValidation.parseChatRequest(
                json("{\"messages\":[{\"role\":\"user\",\"content\":\"" + "x".repeat(4000) + "\"}]}"),
                LIMITS);
        assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(
                json("{\"messages\":[{\"role\":\"user\",\"content\":\"" + "x".repeat(4001) + "\"}]}"),
                LIMITS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Question exceeds maximum length of 4000 characters.");
    }

    @Test
    void chatValidatesOptionalParameterTypesAndBounds() throws Exception {
        String prefix = "{\"messages\":[{\"role\":\"user\",\"content\":\"q\"}],";
        for (String field : List.of("model", "stream", "stream_options", "temperature", "top_p",
                "presence_penalty", "frequency_penalty", "max_tokens", "max_completion_tokens",
                "seed", "stop", "user", "n")) {
            String value;
            if ("model".equals(field)) {
                value = "null";
            } else if (field.equals("messages")) {
                continue;
            } else {
                value = "null";
            }
            OpenAiValidation.parseChatRequest(json(prefix + "\"" + field + "\":" + value + "}"), LIMITS);
        }

        // model
        for (String raw : List.of(
                "{\"messages\":[{\"role\":\"user\",\"content\":\"q\"}],\"model\":\"\"}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"q\"}],\"model\":\"   \"}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"q\"}],\"model\":\"" + "m".repeat(129) + "\"}",
                "{\"messages\":[{\"role\":\"user\",\"content\":\"q\"}],\"model\":1}")) {
            assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(json(raw), LIMITS))
                    .as("model=%s", raw)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        OpenAiValidation.parseChatRequest(json(prefix + "\"model\":\"" + "m".repeat(128) + "\"}"), LIMITS);

        // stream and stream_options
        assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(json(prefix + "\"stream\":\"yes\"}"), LIMITS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Field 'stream' must be a boolean.");
        for (String raw : List.of(prefix + "\"stream_options\":[]}",
                prefix + "\"stream_options\":\"x\"}",
                prefix + "\"stream_options\":1}")) {
            assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(json(raw), LIMITS))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // numeric parameters
        for (String field : List.of("temperature", "top_p", "presence_penalty", "frequency_penalty")) {
            for (String bad : List.of("\"1\"", "true", "{}", "[]")) {
                assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(
                        json(prefix + "\"" + field + "\":" + bad + "}"), LIMITS))
                        .as("%s=%s", field, bad)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
        for (String field : List.of("max_tokens", "max_completion_tokens")) {
            for (String bad : List.of("0", "-1", "1.5", "\"2\"", "true", "nullx")) {
                if ("nullx".equals(bad)) {
                    continue;
                }
                assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(
                        json(prefix + "\"" + field + "\":" + bad + "}"), LIMITS))
                        .as("%s=%s", field, bad)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }

        // seed signed 64-bit integral
        for (String good : List.of("0", "-1", "9223372036854775807", "-9223372036854775808")) {
            OpenAiValidation.parseChatRequest(json(prefix + "\"seed\":" + good + "}"), LIMITS);
        }
        for (String bad : List.of("9223372036854775808", "-9223372036854775809", "1.5", "1e2",
                "\"1\"", "true", "false", "[]", "{}")) {
            assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(
                    json(prefix + "\"seed\":" + bad + "}"), LIMITS))
                    .as("seed=%s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // stop
        OpenAiValidation.parseChatRequest(json(prefix + "\"stop\":\"" + "s".repeat(256) + "\"}"), LIMITS);
        OpenAiValidation.parseChatRequest(json(prefix + "\"stop\":[\"a\",\"b\",\"c\",\"d\"]}"), LIMITS);
        for (String bad : List.of("[]", "[\"a\",\"b\",\"c\",\"d\",\"e\"]", "[1]",
                "[\"a\",1]", "[\"" + "s".repeat(257) + "\"]", "123", "true", "{}")) {
            assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(
                    json(prefix + "\"stop\":" + bad + "}"), LIMITS))
                    .as("stop=%s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(
                json(prefix + "\"stop\":\"" + "s".repeat(257) + "\"}"), LIMITS))
                .isInstanceOf(IllegalArgumentException.class);

        // user
        OpenAiValidation.parseChatRequest(json(prefix + "\"user\":\"" + "u".repeat(256) + "\"}"), LIMITS);
        for (String bad : List.of("1", "true", "\"" + "u".repeat(257) + "\"")) {
            assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(
                    json(prefix + "\"user\":" + bad + "}"), LIMITS))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // n
        OpenAiValidation.parseChatRequest(json(prefix + "\"n\":1}"), LIMITS);
        for (String bad : List.of("2", "0", "-1", "1.5", "1e0", "\"1\"", "true", "[]")) {
            assertThatThrownBy(() -> OpenAiValidation.parseChatRequest(
                    json(prefix + "\"n\":" + bad + "}"), LIMITS))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Field 'n' must be 1.");
        }
    }
}
