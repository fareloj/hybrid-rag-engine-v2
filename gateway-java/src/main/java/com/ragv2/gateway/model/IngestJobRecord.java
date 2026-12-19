package com.ragv2.gateway.model;

import java.time.Instant;

public record IngestJobRecord(
        String jobId,
        String tenantId,
        String idempotencyKey,
        String requestHash,
        String docId,
        String filename,
        String contentType,
        long sizeBytes,
        String metadataJson,
        byte[] payload,
        IngestJobStatus status,
        String stage,
        Integer chunkCount,
        Boolean created,
        String errorCode,
        String errorMessage,
        Instant createdAt,
        Instant updatedAt,
        Instant startedAt,
        Instant finishedAt
) {
    public IngestJobRecord {
        payload = payload == null ? null : payload.clone();
    }

    @Override
    public byte[] payload() {
        return payload == null ? null : payload.clone();
    }
}
