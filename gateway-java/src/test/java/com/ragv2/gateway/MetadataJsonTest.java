package com.ragv2.gateway;

import com.ragv2.gateway.service.MetadataJson;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MetadataJsonTest {

    @Test
    void writeNullAndEmptyReturnEmptyJsonObject() {
        assertThat(MetadataJson.write(null)).isEqualTo("{}");
        assertThat(MetadataJson.write(Map.of())).isEqualTo("{}");
    }

    @Test
    void writeProducesCompactJsonAndPreservesIterationOrder() {
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("zeta", "1");
        metadata.put("alpha", "a \"quoted\" value");
        metadata.put("unicode", "caf\u00e9");

        assertThat(MetadataJson.write(metadata))
                .isEqualTo("{\"zeta\":\"1\",\"alpha\":\"a \\\"quoted\\\" value\",\"unicode\":\"caf\u00e9\"}");
    }

    @Test
    void readRoundTripsInsertionOrderedUnmodifiableMap() {
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("second", "two");
        metadata.put("first", "one");

        Map<String, String> parsed = MetadataJson.read("{\"second\":\"two\",\"first\":\"one\"}");

        assertThat(parsed).containsExactlyEntriesOf(metadata);
        assertThatThrownBy(() -> parsed.put("new", "value"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void readNullBlankAndEmptyObjectReturnEmptyMap() {
        assertThat(MetadataJson.read(null)).isEmpty();
        assertThat(MetadataJson.read("")).isEmpty();
        assertThat(MetadataJson.read("   ")).isEmpty();
        assertThat(MetadataJson.read("{}")).isEmpty();
    }

    @Test
    void readRejectsMalformedJsonNonObjectAndNonStringValuesWithoutLeakingContent() {
        String secret = "TOP_SECRET_VALUE_DO_NOT_LEAK";
        String[] invalid = {
                "{broken",
                "[" + "\"" + secret + "\"" + "]",
                "\"" + secret + "\"",
                "{\"k\":" + secret + "}",
                "{\"k\":123}",
                "{\"k\":true}",
                "{\"k\":null}",
                "{\"k\":[]}",
                "{\"k\":{\"nested\":\"" + secret + "\"}}"
        };
        for (String raw : invalid) {
            assertThatThrownBy(() -> MetadataJson.read(raw))
                    .as("input %s", raw)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageNotContaining(secret)
                    .hasMessageNotContaining("broken");
        }
    }
}
