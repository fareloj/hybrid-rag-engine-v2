pub mod chunker;
pub mod index;
pub mod metrics;
pub mod models;
pub mod request_id;
pub mod routes;

use std::path::PathBuf;
use std::sync::{Arc, RwLock};
use std::time::Instant;

use axum::{
    extract::{DefaultBodyLimit, Request, State},
    middleware::Next,
    response::Response,
    routing::{delete, get, post},
    Router,
};

use crate::index::{HybridIndex, IndexError};
use crate::metrics::{route_template, Metrics};
use crate::routes::{
    chunk_handler, delete_document_handler, health, index_handler, metrics_handler, search_handler,
    AppState,
};

async fn observe_request(State(state): State<AppState>, request: Request, next: Next) -> Response {
    let method = request.method().clone();
    let path = request.uri().path().to_string();
    let start = Instant::now();
    let response = next.run(request).await;
    if path != "/metrics" {
        let route = route_template(&method, &path);
        state.metrics.record_http(
            method.as_str(),
            route,
            response.status().as_u16(),
            start.elapsed().as_secs_f64(),
        );
    }
    response
}

// The gateway accepts uploads up to 20 MB, and embedding JSON amplifies that
// (thousands of dimensions per chunk). Axum's 2 MB default rejects valid
// gateway requests with 413, so allow a larger JSON body size.
const MAX_JSON_BODY_BYTES: usize = 128 * 1024 * 1024;

pub fn build_app(storage_path: Option<PathBuf>) -> Result<Router, IndexError> {
    let index = HybridIndex::new(storage_path)?;
    let state = AppState {
        index: Arc::new(RwLock::new(index)),
        metrics: Arc::new(Metrics::new()),
    };
    Ok(Router::new()
        .route("/health", get(health))
        .route("/chunk", post(chunk_handler))
        .route("/index", post(index_handler))
        .route("/search", post(search_handler))
        .route("/documents/:doc_id", delete(delete_document_handler))
        .route("/metrics", get(metrics_handler))
        .layer(axum::middleware::from_fn_with_state(
            state.clone(),
            observe_request,
        ))
        .layer(DefaultBodyLimit::max(MAX_JSON_BODY_BYTES))
        .layer(axum::middleware::from_fn(
            crate::request_id::request_id_middleware,
        ))
        .with_state(state))
}
