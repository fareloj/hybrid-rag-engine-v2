package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ragv2.gateway.controller.V1Validation;
import com.ragv2.gateway.service.MetadataJson;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MetadataValidationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode tree(String raw) {
        try {
            return MAPPER.readTree(raw);
        } catch (Exception ex) {
            throw new AssertionError("test JSON must be valid: " + raw, ex);
        }
    }

    private static ObjectNode boundaryNode(int targetSerializedBytes, char fill) {
        ObjectNode node = MAPPER.createObjectNode();
        int keyLen = 3;
        int entryCount = 16;
        // Base serialized size: braces + commas + per-entry quotes/colon/key.
        int base = 2 + (entryCount - 1) + entryCount * (keyLen + 5);
        int otherEntries = entryCount - 1;
        int otherValueLen = 247;
        int lastValueLen = targetSerializedBytes - base - otherEntries * otherValueLen;
        for (int i = 0; i < otherEntries; i++) {
            node.put(String.format("k%02d", i), String.valueOf(fill).repeat(otherValueLen));
        }
        node.put(String.format("k%02d", otherEntries), String.valueOf(fill).repeat(lastValueLen));
        return node;
    }

    @Test
    void parseMetadataTreatsMissingNullAndEmptyObjectAsEmpty() {
        assertThat(V1Validation.parseMetadata(null)).isEmpty();
        assertThat(V1Validation.parseMetadata(MAPPER.nullNode())).isEmpty();
        assertThat(V1Validation.parseMetadata(tree("{}"))).isEmpty();
    }

    @Test
    void parseMetadataAcceptsValidFlatStringMapPreservingOrder() {
        Map<String, String> parsed = V1Validation.parseMetadata(tree(
                "{\"z-key.1_A\":\"first\",\"other\":\"caf\\u00e9 value\",\"empty\":\"\"}"
        ));
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("z-key.1_A", "first");
        expected.put("other", "caf\u00e9 value");
        expected.put("empty", "");
        assertThat(parsed).containsExactlyEntriesOf(expected);
    }

    @Test
    void parseMetadataRejectsNonObjectAndNonStringValues() {
        String[] invalid = {
                "[]",
                "\"text\"",
                "123",
                "true",
                "{\"k\":123}",
                "{\"k\":1.5}",
                "{\"k\":true}",
                "{\"k\":null}",
                "{\"k\":[]}",
                "{\"k\":{}}",
                "{\"k\":[\"v\"]}"
        };
        for (String raw : invalid) {
            assertThatThrownBy(() -> V1Validation.parseMetadata(tree(raw)))
                    .as("metadata %s", raw)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void parseMetadataEnforcesEntryCountLimit() {
        ObjectNode thirtyTwo = MAPPER.createObjectNode();
        for (int i = 0; i < 32; i++) {
            thirtyTwo.put("k" + i, "v");
        }
        assertThat(V1Validation.parseMetadata(thirtyTwo)).hasSize(32);

        ObjectNode thirtyThree = thirtyTwo.deepCopy();
        thirtyThree.put("k32", "v");
        assertThatThrownBy(() -> V1Validation.parseMetadata(thirtyThree))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32");
    }

    @Test
    void parseMetadataEnforcesKeyRules() {
        String validKey64 = "A".repeat(30) + "b".repeat(20) + "0._-" + "x".repeat(10);
        assertThat(validKey64).hasSize(64);
        assertThat(V1Validation.parseMetadata(tree("{\"" + validKey64 + "\":\"v\"}")))
                .containsEntry(validKey64, "v");

        String[] invalidKeys = {
                "",
                "a".repeat(65),
                "has space",
                "slash/key",
                "back\\slash",
                "colon:key",
                "caf\u00e9",
                "quote\"key",
                "line\nbreak"
        };
        for (String key : invalidKeys) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put(key, "v");
            assertThatThrownBy(() -> V1Validation.parseMetadata(node))
                    .as("key %s", key)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void parseMetadataEnforcesValueLengthAndControlChars() {
        ObjectNode maxValue = MAPPER.createObjectNode();
        maxValue.put("k", "a".repeat(256));
        assertThat(V1Validation.parseMetadata(maxValue)).containsEntry("k", "a".repeat(256));

        ObjectNode tooLong = MAPPER.createObjectNode();
        tooLong.put("k", "a".repeat(257));
        assertThatThrownBy(() -> V1Validation.parseMetadata(tooLong))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256");

        String[] controlValues = {
                "a\u0000b",
                "a\u0001b",
                "a\nb",
                "a\tb",
                "a\u001fb",
                "a\u007fb",
                "a\u0085b"
        };
        for (String value : controlValues) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("k", value);
            assertThatThrownBy(() -> V1Validation.parseMetadata(node))
                    .as("value %s", value.replaceAll("\\p{Cntrl}", "?"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void parseMetadataEnforcesCompactSerializedSizeBoundaryInUtf8Bytes() {
        ObjectNode atLimit = boundaryNode(4096, 'a');
        Map<String, String> limitMap = new LinkedHashMap<>();
        atLimit.fields().forEachRemaining(e -> limitMap.put(e.getKey(), e.getValue().asText()));
        assertThat(MetadataJson.write(limitMap).getBytes(StandardCharsets.UTF_8)).hasSize(4096);
        assertThat(V1Validation.parseMetadata(atLimit)).hasSize(16);

        ObjectNode overLimit = boundaryNode(4097, 'a');
        Map<String, String> overMap = new LinkedHashMap<>();
        overLimit.fields().forEachRemaining(e -> overMap.put(e.getKey(), e.getValue().asText()));
        assertThat(MetadataJson.write(overMap).getBytes(StandardCharsets.UTF_8)).hasSize(4097);
        assertThatThrownBy(() -> V1Validation.parseMetadata(overLimit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("4096");

        // Multibyte UTF-8 values stay under 4096 Java chars but exceed 4096 bytes.
        ObjectNode multibyte = MAPPER.createObjectNode();
        for (int i = 0; i < 10; i++) {
            multibyte.put("k" + i, "\u00e9".repeat(250));
        }
        assertThat(MetadataJson.write(toMap(multibyte)).length()).isLessThan(4096);
        assertThat(MetadataJson.write(toMap(multibyte)).getBytes(StandardCharsets.UTF_8).length)
                .isGreaterThan(4096);
        assertThatThrownBy(() -> V1Validation.parseMetadata(multibyte))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("4096");
    }

    @Test
    void metadataValueLengthCountsUnicodeCodePointsMatchingRustChars() {
        String emoji = "\uD83D\uDE00";
        String astral256 = emoji.repeat(256);
        String astral257 = emoji.repeat(257);
        assertThat(astral256.length()).isEqualTo(512);
        assertThat(astral256.codePointCount(0, astral256.length())).isEqualTo(256);

        ObjectNode acceptedMetadata = MAPPER.createObjectNode();
        acceptedMetadata.put("emoji", astral256);
        assertThat(V1Validation.parseMetadata(acceptedMetadata)).containsEntry("emoji", astral256);
        assertThat(V1Validation.parseMetadataString("{\"emoji\":\"" + astral256 + "\"}"))
                .containsEntry("emoji", astral256);

        ObjectNode acceptedFilter = MAPPER.createObjectNode();
        acceptedFilter.put("emoji", astral256);
        assertThat(V1Validation.validateMetadataFilter(acceptedFilter)).containsEntry("emoji", astral256);

        ObjectNode rejectedMetadata = MAPPER.createObjectNode();
        rejectedMetadata.put("emoji", astral257);
        assertThatThrownBy(() -> V1Validation.parseMetadata(rejectedMetadata))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256");
        assertThatThrownBy(() -> V1Validation.parseMetadataString("{\"emoji\":\"" + astral257 + "\"}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256");

        ObjectNode rejectedFilter = MAPPER.createObjectNode();
        rejectedFilter.put("emoji", astral257);
        assertThatThrownBy(() -> V1Validation.validateMetadataFilter(rejectedFilter))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256");
    }

    @Test
    void parseMetadataStringParsesJsonStringWithSameRules() {
        assertThat(V1Validation.parseMetadataString(null)).isEmpty();
        assertThat(V1Validation.parseMetadataString("null")).isEmpty();
        assertThat(V1Validation.parseMetadataString("{}")).isEmpty();
        assertThat(V1Validation.parseMetadataString("{\"source\":\"upload\",\"n\":\"1\"}"))
                .containsEntry("source", "upload")
                .containsEntry("n", "1");

        String[] invalid = {
                "",
                "   ",
                "{broken",
                "[]",
                "\"text\"",
                "123",
                "{\"k\":1}",
                "{\"k\":\"line\\nbreak\"}",
                "{\"k\":\"a\\u0001b\"}",
                "{\"bad key\":\"v\"}"
        };
        for (String raw : invalid) {
            assertThatThrownBy(() -> V1Validation.parseMetadataString(raw))
                    .as("raw %s", raw.replaceAll("\\p{Cntrl}", "?"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        String overEntries = "{" + thirtyThreeEntriesJson() + "}";
        assertThatThrownBy(() -> V1Validation.parseMetadataString(overEntries))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static String thirtyThreeEntriesJson() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 33; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("\"k").append(i).append("\":\"v\"");
        }
        return sb.toString();
    }

    private static Map<String, String> toMap(ObjectNode node) {
        Map<String, String> map = new LinkedHashMap<>();
        node.fields().forEachRemaining(e -> map.put(e.getKey(), e.getValue().asText()));
        return map;
    }

    @Test
    void validateMetadataFilterTreatsMissingNullAndEmptyObjectAsAbsent() {
        assertThat(V1Validation.validateMetadataFilter(null)).isNull();
        assertThat(V1Validation.validateMetadataFilter(MAPPER.nullNode())).isNull();
        assertThat(V1Validation.validateMetadataFilter(tree("{}"))).isNull();
    }

    @Test
    void validateMetadataFilterAcceptsFlatStringMapAndRejectsInvalidShapes() {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("z-key.1_A", "first");
        expected.put("other", "caf\u00e9 value");
        expected.put("empty", "");
        Map<String, String> parsed = V1Validation.validateMetadataFilter(tree(
                "{\"z-key.1_A\":\"first\",\"other\":\"caf\\u00e9 value\",\"empty\":\"\"}"
        ));
        assertThat(parsed).containsExactlyEntriesOf(expected);
        assertThatThrownBy(() -> parsed.put("x", "y")).isInstanceOf(UnsupportedOperationException.class);

        String[] invalidShapes = {
                "[]",
                "\"text\"",
                "123",
                "true",
                "{\"k\":123}",
                "{\"k\":true}",
                "{\"k\":null}",
                "{\"k\":[]}",
                "{\"k\":{}}"
        };
        for (String raw : invalidShapes) {
            assertThatThrownBy(() -> V1Validation.validateMetadataFilter(tree(raw)))
                    .as("filters %s", raw)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void validateMetadataFilterEnforcesEntryKeyValueAndSerializedSizeLimits() {
        ObjectNode thirtyTwo = MAPPER.createObjectNode();
        for (int i = 0; i < 32; i++) {
            thirtyTwo.put("k" + i, "v");
        }
        assertThat(V1Validation.validateMetadataFilter(thirtyTwo)).hasSize(32);
        ObjectNode thirtyThree = thirtyTwo.deepCopy();
        thirtyThree.put("k32", "v");
        assertThatThrownBy(() -> V1Validation.validateMetadataFilter(thirtyThree))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32");

        String key64 = "A".repeat(64);
        assertThat(V1Validation.validateMetadataFilter(tree("{\"" + key64 + "\":\"v\"}")))
                .containsEntry(key64, "v");
        for (String key : List.of("a".repeat(65), "bad key", "bad/key", "caf\u00e9", "")) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put(key, "v");
            assertThatThrownBy(() -> V1Validation.validateMetadataFilter(node))
                    .as("key %s", key)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        ObjectNode maxValue = MAPPER.createObjectNode();
        maxValue.put("k", "a".repeat(256));
        assertThat(V1Validation.validateMetadataFilter(maxValue)).containsEntry("k", "a".repeat(256));
        ObjectNode longValue = MAPPER.createObjectNode();
        longValue.put("k", "a".repeat(257));
        assertThatThrownBy(() -> V1Validation.validateMetadataFilter(longValue))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("256");
        for (String control : List.of("a\u0000b", "a\u0001b", "a\nb", "a\u007fb", "a\u0085b")) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("k", control);
            assertThatThrownBy(() -> V1Validation.validateMetadataFilter(node))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        ObjectNode atLimit = boundaryNode(4096, 'a');
        assertThat(V1Validation.validateMetadataFilter(atLimit)).hasSize(16);
        ObjectNode overLimit = boundaryNode(4097, 'a');
        assertThatThrownBy(() -> V1Validation.validateMetadataFilter(overLimit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("4096");

        ObjectNode multibyte = MAPPER.createObjectNode();
        for (int i = 0; i < 10; i++) {
            multibyte.put("k" + i, "\u00e9".repeat(250));
        }
        assertThatThrownBy(() -> V1Validation.validateMetadataFilter(multibyte))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("4096");
    }
}
