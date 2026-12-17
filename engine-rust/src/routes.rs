use std::sync::{Arc, RwLock};

use axum::{
    extract::{Path, State},
    http::StatusCode,
    response::{IntoResponse, Response},
    Json,
};

use crate::chunker::{chunk_text, DEFAULT_CHUNK_OVERLAP, DEFAULT_CHUNK_SIZE};
use crate::index::{HybridIndex, IndexError};
use crate::models::{
    ChunkRequest, ChunkResponse, DeleteResponse, ErrorResponse, HealthResponse, IndexRequest,
    IndexResponse, SearchRequest, SearchResponse,
};

pub type SharedIndex = Arc<RwLock<HybridIndex>>;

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

pub async fn health(State(state): State<SharedIndex>) -> impl IntoResponse {
    let guard = state.read().expect("index rwlock poisoned");
    Json(HealthResponse {
        status: "ok".to_string(),
        document_count: guard.document_count(),
        chunk_count: guard.chunk_count(),
        embedding_dim: guard.embedding_dim(),
    })
}

pub async fn chunk_handler(Json(req): Json<ChunkRequest>) -> Response {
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
    State(state): State<SharedIndex>,
    Json(req): Json<IndexRequest>,
) -> Response {
    let mut guard = state.write().expect("index rwlock poisoned");
    match guard.upsert_document(req.doc_id.clone(), req.filename, req.dim, req.chunks) {
        Ok(indexed_chunks) => (
            StatusCode::OK,
            Json(IndexResponse {
                doc_id: req.doc_id,
                indexed_chunks,
                total_chunks: guard.chunk_count(),
                dim: req.dim,
            }),
        )
            .into_response(),
        Err(err) => map_index_error(err),
    }
}

pub async fn search_handler(
    State(state): State<SharedIndex>,
    Json(req): Json<SearchRequest>,
) -> Response {
    let guard = state.read().expect("index rwlock poisoned");
    match guard.search(
        &req.query_text,
        req.query_vector.as_deref(),
        req.top_k.unwrap_or(5),
        req.mode,
        req.doc_ids.as_deref(),
    ) {
        Ok(results) => (StatusCode::OK, Json(SearchResponse { results })).into_response(),
        Err(err) => map_index_error(err),
    }
}

pub async fn delete_document_handler(
    State(state): State<SharedIndex>,
    Path(doc_id): Path<String>,
) -> Response {
    let mut guard = state.write().expect("index rwlock poisoned");
    match guard.delete_document(&doc_id) {
        Ok(removed_chunks) => (
            StatusCode::OK,
            Json(DeleteResponse {
                doc_id,
                removed_chunks,
            }),
        )
            .into_response(),
        Err(err) => map_index_error(err),
    }
}
