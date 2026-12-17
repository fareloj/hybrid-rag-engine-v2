pub mod chunker;
pub mod index;
pub mod models;
pub mod routes;

use std::path::PathBuf;
use std::sync::{Arc, RwLock};

use axum::{
    routing::{delete, get, post},
    Router,
};

use crate::index::{HybridIndex, IndexError};
use crate::routes::{
    chunk_handler, delete_document_handler, health, index_handler, search_handler, SharedIndex,
};

pub fn build_app(storage_path: Option<PathBuf>) -> Result<Router, IndexError> {
    let index = HybridIndex::new(storage_path)?;
    let state: SharedIndex = Arc::new(RwLock::new(index));
    Ok(Router::new()
        .route("/health", get(health))
        .route("/chunk", post(chunk_handler))
        .route("/index", post(index_handler))
        .route("/search", post(search_handler))
        .route("/documents/:doc_id", delete(delete_document_handler))
        .with_state(state))
}
