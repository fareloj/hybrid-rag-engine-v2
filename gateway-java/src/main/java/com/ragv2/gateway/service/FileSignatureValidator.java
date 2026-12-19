package com.ragv2.gateway.service;

import org.springframework.http.HttpStatus;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class FileSignatureValidator {
    private static final byte[] PDF_PREFIX = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PNG_SIGNATURE = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };
    private static final byte[] JPEG_PREFIX = new byte[]{
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF
    };
    private static final byte[] RIFF_PREFIX = "RIFF".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] WEBP_MARKER = "WEBP".getBytes(StandardCharsets.US_ASCII);

    private FileSignatureValidator() {
    }

    public static void validateJsonText(String text) {
        if (text != null && text.indexOf('\0') >= 0) {
            throw unprocessable("Text must not contain NUL characters.");
        }
    }

    public static void validateMultipartContent(String filename, byte[] bytes) {
        String ext = extension(filename);
        switch (ext) {
            case ".md", ".txt" -> validateUtf8Text(bytes);
            case ".pdf" -> requirePrefix(bytes, PDF_PREFIX);
            case ".png" -> requirePrefix(bytes, PNG_SIGNATURE);
            case ".jpg", ".jpeg" -> requirePrefix(bytes, JPEG_PREFIX);
            case ".webp" -> requireWebp(bytes);
            default -> throw unprocessable("Unsupported file type.");
        }
    }

    private static void validateUtf8Text(byte[] bytes) {
        if (bytes == null) {
            throw unprocessable("Text file must not be empty.");
        }
        for (byte b : bytes) {
            if (b == 0) {
                throw unprocessable("Text file must not contain NUL characters.");
            }
        }
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
        } catch (CharacterCodingException ex) {
            throw unprocessable("Text file must be valid UTF-8.");
        }
    }

    private static void requirePrefix(byte[] bytes, byte[] prefix) {
        if (bytes == null || bytes.length < prefix.length) {
            throw mismatch();
        }
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[i] != prefix[i]) {
                throw mismatch();
            }
        }
    }

    private static void requireWebp(byte[] bytes) {
        if (bytes == null || bytes.length < 12) {
            throw mismatch();
        }
        for (int i = 0; i < RIFF_PREFIX.length; i++) {
            if (bytes[i] != RIFF_PREFIX[i]) {
                throw mismatch();
            }
        }
        for (int i = 0; i < WEBP_MARKER.length; i++) {
            if (bytes[8 + i] != WEBP_MARKER[i]) {
                throw mismatch();
            }
        }
    }

    private static String extension(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        return dot >= 0 ? filename.substring(dot).toLowerCase(Locale.ROOT) : "";
    }

    private static ApiProblemException mismatch() {
        return unprocessable("File content does not match its declared type.");
    }

    private static ApiProblemException unprocessable(String detail) {
        return new ApiProblemException(HttpStatus.UNPROCESSABLE_ENTITY, "unprocessable_entity", detail);
    }
}
