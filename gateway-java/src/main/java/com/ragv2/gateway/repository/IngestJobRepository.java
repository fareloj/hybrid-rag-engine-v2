package com.ragv2.gateway.repository;

import com.ragv2.gateway.model.IngestJobRecord;
import com.ragv2.gateway.model.IngestJobStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;

@Repository
public class IngestJobRepository {

    private static final String COLUMNS = """
            job_id, tenant_id, idempotency_key, request_hash, doc_id, filename, content_type,
            size_bytes, metadata_json, payload, status, stage, chunk_count, created,
            error_code, error_message, created_at, updated_at, started_at, finished_at
            """;

    private final JdbcClient jdbc;

    public IngestJobRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(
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
            Instant now
    ) {
        jdbc.sql("""
                INSERT INTO ingest_jobs (
                    job_id, tenant_id, idempotency_key, request_hash, doc_id, filename, content_type,
                    size_bytes, metadata_json, payload, status, stage, chunk_count, created,
                    error_code, error_message, created_at, updated_at, started_at, finished_at
                ) VALUES (
                    :jobId, :tenantId, :idempotencyKey, :requestHash, :docId, :filename, :contentType,
                    :sizeBytes, :metadataJson, :payload, 'QUEUED', NULL, NULL, NULL,
                    NULL, NULL, :createdAt, :createdAt, NULL, NULL
                )
                """)
                .param("jobId", jobId)
                .param("tenantId", tenantId)
                .param("idempotencyKey", idempotencyKey)
                .param("requestHash", requestHash)
                .param("docId", docId)
                .param("filename", filename)
                .param("contentType", contentType)
                .param("sizeBytes", sizeBytes)
                .param("metadataJson", metadataJson == null ? "{}" : metadataJson)
                .param("payload", new SqlParameterValue(Types.BLOB, payload))
                .param("createdAt", Timestamp.from(now))
                .update();
    }

    public Optional<IngestJobRecord> findById(String tenantId, String jobId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM ingest_jobs WHERE tenant_id = :tenantId AND job_id = :jobId")
                .param("tenantId", tenantId)
                .param("jobId", jobId)
                .query(this::mapRow)
                .optional();
    }

    public Optional<IngestJobRecord> findByIdempotencyKey(String tenantId, String idempotencyKey) {
        return jdbc.sql("SELECT " + COLUMNS
                        + " FROM ingest_jobs WHERE tenant_id = :tenantId AND idempotency_key = :idempotencyKey")
                .param("tenantId", tenantId)
                .param("idempotencyKey", idempotencyKey)
                .query(this::mapRow)
                .optional();
    }

    public Optional<IngestJobRecord> findOldestQueued() {
        return jdbc.sql("SELECT " + COLUMNS
                        + " FROM ingest_jobs WHERE status = 'QUEUED' ORDER BY created_at ASC, job_id ASC LIMIT 1")
                .query(this::mapRow)
                .optional();
    }

    public boolean markRunning(String tenantId, String jobId, Instant startedAt) {
        int updated = jdbc.sql("""
                UPDATE ingest_jobs
                SET status = 'RUNNING', started_at = :startedAt, updated_at = :startedAt
                WHERE tenant_id = :tenantId AND job_id = :jobId AND status = 'QUEUED'
                """)
                .param("tenantId", tenantId)
                .param("jobId", jobId)
                .param("startedAt", Timestamp.from(startedAt))
                .update();
        return updated == 1;
    }

    public void updateStage(String tenantId, String jobId, String stage, Instant updatedAt) {
        jdbc.sql("""
                UPDATE ingest_jobs
                SET stage = :stage, updated_at = :updatedAt
                WHERE tenant_id = :tenantId AND job_id = :jobId
                """)
                .param("tenantId", tenantId)
                .param("jobId", jobId)
                .param("stage", stage)
                .param("updatedAt", Timestamp.from(updatedAt))
                .update();
    }

    public void markSucceeded(String tenantId, String jobId, int chunkCount, boolean created, Instant finishedAt) {
        jdbc.sql("""
                UPDATE ingest_jobs
                SET status = 'SUCCEEDED', payload = NULL, stage = NULL,
                    error_code = NULL, error_message = NULL,
                    chunk_count = :chunkCount, created = :created,
                    finished_at = :finishedAt, updated_at = :finishedAt
                WHERE tenant_id = :tenantId AND job_id = :jobId
                """)
                .param("tenantId", tenantId)
                .param("jobId", jobId)
                .param("chunkCount", chunkCount)
                .param("created", created)
                .param("finishedAt", Timestamp.from(finishedAt))
                .update();
    }

    public void markFailed(String tenantId, String jobId, String errorCode, String errorMessage, Instant finishedAt) {
        jdbc.sql("""
                UPDATE ingest_jobs
                SET status = 'FAILED', payload = NULL, stage = NULL,
                    error_code = :errorCode, error_message = :errorMessage,
                    finished_at = :finishedAt, updated_at = :finishedAt
                WHERE tenant_id = :tenantId AND job_id = :jobId
                """)
                .param("tenantId", tenantId)
                .param("jobId", jobId)
                .param("errorCode", errorCode)
                .param("errorMessage", errorMessage)
                .param("finishedAt", Timestamp.from(finishedAt))
                .update();
    }

    public int countQueued() {
        return countByStatus(IngestJobStatus.QUEUED);
    }

    public int countByStatus(IngestJobStatus status) {
        Long total = jdbc.sql("SELECT COUNT(*) FROM ingest_jobs WHERE status = :status")
                .param("status", status.name())
                .query(Long.class)
                .single();
        return total == null ? 0 : total.intValue();
    }

    public int markRunningInterrupted(String errorCode, String errorMessage, Instant now) {
        return jdbc.sql("""
                UPDATE ingest_jobs
                SET status = 'FAILED', payload = NULL, stage = NULL,
                    error_code = :errorCode, error_message = :errorMessage,
                    finished_at = :now, updated_at = :now
                WHERE status = 'RUNNING'
                """)
                .param("errorCode", errorCode)
                .param("errorMessage", errorMessage)
                .param("now", Timestamp.from(now))
                .update();
    }

    public int deleteExpiredTerminal(Instant cutoff) {
        return jdbc.sql("""
                DELETE FROM ingest_jobs
                WHERE status IN ('SUCCEEDED', 'FAILED') AND finished_at < :cutoff
                """)
                .param("cutoff", Timestamp.from(cutoff))
                .update();
    }

    private IngestJobRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        int chunkCountValue = rs.getInt("chunk_count");
        Integer chunkCount = rs.wasNull() ? null : chunkCountValue;
        boolean createdValue = rs.getBoolean("created");
        Boolean created = rs.wasNull() ? null : createdValue;
        return new IngestJobRecord(
                rs.getString("job_id"),
                rs.getString("tenant_id"),
                rs.getString("idempotency_key"),
                rs.getString("request_hash"),
                rs.getString("doc_id"),
                rs.getString("filename"),
                rs.getString("content_type"),
                rs.getLong("size_bytes"),
                rs.getString("metadata_json"),
                rs.getBytes("payload"),
                IngestJobStatus.valueOf(rs.getString("status")),
                rs.getString("stage"),
                chunkCount,
                created,
                rs.getString("error_code"),
                rs.getString("error_message"),
                instantOrNull(rs, "created_at"),
                instantOrNull(rs, "updated_at"),
                instantOrNull(rs, "started_at"),
                instantOrNull(rs, "finished_at")
        );
    }

    private static Instant instantOrNull(ResultSet rs, String column) throws SQLException {
        Object value = rs.getObject(column);
        if (value == null) {
            return null;
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        throw new SQLException("Unsupported timestamp type for column " + column);
    }
}
