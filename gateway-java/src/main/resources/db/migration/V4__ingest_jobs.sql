CREATE TABLE ingest_jobs (
    job_id VARCHAR(36) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    idempotency_key VARCHAR(128),
    request_hash VARCHAR(64) NOT NULL,
    doc_id VARCHAR(64) NOT NULL,
    filename VARCHAR(255) NOT NULL,
    content_type VARCHAR(128),
    size_bytes BIGINT NOT NULL,
    metadata_json VARCHAR(4096) NOT NULL DEFAULT '{}',
    payload BLOB,
    status VARCHAR(16) NOT NULL,
    stage VARCHAR(16),
    chunk_count INT,
    created BOOLEAN,
    error_code VARCHAR(64),
    error_message TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    started_at TIMESTAMP WITH TIME ZONE,
    finished_at TIMESTAMP WITH TIME ZONE,
    CONSTRAINT uq_ingest_jobs_tenant_idempotency UNIQUE (tenant_id, idempotency_key)
);

CREATE INDEX ix_ingest_jobs_tenant_created ON ingest_jobs (tenant_id, created_at DESC);
