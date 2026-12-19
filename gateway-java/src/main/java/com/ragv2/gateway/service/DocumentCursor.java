package com.ragv2.gateway.service;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.regex.Pattern;

public final class DocumentCursor {
    private static final int MAX_CURSOR_LENGTH = 512;
    private static final String PREFIX = "v1";
    private static final Pattern DOC_ID_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final String INVALID_MESSAGE = "Invalid pagination cursor.";
    private static final Instant MIN_CURSOR_INSTANT =
            LocalDate.of(0, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant();
    private static final Instant MAX_CURSOR_INSTANT_EXCLUSIVE =
            LocalDate.of(10000, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant();

    private DocumentCursor() {
    }

    public record Cursor(Instant createdAt, String docId) {
    }

    public static String encode(Instant createdAt, String docId) {
        String payload = PREFIX + "|" + createdAt + "|" + docId;
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    public static Cursor decode(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > MAX_CURSOR_LENGTH) {
            throw new IllegalArgumentException(INVALID_MESSAGE);
        }
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(raw);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(INVALID_MESSAGE);
        }
        String decoded = new String(bytes, StandardCharsets.UTF_8);
        String[] parts = decoded.split("\\|", -1);
        if (parts.length != 3 || !PREFIX.equals(parts[0])) {
            throw new IllegalArgumentException(INVALID_MESSAGE);
        }
        Instant createdAt;
        try {
            createdAt = Instant.parse(parts[1]);
        } catch (DateTimeException ex) {
            throw new IllegalArgumentException(INVALID_MESSAGE);
        }
        String docId = parts[2];
        if (!DOC_ID_PATTERN.matcher(docId).matches()) {
            throw new IllegalArgumentException(INVALID_MESSAGE);
        }
        if (createdAt.isBefore(MIN_CURSOR_INSTANT) || !createdAt.isBefore(MAX_CURSOR_INSTANT_EXCLUSIVE)) {
            throw new IllegalArgumentException(INVALID_MESSAGE);
        }
        return new Cursor(createdAt, docId);
    }
}
