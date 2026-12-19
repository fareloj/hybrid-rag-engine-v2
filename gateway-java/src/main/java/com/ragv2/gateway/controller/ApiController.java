package com.ragv2.gateway.controller;

import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.security.RequestIdentity;
import com.ragv2.gateway.service.GatewayMetrics;
import com.ragv2.gateway.service.RagOrchestrator;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class ApiController {
    private final RagOrchestrator orchestrator;
    private final GatewayMetrics metrics;

    @Autowired
    public ApiController(RagOrchestrator orchestrator, GatewayMetrics metrics) {
        this.orchestrator = orchestrator;
        this.metrics = metrics;
    }

    public ApiController(RagOrchestrator orchestrator) {
        this(orchestrator, null);
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> body = orchestrator.health();
        HttpStatus status = "ok".equals(body.get("status")) ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status).body(body);
    }

    @GetMapping("/documents")
    public List<Dtos.DocumentRecord> listDocuments(HttpServletRequest request) {
        return orchestrator.listDocuments(RequestIdentity.from(request).tenant());
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Dtos.IngestResponse> uploadDocument(@RequestParam("file") MultipartFile file, HttpServletRequest request) throws IOException {
        long startNanos = System.nanoTime();
        try {
            Dtos.IngestResponse response = orchestrator.ingest(
                    RequestIdentity.from(request).tenant(),
                    file.getOriginalFilename(),
                    file.getContentType(),
                    file.getBytes()
            );
            if (metrics != null) {
                metrics.recordIngestOutcome(true, response.timingsMs(),
                        (System.nanoTime() - startNanos) / 1_000_000L);
            }
            return ResponseEntity.status(HttpStatus.CREATED).body(response);
        } catch (RuntimeException ex) {
            if (metrics != null) {
                metrics.recordIngestOutcome(false, null,
                        (System.nanoTime() - startNanos) / 1_000_000L);
            }
            throw ex;
        }
    }

    @DeleteMapping("/documents/{docId}")
    public ResponseEntity<Void> deleteDocument(@PathVariable String docId, HttpServletRequest request) {
        orchestrator.deleteDocument(RequestIdentity.from(request).tenant(), docId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/query")
    public Dtos.QueryResponse query(@RequestBody Dtos.QueryRequest request, HttpServletRequest httpRequest) {
        // Legacy /api/query keeps its existing contract: advanced search fields are ignored/default.
        Dtos.QueryRequest baseRequest = request == null
                ? null
                : new Dtos.QueryRequest(
                        request.question(),
                        request.topK(),
                        request.mode(),
                        request.docIds()
                );
        return orchestrator.query(RequestIdentity.from(httpRequest).tenant(), baseRequest);
    }
}
