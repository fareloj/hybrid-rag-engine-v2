use std::sync::{Arc, RwLock};

use axum::{
    extract::{Path, Query, State},
    http::StatusCode,
    response::{IntoResponse, Response},
    Json,
};
use serde::Deserialize;

use crate::chunker::{chunk_text, DEFAULT_CHUNK_OVERLAP, DEFAULT_CHUNK_SIZE};
use crate::index::{HybridIndex, IndexError};
use crate::metrics::Metrics;
use crate::models::{
    default_tenant, ChunkRequest, ChunkResponse, DeleteResponse, ErrorResponse, HealthResponse,
    IndexRequest, IndexResponse, SearchRequest, SearchResponse,
};

pub type SharedIndex = Arc<RwLock<HybridIndex>>;

#[derive(Clone)]
pub struct AppState {
    pub index: SharedIndex,
    pub metrics: Arc<Metrics>,
}

fn map_index_error(err: IndexError) -> Response {
    match err {
        IndexError::BadRequest(msg) => (
            StatusCode::BAD_REQUEST,
            Json(ErrorResponse { detail: msg }),
        )
            .into_response(),
        IndexError::DimensionMismatch { expected, got } => (
            StatusCode::CONFLICT,
            Json(ErrorResponse {
                detail: format!(
                    "Embedding dimension mismatch: existing index uses {expected} dims, got {got}. Delete existing documents or match the embedding model."
                ),
            }),
        )
            .into_response(),
        IndexError::Persistence(msg) => (
            StatusCode::INTERNAL_SERVER_ERROR,
            Json(ErrorResponse { detail: msg }),
        )
            .into_response(),
    }
}

pub async fn health(State(state): State<AppState>) -> impl IntoResponse {
    let guard = state.index.read().expect("index rwlock poisoned");
    Json(HealthResponse {
        status: "ok".to_string(),
        document_count: guard.document_count(),
        chunk_count: guard.chunk_count(),
        embedding_dim: guard.embedding_dim(),
    })
}

pub async fn chunk_handler(
    State(state): State<AppState>,
    Json(req): Json<ChunkRequest>,
) -> Response {
    state.metrics.record_chunk();
    if req.doc_id.trim().is_empty() {
        return (
            StatusCode::BAD_REQUEST,
            Json(ErrorResponse {
                detail: "doc_id must not be empty".into(),
            }),
        )
            .into_response();
    }
    let chunks = chunk_text(
        &req.doc_id,
        &req.text,
        req.chunk_size.unwrap_or(DEFAULT_CHUNK_SIZE),
        req.chunk_overlap.unwrap_or(DEFAULT_CHUNK_OVERLAP),
    );
    (StatusCode::OK, Json(ChunkResponse { chunks })).into_response()
}

pub async fn index_handler(
    State(state): State<AppState>,
    Json(req): Json<IndexRequest>,
) -> Response {
    let doc_id = req.doc_id.clone();
    let dim = req.dim;
    let mut guard = state.index.write().expect("index rwlock poisoned");
    match guard.upsert_document(req) {
        Ok(indexed_chunks) => {
            state.metrics.record_index_change("upsert");
            (
                StatusCode::OK,
                Json(IndexResponse {
                    doc_id,
                    indexed_chunks,
                    total_chunks: guard.chunk_count(),
                    dim,
                }),
            )
                .into_response()
        }
        Err(err) => map_index_error(err),
    }
}

pub async fn search_handler(
    State(state): State<AppState>,
    Json(req): Json<SearchRequest>,
) -> Response {
    let guard = state.index.read().expect("index rwlock poisoned");
    match guard.search(&req) {
        Ok(results) => {
            state.metrics.record_search("success");
            (StatusCode::OK, Json(SearchResponse { results })).into_response()
        }
        Err(err) => {
            state.metrics.record_search("error");
            map_index_error(err)
        }
    }
}

pub async fn metrics_handler(State(state): State<AppState>) -> Response {
    let (docs, chunks, dim) = {
        let guard = state.index.read().expect("index rwlock poisoned");
        (
            guard.document_count(),
            guard.chunk_count(),
            guard.embedding_dim(),
        )
    };
    let body = state.metrics.render(docs, chunks, dim);
    (
        StatusCode::OK,
        [("content-type", "text/plain; version=0.0.4; charset=utf-8")],
        body,
    )
        .into_response()
}

#[derive(Debug, Deserialize)]
pub struct DeleteQuery {
    #[serde(default = "default_tenant")]
    pub tenant_id: String,
}

pub async fn delete_document_handler(
    State(state): State<AppState>,
    Path(doc_id): Path<String>,
    Query(query): Query<DeleteQuery>,
) -> Response {
    let mut guard = state.index.write().expect("index rwlock poisoned");
    match guard.delete_document(&query.tenant_id, &doc_id) {
        Ok(removed_chunks) => {
            state.metrics.record_index_change("delete");
            (
                StatusCode::OK,
                Json(DeleteResponse {
                    doc_id,
                    removed_chunks,
                }),
            )
                .into_response()
        }
        Err(err) => map_index_error(err),
    }
}
