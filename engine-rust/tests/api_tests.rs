use axum::{
    body::Body,
    http::{Method, Request, StatusCode},
};
use engine_rust::{build_app, models::*};
use http_body_util::BodyExt;
use serde_json::json;
use tower::ServiceExt;

async fn send_json(
    app: &axum::Router,
    method: Method,
    uri: &str,
    body: Option<serde_json::Value>,
) -> (StatusCode, serde_json::Value) {
    let mut builder = Request::builder().method(method).uri(uri);
    let req = if let Some(json_body) = body {
        builder = builder.header("content-type", "application/json");
        builder
            .body(Body::from(json_body.to_string()))
            .unwrap()
    } else {
        builder.body(Body::empty()).unwrap()
    };

    let response = app.clone().oneshot(req).await.unwrap();
    let status = response.status();
    let bytes = response.into_body().collect().await.unwrap().to_bytes();
    let value = serde_json::from_slice(&bytes).unwrap_or_else(|_| json!({}));
    (status, value)
}

#[tokio::test]
async fn full_chunk_index_search_delete_lifecycle() {
    let app = build_app(None).unwrap();

    // 1. Chunk multi-byte Unicode text
    let (status, chunk_res) = send_json(
        &app,
        Method::POST,
        "/chunk",
        Some(json!({
            "doc_id": "doc-1",
            "text": "Rust offers high performance for vector search. Java coordinates the REST façade.",
            "chunk_size": 100,
            "chunk_overlap": 20
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let chunks: ChunkResponse = serde_json::from_value(chunk_res).unwrap();
    assert!(!chunks.chunks.is_empty());

    // 2. Index two documents
    let (status, _) = send_json(
        &app,
        Method::POST,
        "/index",
        Some(json!({
            "doc_id": "doc-1",
            "filename": "rust.md",
            "dim": 2,
            "chunks": [
                {"chunk_id": "doc-1#chunk-0", "index": 0, "text": "Rust vector engine with BM25", "vector": [1.0, 0.0]}
            ]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    let (status, _) = send_json(
        &app,
        Method::POST,
        "/index",
        Some(json!({
            "doc_id": "doc-2",
            "filename": "java.md",
            "dim": 2,
            "chunks": [
                {"chunk_id": "doc-2#chunk-0", "index": 0, "text": "Java gateway orchestrator", "vector": [0.0, 1.0]}
            ]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    // 3. Dimension mismatch returns 409 Conflict
    let (status, _) = send_json(
        &app,
        Method::POST,
        "/index",
        Some(json!({
            "doc_id": "doc-3",
            "filename": "bad.md",
            "dim": 3,
            "chunks": [
                {"chunk_id": "doc-3#chunk-0", "index": 0, "text": "wrong dim", "vector": [1.0, 0.0, 0.0]}
            ]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::CONFLICT);

    // 4. Filtered hybrid search
    let (status, search_val) = send_json(
        &app,
        Method::POST,
        "/search",
        Some(json!({
            "query_text": "Java gateway",
            "query_vector": [0.1, 0.9],
            "top_k": 5,
            "mode": "hybrid",
            "doc_ids": ["doc-2"]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let hits: SearchResponse = serde_json::from_value(search_val).unwrap();
    assert_eq!(hits.results.len(), 1);
    assert_eq!(hits.results[0].doc_id, "doc-2");

    // 5. Delete doc-1 and verify health count
    let (status, del_val) = send_json(&app, Method::DELETE, "/documents/doc-1", None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(del_val["removed_chunks"], 1);

    let (status, health_val) = send_json(&app, Method::GET, "/health", None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(health_val["document_count"], 1);
    assert_eq!(health_val["chunk_count"], 1);
}
