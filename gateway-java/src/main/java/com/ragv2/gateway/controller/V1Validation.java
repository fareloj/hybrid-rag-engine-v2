package com.ragv2.gateway.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.model.V1Dtos;
import com.ragv2.gateway.service.ApiProblemException;
import com.ragv2.gateway.service.MetadataJson;
import org.springframework.http.HttpStatus;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class V1Validation {
    public static final Pattern DOC_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    public static final Pattern JOB_ID_PATTERN =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Set<String> JSON_INGEST_EXTENSIONS = Set.of(".md", ".txt");
    private static final Set<String> MULTIPART_EXTENSIONS =
            Set.of(".pdf", ".md", ".txt", ".png", ".jpg", ".jpeg", ".webp");
    private static final Set<String> VALID_MODES = Set.of("hybrid", "vector", "bm25");
    private static final Pattern SAFE_FIELD_NAME = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");
    private static final Pattern METADATA_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final int MAX_METADATA_ENTRIES = 32;
    private static final int MAX_METADATA_VALUE_LENGTH = 256;
    private static final int MAX_METADATA_JSON_BYTES = 4096;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> INGEST_JSON_FIELDS = Set.of("text", "filename", "doc_id", "metadata");
    private static final Set<String> QUERY_FIELDS = Set.of(
            "question", "top_k", "mode", "doc_ids", "metadata_filters",
            "vector_weight", "bm25_weight", "rerank", "rerank_lambda", "stream"
    );

    private V1Validation() {
    }

    public static V1Dtos.IngestJsonRequest parseIngestJson(JsonNode body) {
        requireObject(body);
        rejectUnknownFields(body, INGEST_JSON_FIELDS);

        JsonNode textNode = body.get("text");
        if (textNode == null || textNode.isNull()) {
            throw new IllegalArgumentException("Field 'text' is required.");
        }
        if (!textNode.isTextual()) {
            throw new IllegalArgumentException("Field 'text' must be a string.");
        }
        String text = textNode.textValue();
        if (text.isBlank()) {
            throw new IllegalArgumentException("Text must not be empty.");
        }

        String filename = "notes.md";
        JsonNode filenameNode = body.get("filename");
        if (filenameNode != null && !filenameNode.isNull()) {
            if (!filenameNode.isTextual()) {
                throw new IllegalArgumentException("Field 'filename' must be a string.");
            }
            filename = validateJsonFilename(filenameNode.textValue());
        }

        String docId = null;
        JsonNode docIdNode = body.get("doc_id");
        if (docIdNode != null && !docIdNode.isNull()) {
            if (!docIdNode.isTextual()) {
                throw new IllegalArgumentException("Field 'doc_id' must be a string.");
            }
            docId = validateDocId(docIdNode.textValue());
        }
        Map<String, String> metadata = parseMetadata(body.get("metadata"));
        return new V1Dtos.IngestJsonRequest(text, filename, docId, metadata);
    }

    public static Map<String, String> parseMetadata(JsonNode node) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("Field 'metadata' must be a JSON object with string values.");
        }
        return validateMetadataObject(node, "metadata");
    }

    public static Map<String, String> parseMetadataString(String raw) {
        if (raw == null) {
            return Map.of();
        }
        if (raw.isBlank()) {
            throw new IllegalArgumentException("Field 'metadata' must be a JSON object with string values.");
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(raw);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Field 'metadata' must be a JSON object with string values.");
        }
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("Field 'metadata' must be a JSON object with string values.");
        }
        return validateMetadataObject(node, "metadata");
    }

    public static Map<String, String> validateMetadataFilter(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("Field 'metadata_filters' must be a JSON object with string values.");
        }
        if (node.isEmpty()) {
            return null;
        }
        return validateMetadataObject(node, "metadata_filters");
    }

    private static Map<String, String> validateMetadataObject(JsonNode node, String fieldName) {
        if (node.size() > MAX_METADATA_ENTRIES) {
            throw new IllegalArgumentException(
                    "Field '" + fieldName + "' must not contain more than " + MAX_METADATA_ENTRIES + " entries."
            );
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        var fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if (key == null || !METADATA_KEY_PATTERN.matcher(key).matches()) {
                throw new IllegalArgumentException(
                        "Field '" + fieldName + "' contains an invalid key. Keys must match ^[A-Za-z0-9._-]{1,64}$."
                );
            }
            JsonNode valueNode = entry.getValue();
            if (valueNode == null || !valueNode.isTextual()) {
                throw new IllegalArgumentException(
                        "Field '" + fieldName + "' values must be strings."
                );
            }
            String value = valueNode.textValue();
            if (value.codePointCount(0, value.length()) > MAX_METADATA_VALUE_LENGTH) {
                throw new IllegalArgumentException(
                        "Field '" + fieldName + "' values must be at most " + MAX_METADATA_VALUE_LENGTH + " characters."
                );
            }
            for (int i = 0; i < value.length(); i++) {
                if (Character.isISOControl(value.charAt(i))) {
                    throw new IllegalArgumentException(
                            "Field '" + fieldName + "' values must not contain control characters."
                    );
                }
            }
            metadata.put(key, value);
        }
        if (metadata.isEmpty()) {
            return Map.of();
        }
        int serializedBytes = MetadataJson.write(metadata).getBytes(StandardCharsets.UTF_8).length;
        if (serializedBytes > MAX_METADATA_JSON_BYTES) {
            throw new IllegalArgumentException(
                    "Field '" + fieldName + "' exceeds maximum serialized size of "
                            + MAX_METADATA_JSON_BYTES + " bytes."
            );
        }
        return Collections.unmodifiableMap(metadata);
    }

    public static V1Dtos.QueryRequest parseQueryJson(JsonNode body, LimitsProperties limits) {
        requireObject(body);
        rejectUnknownFields(body, QUERY_FIELDS);

        JsonNode questionNode = body.get("question");
        if (questionNode == null || questionNode.isNull()) {
            throw new IllegalArgumentException("Field 'question' is required.");
        }
        if (!questionNode.isTextual()) {
            throw new IllegalArgumentException("Field 'question' must be a string.");
        }
        String question = questionNode.textValue();
        if (question.isBlank()) {
            throw new IllegalArgumentException("Question must not be empty.");
        }
        if (question.length() > limits.maxQueryChars()) {
            throw new IllegalArgumentException(
                    "Question exceeds maximum length of " + limits.maxQueryChars() + " characters."
            );
        }

        int topK = 5;
        JsonNode topKNode = body.get("top_k");
        if (topKNode != null && !topKNode.isNull()) {
            if (!topKNode.isIntegralNumber()) {
                throw new IllegalArgumentException("Field 'top_k' must be an integer.");
            }
            BigInteger value = topKNode.bigIntegerValue();
            if (value.compareTo(BigInteger.ONE) <= 0) {
                topK = 1;
            } else if (value.compareTo(BigInteger.valueOf(20)) >= 0) {
                topK = 20;
            } else {
                topK = value.intValue();
            }
        }

        String mode = "hybrid";
        JsonNode modeNode = body.get("mode");
        if (modeNode != null && !modeNode.isNull()) {
            if (!modeNode.isTextual()) {
                throw new IllegalArgumentException("Field 'mode' must be a string.");
            }
            String rawMode = modeNode.textValue();
            if (!rawMode.isBlank()) {
                mode = rawMode.trim().toLowerCase(Locale.ROOT);
            }
        }
        if (!VALID_MODES.contains(mode)) {
            throw new IllegalArgumentException("Invalid mode. Allowed: hybrid, vector, bm25.");
        }

        List<String> docIds = null;
        JsonNode docIdsNode = body.get("doc_ids");
        if (docIdsNode != null && !docIdsNode.isNull()) {
            if (!docIdsNode.isArray()) {
                throw new IllegalArgumentException("Field 'doc_ids' must be an array of strings.");
            }
            if (docIdsNode.size() > limits.maxDocIds()) {
                throw new IllegalArgumentException("Too many doc_ids. Maximum is " + limits.maxDocIds() + ".");
            }
            List<String> ids = new ArrayList<>(docIdsNode.size());
            for (JsonNode idNode : docIdsNode) {
                if (idNode == null || idNode.isNull() || !idNode.isTextual()) {
                    throw new IllegalArgumentException(
                            "Each doc_id must be a non-empty string of at most 64 characters."
                    );
                }
                String id = idNode.textValue();
                if (id.isEmpty() || id.length() > 64) {
                    throw new IllegalArgumentException(
                            "Each doc_id must be a non-empty string of at most 64 characters."
                    );
                }
                ids.add(id);
            }
            docIds = ids.isEmpty() ? null : ids;
        }

        Map<String, String> metadataFilters = validateMetadataFilter(body.get("metadata_filters"));
        Double vectorWeight = parseOptionalWeight(body.get("vector_weight"), "vector_weight");
        Double bm25Weight = parseOptionalWeight(body.get("bm25_weight"), "bm25_weight");
        double effectiveVectorWeight = vectorWeight == null ? 1.0 : vectorWeight;
        double effectiveBm25Weight = bm25Weight == null ? 1.0 : bm25Weight;
        if (effectiveVectorWeight + effectiveBm25Weight <= 0.0) {
            throw new IllegalArgumentException(
                    "vector_weight and bm25_weight must be between 0 and 100 with a positive sum."
            );
        }

        String rerank = "none";
        JsonNode rerankNode = body.get("rerank");
        if (rerankNode != null && !rerankNode.isNull()) {
            if (!rerankNode.isTextual()) {
                throw new IllegalArgumentException("Field 'rerank' must be a string.");
            }
            String parsedRerank = rerankNode.textValue().trim().toLowerCase(Locale.ROOT);
            if (!parsedRerank.equals("none") && !parsedRerank.equals("mmr")) {
                throw new IllegalArgumentException("Invalid rerank. Allowed: none, mmr.");
            }
            rerank = parsedRerank;
        }
        if ("mmr".equals(rerank) && "bm25".equals(mode)) {
            throw new IllegalArgumentException("rerank=mmr requires vector or hybrid mode");
        }
        Double rerankLambda = null;
        JsonNode lambdaNode = body.get("rerank_lambda");
        if (lambdaNode != null && !lambdaNode.isNull()) {
            if (!"mmr".equals(rerank)) {
                throw new IllegalArgumentException("rerank_lambda requires rerank=mmr");
            }
            if (!lambdaNode.isNumber()) {
                throw new IllegalArgumentException("Field 'rerank_lambda' must be a number.");
            }
            double value = lambdaNode.doubleValue();
            if (!Double.isFinite(value) || value < 0.0 || value > 1.0) {
                throw new IllegalArgumentException("rerank_lambda must be between 0 and 1.");
            }
            rerankLambda = value;
        }
        if ("mmr".equals(rerank) && rerankLambda == null) {
            rerankLambda = 0.7;
        }
        boolean stream = false;
        JsonNode streamNode = body.get("stream");
        if (streamNode != null && !streamNode.isNull()) {
            if (!streamNode.isBoolean()) {
                throw new IllegalArgumentException("Field 'stream' must be a boolean.");
            }
            stream = streamNode.booleanValue();
        }
        return new V1Dtos.QueryRequest(
                question,
                topK,
                mode,
                docIds,
                metadataFilters,
                vectorWeight,
                bm25Weight,
                rerank,
                rerankLambda,
                stream
        );
    }

    private static Double parseOptionalWeight(JsonNode node, String fieldName) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isNumber()) {
            throw new IllegalArgumentException("Field '" + fieldName + "' must be a number.");
        }
        double value = node.doubleValue();
        if (!Double.isFinite(value) || value < 0.0 || value > 100.0) {
            throw new IllegalArgumentException(
                    "vector_weight and bm25_weight must be between 0 and 100 with a positive sum."
            );
        }
        return value;
    }

    public static String validateDocId(String docId) {
        if (docId == null || ".".equals(docId) || "..".equals(docId)
                || !DOC_ID_PATTERN.matcher(docId).matches()) {
            throw new IllegalArgumentException(
                    "Invalid document id. Use 1-64 characters from A-Z, a-z, 0-9, '.', '_' or '-'."
            );
        }
        return docId;
    }

    public static String validateJobId(String jobId) {
        if (jobId == null || jobId.length() != 36 || !JOB_ID_PATTERN.matcher(jobId).matches()) {
            throw new IllegalArgumentException("Invalid job id. Use a canonical UUID.");
        }
        // Stored job ids are lowercase; normalize so uppercase hex still finds the job.
        return jobId.toLowerCase(Locale.ROOT);
    }

    public static String validateJsonFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new IllegalArgumentException("Filename must not be empty.");
        }
        if (filename.length() > 255) {
            throw new IllegalArgumentException("Filename exceeds maximum allowed length of 255 characters.");
        }
        rejectPathOrControl(filename);
        int dot = filename.lastIndexOf('.');
        String ext = dot >= 0 ? filename.substring(dot).toLowerCase(Locale.ROOT) : "";
        if (dot <= 0 || !JSON_INGEST_EXTENSIONS.contains(ext)) {
            throw new IllegalArgumentException(
                    "Invalid filename. JSON ingest supports only .md and .txt filenames."
            );
        }
        return filename;
    }

    public static String validateMultipartFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            throw new IllegalArgumentException("Filename is required.");
        }
        if (filename.length() > 255) {
            throw new IllegalArgumentException("Filename exceeds maximum allowed length of 255 characters.");
        }
        rejectPathOrControl(filename);
        int dot = filename.lastIndexOf('.');
        String ext = dot >= 0 ? filename.substring(dot).toLowerCase(Locale.ROOT) : "";
        if (dot <= 0 || !MULTIPART_EXTENSIONS.contains(ext)) {
            throw new ApiProblemException(
                    HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                    "unsupported_media_type",
                    "Unsupported file type. Supported: .pdf, .md, .txt, .png, .jpg, .jpeg, .webp."
            );
        }
        return filename;
    }

    public static String contentTypeForExtension(String filename) {
        int dot = filename != null ? filename.lastIndexOf('.') : -1;
        String ext = dot >= 0 ? filename.substring(dot).toLowerCase(Locale.ROOT) : "";
        return switch (ext) {
            case ".md" -> "text/markdown";
            case ".txt" -> "text/plain";
            case ".pdf" -> "application/pdf";
            case ".png" -> "image/png";
            case ".jpg", ".jpeg" -> "image/jpeg";
            case ".webp" -> "image/webp";
            default -> "application/octet-stream";
        };
    }

    private static void rejectPathOrControl(String filename) {
        for (int i = 0; i < filename.length(); i++) {
            char c = filename.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || Character.isISOControl(c)) {
                throw new IllegalArgumentException(
                        "Filename must not contain path separators or control characters."
                );
            }
        }
    }

    private static void requireObject(JsonNode body) {
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object.");
        }
    }

    private static void rejectUnknownFields(JsonNode body, Set<String> allowed) {
        var fieldNames = body.fieldNames();
        while (fieldNames.hasNext()) {
            String field = fieldNames.next();
            if (!allowed.contains(field)) {
                String safeName = SAFE_FIELD_NAME.matcher(field).matches() ? field : "<invalid>";
                throw new IllegalArgumentException("Unknown field '" + safeName + "' is not allowed.");
            }
        }
    }
}
