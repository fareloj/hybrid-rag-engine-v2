use axum::{
    body::Body,
    http::{Method, Request, StatusCode},
};
use engine_rust::build_app;
use http_body_util::BodyExt;
use serde_json::json;
use tower::ServiceExt;

async fn send_raw_json(app: &axum::Router, uri: &str, body: Vec<u8>) -> StatusCode {
    let req = Request::builder()
        .method(Method::POST)
        .uri(uri)
        .header("content-type", "application/json")
        .body(Body::from(body))
        .unwrap();
    let response = app.clone().oneshot(req).await.unwrap();
    let status = response.status();
    let _ = response.into_body().collect().await.unwrap().to_bytes();
    status
}

#[tokio::test]
async fn chunk_accepts_payload_larger_than_axum_default_limit() {
    let app = build_app(None).unwrap();
    // ~2.2 MB of text (still far below the gateway's 20 MB upload limit).
    let text = "abcdefghij ".repeat(220_000);
    let body = serde_json::to_vec(&json!({
        "doc_id": "big-doc",
        "text": text,
        "chunk_size": 800,
        "chunk_overlap": 120
    }))
    .unwrap();
    assert!(body.len() > 2 * 1024 * 1024, "payload must exceed 2 MB");
    assert_eq!(send_raw_json(&app, "/chunk", body).await, StatusCode::OK);
}

#[tokio::test]
async fn index_accepts_payload_larger_than_axum_default_limit() {
    let app = build_app(None).unwrap();
    // 40 real-shaped 3072-dim chunk vectors: the same payload the gateway sends
    // for a ~25 KB document with the configured default chunk size.
    let vector = vec![0.1234567890123456_f64; 3072];
    let chunks: Vec<serde_json::Value> = (0..40)
        .map(|i| {
            json!({
                "chunk_id": format!("big-doc#chunk-{i}"),
                "index": i,
                "text": "conteudo do chunk",
                "vector": vector
            })
        })
        .collect();
    let body = serde_json::to_vec(&json!({
        "doc_id": "big-doc",
        "filename": "big.md",
        "dim": 3072,
        "chunks": chunks
    }))
    .unwrap();
    assert!(body.len() > 2 * 1024 * 1024, "payload must exceed 2 MB");
    assert_eq!(send_raw_json(&app, "/index", body).await, StatusCode::OK);
}
