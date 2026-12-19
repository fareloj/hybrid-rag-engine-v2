package com.ragv2.gateway.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.ragv2.gateway.config.LimitsProperties;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class OpenAiValidation {
    private static final Pattern SAFE_FIELD_NAME = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");
    private static final Set<String> EMBEDDING_FIELDS = Set.of(
            "model", "input", "encoding_format", "dimensions", "user"
    );
    private static final Set<String> CHAT_FIELDS = Set.of(
            "model", "messages", "stream", "stream_options", "temperature", "top_p",
            "max_tokens", "max_completion_tokens", "presence_penalty", "frequency_penalty",
            "seed", "stop", "user", "n"
    );
    private static final Set<String> CHAT_UNSUPPORTED_FIELDS = Set.of(
            "tools", "functions", "response_format", "logprobs", "modalities", "audio"
    );
    private static final int MAX_EMBEDDING_INPUTS = 256;
    private static final int MAX_MODEL_CHARS = 128;
    private static final int MAX_USER_CHARS = 256;
    private static final int MAX_SAFE_ENCODING_FORMAT_CHARS = 32;
    private static final int MAX_CHAT_MESSAGES = 32;
    private static final int MAX_CHAT_CONTENT_CHARS = 32000;
    private static final int MAX_STOP_CHARS = 256;
    private static final int MAX_STOP_ITEMS = 4;
    private static final BigInteger LONG_MIN = BigInteger.valueOf(Long.MIN_VALUE);
    private static final BigInteger LONG_MAX = BigInteger.valueOf(Long.MAX_VALUE);

    private OpenAiValidation() {
    }

    public record EmbeddingInput(List<String> inputs, String model) {
    }

    public record ChatInput(String model, String question, boolean stream) {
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

    public static ChatInput parseChatRequest(JsonNode body, LimitsProperties limits) {
        requireObject(body);
        validateChatTopLevelFields(body);

        JsonNode messagesNode = body.get("messages");
        if (messagesNode == null || !messagesNode.isArray()
                || messagesNode.isEmpty() || messagesNode.size() > MAX_CHAT_MESSAGES) {
            throw new IllegalArgumentException(
                    "Field 'messages' must be an array of 1 to " + MAX_CHAT_MESSAGES + " messages."
            );
        }
        String lastUserContent = null;
        boolean hasUserMessage = false;
        for (JsonNode messageNode : messagesNode) {
            if (messageNode == null || !messageNode.isObject()) {
                throw new IllegalArgumentException("Each message must be a JSON object.");
            }
            var messageFields = messageNode.fieldNames();
            while (messageFields.hasNext()) {
                String field = messageFields.next();
                if (!"role".equals(field) && !"content".equals(field)) {
                    throw new IllegalArgumentException(
                            "Unknown field '" + safeFieldName(field) + "' is not allowed."
                    );
                }
            }
            JsonNode roleNode = messageNode.get("role");
            if (roleNode == null || !roleNode.isTextual()) {
                throw new IllegalArgumentException(
                        "Field 'role' must be one of: system, user, assistant."
                );
            }
            String role = roleNode.textValue();
            if (!"system".equals(role) && !"user".equals(role) && !"assistant".equals(role)) {
                throw new IllegalArgumentException(
                        "Field 'role' must be one of: system, user, assistant."
                );
            }
            JsonNode contentNode = messageNode.get("content");
            if (contentNode == null || !contentNode.isTextual()) {
                throw new IllegalArgumentException(
                        "Field 'content' must be a string of at most "
                                + MAX_CHAT_CONTENT_CHARS + " characters."
                );
            }
            String content = contentNode.textValue();
            if (content.length() > MAX_CHAT_CONTENT_CHARS) {
                throw new IllegalArgumentException(
                        "Field 'content' must be a string of at most "
                                + MAX_CHAT_CONTENT_CHARS + " characters."
                );
            }
            if ("user".equals(role)) {
                hasUserMessage = true;
                lastUserContent = content;
            }
        }
        if (!hasUserMessage || lastUserContent == null || lastUserContent.isBlank()) {
            throw new IllegalArgumentException(
                    "At least one non-blank user message is required."
            );
        }
        LimitsProperties effectiveLimits = limits == null ? new LimitsProperties() : limits;
        if (lastUserContent.length() > effectiveLimits.maxQueryChars()) {
            throw new IllegalArgumentException(
                    "Question exceeds maximum length of "
                            + effectiveLimits.maxQueryChars() + " characters."
            );
        }

        String model = parseOptionalModel(body.get("model"));
        boolean stream = false;
        JsonNode streamNode = body.get("stream");
        if (streamNode != null && !streamNode.isNull()) {
            if (!streamNode.isBoolean()) {
                throw new IllegalArgumentException("Field 'stream' must be a boolean.");
            }
            stream = streamNode.booleanValue();
        }
        validateChatParameters(body);
        return new ChatInput(model, lastUserContent, stream);
    }

    private static void validateChatTopLevelFields(JsonNode body) {
        var fieldNames = body.fieldNames();
        while (fieldNames.hasNext()) {
            String field = fieldNames.next();
            if (CHAT_FIELDS.contains(field)) {
                continue;
            }
            if (CHAT_UNSUPPORTED_FIELDS.contains(field)) {
                throw new IllegalArgumentException("Field '" + field + "' is not supported.");
            }
            throw new IllegalArgumentException(
                    "Unknown field '" + safeFieldName(field) + "' is not allowed."
            );
        }
    }

    private static void validateChatParameters(JsonNode body) {
        JsonNode streamOptions = body.get("stream_options");
        if (streamOptions != null && !streamOptions.isNull() && !streamOptions.isObject()) {
            throw new IllegalArgumentException("Field 'stream_options' must be a JSON object.");
        }
        for (String field : List.of("temperature", "top_p", "presence_penalty", "frequency_penalty")) {
            JsonNode node = body.get(field);
            if (node == null || node.isNull()) {
                continue;
            }
            if (!node.isNumber() || !Double.isFinite(node.doubleValue())) {
                throw new IllegalArgumentException("Field '" + field + "' must be a finite number.");
            }
        }
        for (String field : List.of("max_tokens", "max_completion_tokens")) {
            JsonNode node = body.get(field);
            if (node == null || node.isNull()) {
                continue;
            }
            if (!node.isIntegralNumber() || node.bigIntegerValue().signum() <= 0) {
                throw new IllegalArgumentException("Field '" + field + "' must be a positive integer.");
            }
        }
        JsonNode seedNode = body.get("seed");
        if (seedNode != null && !seedNode.isNull()) {
            if (!seedNode.isIntegralNumber()) {
                throw invalidSeed();
            }
            BigInteger value = seedNode.bigIntegerValue();
            if (value.compareTo(LONG_MIN) < 0 || value.compareTo(LONG_MAX) > 0) {
                throw invalidSeed();
            }
        }
        JsonNode stopNode = body.get("stop");
        if (stopNode != null && !stopNode.isNull()) {
            if (stopNode.isTextual()) {
                if (stopNode.textValue().length() > MAX_STOP_CHARS) {
                    throw invalidStop();
                }
            } else if (stopNode.isArray()) {
                if (stopNode.isEmpty() || stopNode.size() > MAX_STOP_ITEMS) {
                    throw invalidStop();
                }
                for (JsonNode item : stopNode) {
                    if (item == null || !item.isTextual()
                            || item.textValue().length() > MAX_STOP_CHARS) {
                        throw invalidStop();
                    }
                }
            } else {
                throw invalidStop();
            }
        }
        JsonNode userNode = body.get("user");
        if (userNode != null && !userNode.isNull()) {
            if (!userNode.isTextual() || userNode.textValue().length() > MAX_USER_CHARS) {
                throw new IllegalArgumentException(
                        "Field 'user' must be a string of at most " + MAX_USER_CHARS + " characters."
                );
            }
        }
        JsonNode nNode = body.get("n");
        if (nNode != null && !nNode.isNull()) {
            if (!nNode.isIntegralNumber() || !BigInteger.ONE.equals(nNode.bigIntegerValue())) {
                throw new IllegalArgumentException("Field 'n' must be 1.");
            }
        }
    }

    private static IllegalArgumentException invalidSeed() {
        return new IllegalArgumentException(
                "Field 'seed' must be an integer between -9223372036854775808 and 9223372036854775807."
        );
    }

    private static IllegalArgumentException invalidStop() {
        return new IllegalArgumentException(
                "Field 'stop' must be a string or an array of 1 to "
                        + MAX_STOP_ITEMS + " strings, each at most " + MAX_STOP_CHARS + " characters."
        );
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
