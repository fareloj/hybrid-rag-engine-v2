package com.ragv2.gateway.controller;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.V1Dtos;
import com.ragv2.gateway.service.ApiProblemException;
import com.ragv2.gateway.service.FileSignatureValidator;
import com.ragv2.gateway.service.IngestConcurrencyGuard;
import com.ragv2.gateway.service.IngestJobService;
import com.ragv2.gateway.service.PayloadTooLargeException;
import com.ragv2.gateway.security.RequestIdentity;
import com.ragv2.gateway.service.DocumentCursor;
import com.ragv2.gateway.service.GatewayMetrics;
import com.ragv2.gateway.service.RagOrchestrator;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/v1")
public class V1Controller {
    private static final Logger LOG = LoggerFactory.getLogger(V1Controller.class);
    private static final MediaType YAML = MediaType.parseMediaType("application/yaml");
    private static final long MAX_MULTIPART_REQUEST_BYTES = 25L * 1024 * 1024;

    private final RagOrchestrator orchestrator;
    private final AppProperties appProperties;
    private final LimitsProperties limits;
    private final IngestConcurrencyGuard ingestConcurrencyGuard;
    private final IngestJobService jobService;
    private final ObjectMapper objectMapper;
    private final GatewayMetrics metrics;

    @Autowired
    public V1Controller(
            RagOrchestrator orchestrator,
            AppProperties appProperties,
            LimitsProperties limits,
            IngestConcurrencyGuard ingestConcurrencyGuard,
            IngestJobService jobService,
            ObjectMapper objectMapper,
            GatewayMetrics metrics
    ) {
        this.orchestrator = orchestrator;
        this.appProperties = appProperties;
        this.limits = limits;
        this.ingestConcurrencyGuard = ingestConcurrencyGuard;
        this.jobService = jobService;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
    }

    public V1Controller(
            RagOrchestrator orchestrator,
            AppProperties appProperties,
            LimitsProperties limits,
            IngestConcurrencyGuard ingestConcurrencyGuard,
            IngestJobService jobService,
            ObjectMapper objectMapper
    ) {
        this(orchestrator, appProperties, limits, ingestConcurrencyGuard, jobService, objectMapper, null);
    }

    private record PreparedIngest(
            String docId,
            String filename,
            String contentType,
            byte[] bytes,
            Map<String, String> metadata
    ) {
    }

    @GetMapping("/health")
    public ResponseEntity<V1Dtos.HealthResponse> health() {
        Map<String, Object> health = orchestrator.health();
        boolean healthy = health != null && "ok".equals(health.get("status"));
        long documents = 0L;
        long chunks = 0L;
        Map<String, Object> engineRust = mapValue(health, "engine_rust");
        if (engineRust != null) {
            documents = longValue(engineRust.get("document_count"));
            chunks = longValue(engineRust.get("chunk_count"));
        } else {
            Map<String, Object> gateway = mapValue(health, "gateway");
            documents = longValue(gateway != null ? gateway.get("documents_in_db") : null);
        }
        V1Dtos.HealthResponse body = new V1Dtos.HealthResponse(
                healthy ? "ok" : "degraded",
                documents,
                chunks
        );
        return ResponseEntity.status(healthy ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    @GetMapping("/openapi.yaml")
    public ResponseEntity<Resource> openapi() {
        Resource resource = new ClassPathResource("static/v1/openapi.yaml");
        return ResponseEntity.ok().contentType(YAML).body(resource);
    }

    @PostMapping(value = "/ingest", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<V1Dtos.IngestResponse> ingestJson(@RequestBody JsonNode body, HttpServletRequest httpRequest) {
        IngestOutcomeRecorder recorder = new IngestOutcomeRecorder(metrics);
        try {
            PreparedIngest prepared = prepareJsonIngest(body);
            return ingest(
                    RequestIdentity.from(httpRequest).tenant(),
                    prepared.docId(),
                    prepared.filename(),
                    prepared.contentType(),
                    prepared.bytes(),
                    prepared.metadata(),
                    recorder
            );
        } catch (RuntimeException ex) {
            recorder.failure();
            throw ex;
        }
    }

    @PostMapping(value = "/ingest/jobs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<V1Dtos.IngestJobResponse> ingestJobJson(
            @RequestBody JsonNode body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest httpRequest
    ) {
        PreparedIngest prepared = prepareJsonIngest(body);
        return submitJob(RequestIdentity.from(httpRequest).tenant(), prepared, idempotencyKey);
    }

    private PreparedIngest prepareJsonIngest(JsonNode body) {
        V1Dtos.IngestJsonRequest request = V1Validation.parseIngestJson(body);
        FileSignatureValidator.validateJsonText(request.text());
        byte[] bytes = request.text().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > appProperties.maxFileBytes()) {
            throw new PayloadTooLargeException(
                    "Text exceeds maximum allowed size of " + appProperties.maxFileBytes() + " bytes."
            );
        }
        String contentType = V1Validation.contentTypeForExtension(request.filename());
        return new PreparedIngest(request.docId(), request.filename(), contentType, bytes, request.metadata());
    }

    @PostMapping(value = "/ingest", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<V1Dtos.IngestResponse> ingestMultipart(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "doc_id", required = false) String docId,
            @RequestParam(value = "metadata", required = false) String metadata,
            MultipartHttpServletRequest multipartRequest
    ) {
        IngestOutcomeRecorder recorder = new IngestOutcomeRecorder(metrics);
        try {
            PreparedIngest prepared = prepareMultipartIngest(file, docId, metadata, multipartRequest);
            return ingest(
                    RequestIdentity.from(multipartRequest).tenant(),
                    prepared.docId(),
                    prepared.filename(),
                    prepared.contentType(),
                    prepared.bytes(),
                    prepared.metadata(),
                    recorder
            );
        } catch (RuntimeException ex) {
            recorder.failure();
            throw ex;
        }
    }

    @PostMapping(value = "/ingest/jobs", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<V1Dtos.IngestJobResponse> ingestJobMultipart(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "doc_id", required = false) String docId,
            @RequestParam(value = "metadata", required = false) String metadata,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            MultipartHttpServletRequest multipartRequest
    ) {
        PreparedIngest prepared = prepareMultipartIngest(file, docId, metadata, multipartRequest);
        return submitJob(RequestIdentity.from(multipartRequest).tenant(), prepared, idempotencyKey);
    }

    private PreparedIngest prepareMultipartIngest(
            MultipartFile file,
            String docId,
            String metadata,
            MultipartHttpServletRequest multipartRequest
    ) {
        if (declaredContentLength(multipartRequest) > MAX_MULTIPART_REQUEST_BYTES) {
            throw new PayloadTooLargeException(
                    "Multipart request exceeds maximum allowed size of " + MAX_MULTIPART_REQUEST_BYTES + " bytes."
            );
        }
        rejectUnknownMultipartFields(multipartRequest);
        if (docId != null) {
            V1Validation.validateDocId(docId);
        }
        Map<String, String> parsedMetadata = V1Validation.parseMetadataString(metadata);
        String filename = V1Validation.validateMultipartFilename(file.getOriginalFilename());
        if (file.isEmpty() || file.getSize() == 0) {
            throw new IllegalArgumentException("Uploaded file is empty.");
        }
        if (file.getSize() > appProperties.maxFileBytes()) {
            throw new PayloadTooLargeException(
                    "File exceeds maximum allowed size of " + appProperties.maxFileBytes() + " bytes."
            );
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException ex) {
            throw new IllegalArgumentException("Could not read uploaded file.");
        }
        if (bytes.length == 0) {
            throw new IllegalArgumentException("Uploaded file is empty.");
        }
        if (bytes.length > appProperties.maxFileBytes()) {
            throw new PayloadTooLargeException(
                    "File exceeds maximum allowed size of " + appProperties.maxFileBytes() + " bytes."
            );
        }
        FileSignatureValidator.validateMultipartContent(filename, bytes);
        String contentType = file.getContentType();
        if (contentType == null || contentType.isBlank()) {
            contentType = V1Validation.contentTypeForExtension(filename);
        }
        if (contentType.length() > 128) {
            throw new IllegalArgumentException("Content type exceeds maximum allowed length of 128 characters.");
        }
        return new PreparedIngest(docId, filename, contentType, bytes, parsedMetadata);
    }

    @GetMapping("/ingest/jobs/{job_id}")
    public V1Dtos.IngestJobResponse getIngestJob(
            @PathVariable("job_id") String jobId,
            HttpServletRequest httpRequest
    ) {
        String normalizedJobId = V1Validation.validateJobId(jobId);
        return jobService.get(RequestIdentity.from(httpRequest).tenant(), normalizedJobId);
    }

    private ResponseEntity<V1Dtos.IngestJobResponse> submitJob(
            String tenantId,
            PreparedIngest prepared,
            String idempotencyKey
    ) {
        IngestJobService.Submission submission = jobService.submit(
                tenantId,
                prepared.docId(),
                prepared.filename(),
                prepared.contentType(),
                prepared.bytes(),
                prepared.metadata(),
                idempotencyKey
        );
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.LOCATION, "/v1/ingest/jobs/" + submission.job().jobId());
        if (submission.replayed()) {
            headers.set("Idempotent-Replayed", "true");
            return ResponseEntity.ok().headers(headers).body(submission.job());
        }
        return ResponseEntity.status(HttpStatus.ACCEPTED).headers(headers).body(submission.job());
    }

    @PostMapping(value = "/query", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> query(@RequestBody JsonNode body, HttpServletRequest httpRequest) {
        V1Dtos.QueryRequest request = V1Validation.parseQueryJson(body, limits);
        String tenantId = RequestIdentity.from(httpRequest).tenant();
        Dtos.QueryRequest internal = new Dtos.QueryRequest(
                request.question(),
                request.topK(),
                request.mode(),
                request.docIds(),
                request.metadataFilters(),
                request.vectorWeight(),
                request.bm25Weight(),
                request.rerank(),
                request.rerankLambda()
        );
        if (!Boolean.TRUE.equals(request.stream())) {
            Dtos.QueryResponse response = orchestrator.query(tenantId, internal);
            return ResponseEntity.ok(new V1Dtos.QueryResponse(
                    response.answer(),
                    response.model(),
                    response.mode(),
                    toV1Sources(response.sources())
            ));
        }
        RagOrchestrator.RetrievalResult retrieval = orchestrator.retrieve(tenantId, internal);
        // Record embed/search immediately after retrieval, before any SSE
        // write, so an early client disconnect cannot lose these stages.
        orchestrator.recordRetrievalStages(retrieval);
        String requestId = ProblemDetails.requestId(httpRequest);
        RequestContextFilter.CompletionContext completion =
                RequestContextFilter.captureCompletion(httpRequest);
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .header("X-Accel-Buffering", "no")
                .body((StreamingResponseBody) output ->
                        writeQueryStream(output, retrieval, requestId, completion));
    }

    private static List<V1Dtos.Source> toV1Sources(List<Dtos.SourceCitation> sources) {
        List<V1Dtos.Source> converted = new ArrayList<>();
        if (sources != null) {
            for (Dtos.SourceCitation source : sources) {
                converted.add(new V1Dtos.Source(
                        source.citationId(),
                        source.docId(),
                        source.filename(),
                        source.chunkIndex(),
                        source.snippet(),
                        source.score()
                ));
            }
        }
        return converted;
    }

    private void writeQueryStream(
            OutputStream output,
            RagOrchestrator.RetrievalResult retrieval,
            String requestId,
            RequestContextFilter.CompletionContext completion
    ) {
        try {
            MDC.put("request_id", requestId);
            Map<String, Object> sourcesEvent = new LinkedHashMap<>();
            sourcesEvent.put("mode", retrieval.mode());
            sourcesEvent.put("sources", toV1Sources(retrieval.sources()));
            writeSseEvent(output, "sources", sourcesEvent);

            if (retrieval.hits() == null || retrieval.hits().isEmpty()) {
                Map<String, Object> fallback = new LinkedHashMap<>();
                fallback.put("text", RagOrchestrator.NO_HITS_ANSWER);
                writeSseEvent(output, "delta", fallback);
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("model", null);
                done.put("mode", retrieval.mode());
                done.put("usage", null);
                writeSseEvent(output, "done", done);
                return;
            }

            try {
                orchestrator.streamAnswer(retrieval, new AiPythonClient.StreamHandler() {
                    @Override
                    public void onDelta(String text) {
                        Map<String, Object> delta = new LinkedHashMap<>();
                        delta.put("text", text);
                        writeSseEvent(output, "delta", delta);
                    }

                    @Override
                    public void onDone(String model, Map<String, Object> usage) {
                        Map<String, Object> done = new LinkedHashMap<>();
                        done.put("model", model);
                        done.put("mode", retrieval.mode());
                        done.put("usage", usage);
                        writeSseEvent(output, "done", done);
                    }
                });
            } catch (StreamClientDisconnectedException ex) {
                // Client disconnected: stop silently without an error event or done chunk.
                return;
            } catch (RuntimeException ex) {
                LOG.warn(
                        "Query stream failed request_id={} error_type={}",
                        requestId,
                        ex.getClass().getSimpleName()
                );
                try {
                    Map<String, Object> error = new LinkedHashMap<>();
                    error.put("code", "upstream_unavailable");
                    error.put("detail", "Upstream generation failed.");
                    writeSseEvent(output, "error", error);
                } catch (StreamClientDisconnectedException ignored) {
                    // Client went away while writing the error event.
                } catch (RuntimeException ignored) {
                    // Do not propagate write failures on a dead socket.
                }
            }
        } catch (StreamClientDisconnectedException ex) {
            // Client disconnected while writing initial events: stop silently.
        } finally {
            try {
                completion.logCompleted(200);
            } finally {
                MDC.remove("request_id");
            }
        }
    }

    private void writeSseEvent(OutputStream output, String event, Map<String, Object> data) {
        String json;
        try {
            json = objectMapper.writeValueAsString(data);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize SSE event.", ex);
        }
        byte[] payload = ("event: " + event + "\ndata: " + json + "\n\n")
                .getBytes(StandardCharsets.UTF_8);
        try {
            output.write(payload);
            output.flush();
        } catch (IOException ex) {
            throw new StreamClientDisconnectedException("Client disconnected while streaming response.", ex);
        }
    }

    @GetMapping("/documents")
    public ResponseEntity<List<V1Dtos.Document>> listDocuments(
            @RequestParam(value = "limit", required = false) Integer limit,
            @RequestParam(value = "cursor", required = false) String cursor,
            HttpServletRequest request
    ) {
        if (limit == null && cursor != null) {
            throw new IllegalArgumentException("cursor requires limit.");
        }
        if (limit != null && (limit < 1 || limit > 200)) {
            throw new IllegalArgumentException("limit must be between 1 and 200.");
        }
        DocumentCursor.Cursor decodedCursor = cursor == null ? null : DocumentCursor.decode(cursor);
        String tenantId = RequestIdentity.from(request).tenant();
        int totalCount = orchestrator.countDocuments(tenantId);
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Total-Count", Integer.toString(totalCount));

        List<Dtos.DocumentRecord> records;
        if (limit == null) {
            records = orchestrator.listDocuments(tenantId);
        } else {
            records = orchestrator.listDocumentPage(
                    tenantId,
                    decodedCursor == null ? null : decodedCursor.createdAt(),
                    decodedCursor == null ? null : decodedCursor.docId(),
                    limit + 1
            );
        }
        if (records == null) {
            records = List.of();
        }
        List<Dtos.DocumentRecord> pageRecords = records;
        boolean hasMore = false;
        if (limit != null && records.size() > limit) {
            hasMore = true;
            pageRecords = records.subList(0, limit);
        }
        List<V1Dtos.Document> body = pageRecords.stream().map(V1Controller::toV1Document).toList();
        if (hasMore && !pageRecords.isEmpty()) {
            Dtos.DocumentRecord last = pageRecords.get(pageRecords.size() - 1);
            String nextCursor = DocumentCursor.encode(last.createdAt(), last.docId());
            headers.set(
                    HttpHeaders.LINK,
                    "</v1/documents?limit=" + limit + "&cursor=" + nextCursor + ">; rel=\"next\""
            );
        }
        return ResponseEntity.ok().headers(headers).body(body);
    }

    @GetMapping("/documents/{doc_id}")
    public V1Dtos.Document getDocument(@PathVariable("doc_id") String docId, HttpServletRequest request) {
        V1Validation.validateDocId(docId);
        return orchestrator.findDocument(RequestIdentity.from(request).tenant(), docId)
                .map(V1Controller::toV1Document)
                .orElseThrow(() -> new ApiProblemException(HttpStatus.NOT_FOUND, "not_found", "Document not found."));
    }

    @DeleteMapping("/documents/{doc_id}")
    public ResponseEntity<Void> deleteDocument(@PathVariable("doc_id") String docId, HttpServletRequest request) {
        V1Validation.validateDocId(docId);
        if (!orchestrator.deleteDocumentIfPresent(RequestIdentity.from(request).tenant(), docId)) {
            throw new ApiProblemException(HttpStatus.NOT_FOUND, "not_found", "Document not found.");
        }
        return ResponseEntity.noContent().build();
    }

    private ResponseEntity<V1Dtos.IngestResponse> ingest(
            String tenantId,
            String docId,
            String filename,
            String contentType,
            byte[] bytes,
            Map<String, String> metadata,
            IngestOutcomeRecorder recorder
    ) {
        if (!ingestConcurrencyGuard.tryAcquire()) {
            recorder.failure();
            throw new ApiProblemException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "service_unavailable",
                    "Another ingest is in progress. Try again later.",
                    Map.of("Retry-After", "1")
            );
        }
        try {
            RagOrchestrator.IngestOutcome outcome =
                    orchestrator.ingestWithDocId(tenantId, docId, filename, contentType, bytes, metadata);
            Dtos.DocumentRecord document = outcome.response().document();
            String status = document.status() == null ? "ready" : lowerStatus(document.status());
            V1Dtos.IngestResponse response = new V1Dtos.IngestResponse(
                    document.docId(),
                    document.filename(),
                    status,
                    document.chunkCount(),
                    outcome.created()
            );
            HttpStatus httpStatus = outcome.created() ? HttpStatus.CREATED : HttpStatus.OK;
            ResponseEntity<V1Dtos.IngestResponse> result = ResponseEntity.status(httpStatus).body(response);
            recorder.success(outcome.response().timingsMs());
            return result;
        } catch (RuntimeException ex) {
            recorder.failure();
            throw ex;
        } finally {
            ingestConcurrencyGuard.release();
        }
    }

    private static V1Dtos.Document toV1Document(Dtos.DocumentRecord record) {
        return new V1Dtos.Document(
                record.docId(),
                record.filename(),
                record.contentType(),
                record.sizeBytes(),
                record.status() == null ? null : lowerStatus(record.status()),
                record.chunkCount(),
                record.createdAt(),
                record.metadata() == null ? Map.of() : record.metadata()
        );
    }

    private static String lowerStatus(String status) {
        return status.toLowerCase(Locale.ROOT);
    }

    private static void rejectUnknownMultipartFields(MultipartHttpServletRequest request) {
        Set<String> parameterNames = request.getParameterMap().keySet();
        for (String name : parameterNames) {
            if (!"doc_id".equals(name) && !"metadata".equals(name)) {
                throw new IllegalArgumentException("Unknown field '" + safeFieldName(name) + "' is not allowed.");
            }
        }
        Set<String> fileNames = request.getFileMap().keySet();
        for (String name : fileNames) {
            if (!"file".equals(name)) {
                throw new IllegalArgumentException("Unknown field '" + safeFieldName(name) + "' is not allowed.");
            }
        }
    }

    private static String safeFieldName(String field) {
        return field != null && field.matches("[A-Za-z0-9_.-]{1,64}") ? field : "<invalid>";
    }

    private static long declaredContentLength(MultipartHttpServletRequest request) {
        long contentLength = request.getContentLengthLong();
        String header = request.getHeader("Content-Length");
        if (header != null && !header.isBlank()) {
            try {
                contentLength = Math.max(contentLength, Long.parseLong(header.trim()));
            } catch (NumberFormatException ignored) {
                // Invalid Content-Length is ignored here; the container rejects malformed framing.
            }
        }
        return contentLength;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapValue(Map<String, Object> map, String key) {
        if (map == null) {
            return null;
        }
        Object value = map.get(key);
        return value instanceof Map<?, ?> ? (Map<String, Object>) value : null;
    }

    private static long longValue(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }
}
