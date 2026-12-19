CREATE TABLE documents_v2 (
    tenant_id VARCHAR(64) NOT NULL DEFAULT 'default',
    doc_id VARCHAR(64) NOT NULL,
    filename VARCHAR(255) NOT NULL,
    content_type VARCHAR(128),
    size_bytes BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    chunk_count INT NOT NULL DEFAULT 0,
    error_message TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (tenant_id, doc_id)
);

INSERT INTO documents_v2 (tenant_id, doc_id, filename, content_type, size_bytes, status, chunk_count, error_message, created_at)
SELECT 'default', doc_id, filename, content_type, size_bytes, status, chunk_count, error_message, created_at
FROM documents;

DROP TABLE documents;

ALTER TABLE documents_v2 RENAME TO documents;

CREATE INDEX ix_documents_tenant_created ON documents (tenant_id, created_at DESC);
