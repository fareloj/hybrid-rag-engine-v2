package com.ragv2.gateway.controller;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class OpenAiValidation {
    private static final Pattern SAFE_FIELD_NAME = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");
    private static final Set<String> EMBEDDING_FIELDS = Set.of(
            "model", "input", "encoding_format", "dimensions", "user"
    );
    private static final int MAX_EMBEDDING_INPUTS = 256;
    private static final int MAX_MODEL_CHARS = 128;
    private static final int MAX_USER_CHARS = 256;
    private static final int MAX_SAFE_ENCODING_FORMAT_CHARS = 32;

    private OpenAiValidation() {
    }

    public record EmbeddingInput(List<String> inputs, String model) {
    }

    public static EmbeddingInput parseEmbeddingRequest(JsonNode body) {
        requireObject(body);
        rejectUnknownFields(body, EMBEDDING_FIELDS);

        List<String> inputs = parseEmbeddingInputs(body.get("input"));
        String model = parseOptionalModel(body.get("model"));

        JsonNode encodingFormatNode = body.get("encoding_format");
        if (encodingFormatNode != null && !encodingFormatNode.isNull()) {
            if (!encodingFormatNode.isTextual()) {
                throw new IllegalArgumentException("Field 'encoding_format' must be a string.");
            }
            String encodingFormat = encodingFormatNode.textValue();
            if (!"float".equals(encodingFormat)) {
                throw new IllegalArgumentException(
                        "encoding_format '" + safeEncodingFormat(encodingFormat)
                                + "' is not supported; use 'float'."
                );
            }
        }

        JsonNode dimensionsNode = body.get("dimensions");
        if (dimensionsNode != null && !dimensionsNode.isNull()) {
            throw new IllegalArgumentException(
                    "dimensions is not supported by this embedding model."
            );
        }

        JsonNode userNode = body.get("user");
        if (userNode != null && !userNode.isNull()) {
            if (!userNode.isTextual() || userNode.textValue().length() > MAX_USER_CHARS) {
                throw new IllegalArgumentException(
                        "Field 'user' must be a string of at most " + MAX_USER_CHARS + " characters."
                );
            }
        }

        return new EmbeddingInput(inputs, model);
    }

    private static List<String> parseEmbeddingInputs(JsonNode inputNode) {
        String error = "Field 'input' must be a non-empty string or array of non-empty strings.";
        if (inputNode == null || inputNode.isNull()) {
            throw new IllegalArgumentException(error);
        }
        if (inputNode.isTextual()) {
            String value = inputNode.textValue();
            if (value.isBlank()) {
                throw new IllegalArgumentException(error);
            }
            return List.of(value);
        }
        if (!inputNode.isArray()) {
            throw new IllegalArgumentException(error);
        }
        if (inputNode.isEmpty()) {
            throw new IllegalArgumentException(error);
        }
        if (inputNode.size() > MAX_EMBEDDING_INPUTS) {
            throw new IllegalArgumentException(
                    "Too many embedding inputs. Maximum is " + MAX_EMBEDDING_INPUTS + "."
            );
        }
        List<String> inputs = new ArrayList<>(inputNode.size());
        for (JsonNode item : inputNode) {
            if (item == null || !item.isTextual()) {
                throw new IllegalArgumentException(error);
            }
            String value = item.textValue();
            if (value.isBlank()) {
                throw new IllegalArgumentException(error);
            }
            inputs.add(value);
        }
        return inputs;
    }

    private static String parseOptionalModel(JsonNode modelNode) {
        if (modelNode == null || modelNode.isNull()) {
            return null;
        }
        if (!modelNode.isTextual()) {
            throw invalidModel();
        }
        String model = modelNode.textValue();
        if (model.isBlank() || model.length() > MAX_MODEL_CHARS) {
            throw invalidModel();
        }
        return model;
    }

    private static IllegalArgumentException invalidModel() {
        return new IllegalArgumentException(
                "Field 'model' must be a string of 1 to " + MAX_MODEL_CHARS + " characters."
        );
    }

    private static String safeEncodingFormat(String raw) {
        StringBuilder stripped = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (!Character.isISOControl(c)) {
                stripped.append(c);
            }
        }
        return stripped.length() > MAX_SAFE_ENCODING_FORMAT_CHARS
                ? stripped.substring(0, MAX_SAFE_ENCODING_FORMAT_CHARS)
                : stripped.toString();
    }

    static void requireObject(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object.");
        }
    }

    static void rejectUnknownFields(JsonNode body, Set<String> allowed) {
        var fieldNames = body.fieldNames();
        while (fieldNames.hasNext()) {
            String field = fieldNames.next();
            if (!allowed.contains(field)) {
                throw new IllegalArgumentException(
                        "Unknown field '" + safeFieldName(field) + "' is not allowed."
                );
            }
        }
    }

    static String safeFieldName(String field) {
        return field != null && SAFE_FIELD_NAME.matcher(field).matches() ? field : "<invalid>";
    }
}
