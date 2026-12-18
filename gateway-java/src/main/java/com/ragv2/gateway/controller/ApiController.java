package com.ragv2.gateway.controller;

import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.service.RagOrchestrator;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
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

    public ApiController(RagOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> body = orchestrator.health();
        HttpStatus status = "ok".equals(body.get("status")) ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status).body(body);
    }

    @GetMapping("/documents")
    public List<Dtos.DocumentRecord> listDocuments() {
        return orchestrator.listDocuments();
    }

    @PostMapping(value = "/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Dtos.IngestResponse> uploadDocument(@RequestParam("file") MultipartFile file) throws IOException {
        Dtos.IngestResponse response = orchestrator.ingest(
                file.getOriginalFilename(),
                file.getContentType(),
                file.getBytes()
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @DeleteMapping("/documents/{docId}")
    public ResponseEntity<Void> deleteDocument(@PathVariable String docId) {
        orchestrator.deleteDocument(docId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/query")
    public Dtos.QueryResponse query(@RequestBody Dtos.QueryRequest request) {
        return orchestrator.query(request);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(Map.of("detail", ex.getMessage()));
    }

    @ExceptionHandler(UpstreamServiceException.class)
    public ResponseEntity<Map<String, Object>> handleUpstream(UpstreamServiceException ex) {
        int code = (ex.getStatusCode() >= 400 && ex.getStatusCode() < 600) ? ex.getStatusCode() : 502;
        return ResponseEntity.status(code).body(Map.of(
                "service", ex.getService(),
                "detail", ex.getDetail()
        ));
    }
}
