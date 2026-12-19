package com.ragv2.gateway.repository;

import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.service.MetadataJson;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

@Repository
public class DocumentRepository {
    private static final Instant MIN_CURSOR_INSTANT =
            LocalDate.of(0, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant();
    private static final Instant MAX_CURSOR_INSTANT_EXCLUSIVE =
            LocalDate.of(10000, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant();

    private final JdbcClient jdbc;

    public DocumentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insertProcessing(String tenantId, String docId, String filename, String contentType, long sizeBytes) {
        insertProcessing(tenantId, docId, filename, contentType, sizeBytes, "{}");
    }

    public void insertProcessing(
            String tenantId,
            String docId,
            String filename,
            String contentType,
            long sizeBytes,
            String metadataJson
    ) {
        jdbc.sql("""
                INSERT INTO documents (tenant_id, doc_id, filename, content_type, size_bytes, status, chunk_count, error_message, created_at, metadata_json)
                VALUES (:tenantId, :docId, :filename, :contentType, :sizeBytes, 'PROCESSING', 0, NULL, :createdAt, :metadataJson)
                """)
                .param("tenantId", tenantId)
                .param("docId", docId)
                .param("filename", filename)
                .param("contentType", contentType)
                .param("sizeBytes", sizeBytes)
                .param("createdAt", Timestamp.from(Instant.now()))
                .param("metadataJson", metadataJson == null ? "{}" : metadataJson)
                .update();
    }

    public int updateReady(String tenantId, String docId, String filename, String contentType, long sizeBytes, int chunkCount) {
        return updateReady(tenantId, docId, filename, contentType, sizeBytes, chunkCount, "{}");
    }

    public int updateReady(
            String tenantId,
            String docId,
            String filename,
            String contentType,
            long sizeBytes,
            int chunkCount,
            String metadataJson
    ) {
        return jdbc.sql("""
                UPDATE documents
                SET filename = :filename,
                    content_type = :contentType,
                    size_bytes = :sizeBytes,
                    status = 'READY',
                    chunk_count = :chunkCount,
                    error_message = NULL,
                    metadata_json = :metadataJson
                WHERE tenant_id = :tenantId AND doc_id = :docId
                """)
                .param("tenantId", tenantId)
                .param("docId", docId)
                .param("filename", filename)
                .param("contentType", contentType)
                .param("sizeBytes", sizeBytes)
                .param("chunkCount", chunkCount)
                .param("metadataJson", metadataJson == null ? "{}" : metadataJson)
                .update();
    }

    public void markReady(String tenantId, String docId, int chunkCount) {
        jdbc.sql("""
                UPDATE documents
                SET status = 'READY', chunk_count = :chunkCount, error_message = NULL
                WHERE tenant_id = :tenantId AND doc_id = :docId
                """)
                .param("tenantId", tenantId)
                .param("docId", docId)
                .param("chunkCount", chunkCount)
                .update();
    }

    public void markFailed(String tenantId, String docId, String errorMessage) {
        String truncated = errorMessage == null ? "Unknown error" : errorMessage.substring(0, Math.min(errorMessage.length(), 1000));
        jdbc.sql("""
                UPDATE documents
                SET status = 'FAILED', error_message = :errorMessage
                WHERE tenant_id = :tenantId AND doc_id = :docId
                """)
                .param("tenantId", tenantId)
                .param("docId", docId)
                .param("errorMessage", truncated)
                .update();
    }

    public Optional<Dtos.DocumentRecord> findById(String tenantId, String docId) {
        if (jdbc == null) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT * FROM documents WHERE tenant_id = :tenantId AND doc_id = :docId")
                .param("tenantId", tenantId)
                .param("docId", docId)
                .query(this::mapRow)
                .optional();
    }

    public List<Dtos.DocumentRecord> findAll(String tenantId) {
        return jdbc.sql("SELECT * FROM documents WHERE tenant_id = :tenantId ORDER BY created_at DESC, doc_id DESC")
                .param("tenantId", tenantId)
                .query(this::mapRow)
                .list();
    }

    public List<Dtos.DocumentRecord> findPage(
            String tenantId,
            Instant beforeCreatedAt,
            String beforeDocId,
            int fetchLimit
    ) {
        if (beforeCreatedAt != null && beforeDocId != null) {
            return jdbc.sql("""
                    SELECT * FROM documents
                    WHERE tenant_id = :tenantId
                      AND (created_at < :beforeCreatedAt
                           OR (created_at = :beforeCreatedAt AND doc_id < :beforeDocId))
                    ORDER BY created_at DESC, doc_id DESC
                    LIMIT :fetchLimit
                    """)
                    .param("tenantId", tenantId)
                    .param("beforeCreatedAt", cursorTimestamp(beforeCreatedAt))
                    .param("beforeDocId", beforeDocId)
                    .param("fetchLimit", fetchLimit)
                    .query(this::mapRow)
                    .list();
        }
        return jdbc.sql("""
                SELECT * FROM documents
                WHERE tenant_id = :tenantId
                ORDER BY created_at DESC, doc_id DESC
                LIMIT :fetchLimit
                """)
                .param("tenantId", tenantId)
                .param("fetchLimit", fetchLimit)
                .query(this::mapRow)
                .list();
    }

    public int count(String tenantId) {
        if (jdbc == null) {
            return findAll(tenantId).size();
        }
        Long total = jdbc.sql("SELECT COUNT(*) FROM documents WHERE tenant_id = :tenantId")
                .param("tenantId", tenantId)
                .query(Long.class)
                .single();
        return total == null ? 0 : total.intValue();
    }

    public int countAll() {
        if (jdbc == null) {
            return 0;
        }
        Long total = jdbc.sql("SELECT COUNT(*) FROM documents")
                .query(Long.class)
                .single();
        return total == null ? 0 : total.intValue();
    }

    public int deleteById(String tenantId, String docId) {
        return jdbc.sql("DELETE FROM documents WHERE tenant_id = :tenantId AND doc_id = :docId")
                .param("tenantId", tenantId)
                .param("docId", docId)
                .update();
    }

    private static Timestamp cursorTimestamp(Instant instant) {
        if (instant.isBefore(MIN_CURSOR_INSTANT) || !instant.isBefore(MAX_CURSOR_INSTANT_EXCLUSIVE)) {
            throw new IllegalArgumentException("Invalid pagination cursor.");
        }
        try {
            return Timestamp.from(instant);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid pagination cursor.");
        }
    }

    private Dtos.DocumentRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
        Timestamp ts = rs.getTimestamp("created_at");
        return new Dtos.DocumentRecord(
                rs.getString("doc_id"),
                rs.getString("filename"),
                rs.getString("content_type"),
                rs.getLong("size_bytes"),
                rs.getString("status"),
                rs.getInt("chunk_count"),
                rs.getString("error_message"),
                ts != null ? ts.toInstant() : Instant.EPOCH,
                MetadataJson.read(rs.getString("metadata_json"))
        );
    }
}
