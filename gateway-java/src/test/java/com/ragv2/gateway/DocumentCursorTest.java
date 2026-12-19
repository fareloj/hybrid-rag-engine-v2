package com.ragv2.gateway;

import com.ragv2.gateway.service.DocumentCursor;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentCursorTest {

    private static String base64Url(String raw) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void encodeProducesUnpaddedBase64UrlOfVersionedPayload() {
        Instant createdAt = Instant.parse("2026-12-19T06:00:00.123456789Z");
        String docId = "doc_A-1.set";
        String cursor = DocumentCursor.encode(createdAt, docId);

        assertThat(cursor).doesNotContain("=", "+", "/", " ");
        assertThat(cursor).isEqualTo(base64Url("v1|" + createdAt + "|" + docId));
        assertThat(Base64.getUrlDecoder().decode(cursor)).hasSizeLessThan(200);
    }

    @Test
    void decodeBoundsSupportedYearsAndRejectsOutOfRangeInstantsWithFixedMessage() {
        DocumentCursor.Cursor minYear = DocumentCursor.decode(base64Url("v1|0000-01-01T00:00:00Z|doc"));
        assertThat(minYear.createdAt()).isEqualTo(Instant.parse("0000-01-01T00:00:00Z"));
        assertThat(minYear.docId()).isEqualTo("doc");

        DocumentCursor.Cursor maxYear = DocumentCursor.decode(
                base64Url("v1|9999-12-31T23:59:59.999999999Z|doc")
        );
        assertThat(maxYear.createdAt()).isEqualTo(Instant.parse("9999-12-31T23:59:59.999999999Z"));
        assertThat(maxYear.docId()).isEqualTo("doc");

        for (Instant boundary : List.of(
                Instant.parse("0000-01-01T00:00:00Z"),
                Instant.parse("9999-12-31T23:59:59.999999999Z")
        )) {
            DocumentCursor.Cursor roundTrip = DocumentCursor.decode(DocumentCursor.encode(boundary, "doc"));
            assertThat(roundTrip.createdAt()).isEqualTo(boundary);
            assertThat(roundTrip.docId()).isEqualTo("doc");
        }

        String[] outOfRange = {
                base64Url("v1|-0001-12-31T23:59:59.999999999Z|doc"),
                base64Url("v1|+10000-01-01T00:00:00Z|doc"),
                base64Url("v1|+1000000000-01-01T00:00:00Z|doc"),
                base64Url("v1|-1000000000-01-01T00:00:00Z|doc"),
                DocumentCursor.encode(Instant.parse("+1000000000-01-01T00:00:00Z"), "doc"),
                DocumentCursor.encode(Instant.parse("-1000000000-01-01T00:00:00Z"), "doc"),
                DocumentCursor.encode(Instant.parse("+10000-01-01T00:00:00Z"), "doc"),
                DocumentCursor.encode(Instant.parse("-0001-01-01T00:00:00Z"), "doc")
        };
        for (String raw : outOfRange) {
            assertThatThrownBy(() -> DocumentCursor.decode(raw))
                    .as("raw %s", raw)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid pagination cursor.");
        }
    }

    @Test
    void decodeRoundTripsInstantAndDocIdBoundaries() {
        Instant createdAt = Instant.parse("1999-12-31T23:59:59.999999999Z");
        String docId = "A".repeat(64);
        DocumentCursor.Cursor decoded = DocumentCursor.decode(DocumentCursor.encode(createdAt, docId));
        assertThat(decoded.createdAt()).isEqualTo(createdAt);
        assertThat(decoded.docId()).isEqualTo(docId);

        String shortCursor = DocumentCursor.encode(Instant.EPOCH, "a");
        DocumentCursor.Cursor shortDecoded = DocumentCursor.decode(shortCursor);
        assertThat(shortDecoded.createdAt()).isEqualTo(Instant.EPOCH);
        assertThat(shortDecoded.docId()).isEqualTo("a");
    }

    @Test
    void decodeRejectsMalformedCursorsWithFixedMessage() {
        Instant ts = Instant.parse("2026-01-01T00:00:00Z");
        byte[] invalidUtf8 = new byte[]{(byte) 0xFF, (byte) 0xFE};
        String invalidUtf8Cursor = Base64.getUrlEncoder().withoutPadding().encodeToString(invalidUtf8);
        String[] invalid = {
                null,
                "",
                "   ",
                "not-base64!!",
                "abc",
                invalidUtf8Cursor,
                "A".repeat(513),
                base64Url("v1|" + ts + "|doc|extra"),
                base64Url("v1|" + ts),
                base64Url("v2|" + ts + "|doc"),
                base64Url("v1|not-an-instant|doc"),
                base64Url("v1|" + ts + "|"),
                base64Url("v1|" + ts + "|" + "a".repeat(65)),
                base64Url("v1|" + ts + "|bad id"),
                base64Url("v1|" + ts + "|bad/id"),
                base64Url("v1|" + ts + "|caf\u00e9"),
                base64Url("v1|" + ts + "|doc\u0000id"),
                base64Url("v1|" + ts + "|doc\nid")
        };
        for (String raw : invalid) {
            assertThatThrownBy(() -> DocumentCursor.decode(raw))
                    .as("raw %s", raw)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid pagination cursor.");
        }
    }
}
