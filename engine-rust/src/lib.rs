pub mod chunker;
pub mod index;
pub mod models;
pub mod routes;

use std::path::PathBuf;
use std::sync::{Arc, RwLock};

use axum::{
    extract::DefaultBodyLimit,
    routing::{delete, get, post},
    Router,
};

use crate::index::{HybridIndex, IndexError};
use crate::routes::{
    chunk_handler, delete_document_handler, health, index_handler, search_handler, SharedIndex,
};

// The gateway accepts uploads up to 20 MB, and embedding JSON amplifies that
// (thousands of dimensions per chunk). Axum's 2 MB default rejects valid
// gateway requests with 413, so allow a larger JSON body size.
const MAX_JSON_BODY_BYTES: usize = 128 * 1024 * 1024;

pub fn build_app(storage_path: Option<PathBuf>) -> Result<Router, IndexError> {
    let index = HybridIndex::new(storage_path)?;
    let state: SharedIndex = Arc::new(RwLock::new(index));
    Ok(Router::new()
        .route("/health", get(health))
        .route("/chunk", post(chunk_handler))
        .route("/index", post(index_handler))
        .route("/search", post(search_handler))
        .route("/documents/:doc_id", delete(delete_document_handler))
        .layer(DefaultBodyLimit::max(MAX_JSON_BODY_BYTES))
        .with_state(state))
}
