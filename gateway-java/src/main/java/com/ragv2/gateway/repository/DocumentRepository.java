package com.ragv2.gateway.repository;

import com.ragv2.gateway.model.Dtos;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class DocumentRepository {
    private final JdbcClient jdbc;

    public DocumentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void insertProcessing(String docId, String filename, String contentType, long sizeBytes) {
        jdbc.sql("""
                INSERT INTO documents (doc_id, filename, content_type, size_bytes, status, chunk_count, error_message, created_at)
                VALUES (:docId, :filename, :contentType, :sizeBytes, 'PROCESSING', 0, NULL, :createdAt)
                """)
                .param("docId", docId)
                .param("filename", filename)
                .param("contentType", contentType)
                .param("sizeBytes", sizeBytes)
                .param("createdAt", Timestamp.from(Instant.now()))
                .update();
    }

    public int updateReady(String docId, String filename, String contentType, long sizeBytes, int chunkCount) {
        return jdbc.sql("""
                UPDATE documents
                SET filename = :filename,
                    content_type = :contentType,
                    size_bytes = :sizeBytes,
                    status = 'READY',
                    chunk_count = :chunkCount,
                    error_message = NULL
                WHERE doc_id = :docId
                """)
                .param("docId", docId)
                .param("filename", filename)
                .param("contentType", contentType)
                .param("sizeBytes", sizeBytes)
                .param("chunkCount", chunkCount)
                .update();
    }

    public void markReady(String docId, int chunkCount) {
        jdbc.sql("""
                UPDATE documents
                SET status = 'READY', chunk_count = :chunkCount, error_message = NULL
                WHERE doc_id = :docId
                """)
                .param("docId", docId)
                .param("chunkCount", chunkCount)
                .update();
    }

    public void markFailed(String docId, String errorMessage) {
        String truncated = errorMessage == null ? "Unknown error" : errorMessage.substring(0, Math.min(errorMessage.length(), 1000));
        jdbc.sql("""
                UPDATE documents
                SET status = 'FAILED', error_message = :errorMessage
                WHERE doc_id = :docId
                """)
                .param("docId", docId)
                .param("errorMessage", truncated)
                .update();
    }

    public Optional<Dtos.DocumentRecord> findById(String docId) {
        if (jdbc == null) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT * FROM documents WHERE doc_id = :docId")
                .param("docId", docId)
                .query(this::mapRow)
                .optional();
    }

    public List<Dtos.DocumentRecord> findAll() {
        return jdbc.sql("SELECT * FROM documents ORDER BY created_at DESC")
                .query(this::mapRow)
                .list();
    }

    public int count() {
        if (jdbc == null) {
            return findAll().size();
        }
        Long total = jdbc.sql("SELECT COUNT(*) FROM documents")
                .query(Long.class)
                .single();
        return total == null ? 0 : total.intValue();
    }

    public int deleteById(String docId) {
        return jdbc.sql("DELETE FROM documents WHERE doc_id = :docId")
                .param("docId", docId)
                .update();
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
                ts != null ? ts.toInstant() : Instant.EPOCH
        );
    }
}
