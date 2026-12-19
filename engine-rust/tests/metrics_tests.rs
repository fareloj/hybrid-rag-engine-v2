use axum::{
    body::Body,
    http::{Method, Request, StatusCode},
};
use engine_rust::build_app;
use http_body_util::BodyExt;
use serde_json::json;
use tower::ServiceExt;

async fn send(
    app: &axum::Router,
    method: Method,
    uri: &str,
    body: Option<serde_json::Value>,
) -> (StatusCode, String, String) {
    let mut builder = Request::builder().method(method).uri(uri);
    let req = if let Some(json_body) = body {
        builder = builder.header("content-type", "application/json");
        builder.body(Body::from(json_body.to_string())).unwrap()
    } else {
        builder.body(Body::empty()).unwrap()
    };
    let response = app.clone().oneshot(req).await.unwrap();
    let status = response.status();
    let content_type = response
        .headers()
        .get("content-type")
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_string();
    let bytes = response.into_body().collect().await.unwrap().to_bytes();
    (status, content_type, String::from_utf8_lossy(&bytes).to_string())
}

async fn scrape(app: &axum::Router) -> String {
    let (status, content_type, body) = send(app, Method::GET, "/metrics", None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(content_type, "text/plain; version=0.0.4; charset=utf-8");
    body
}

/// Extract the numeric value of the first sample whose line contains every
/// given fragment (metric name plus label substrings).
fn metric_value(body: &str, fragments: &[&str]) -> f64 {
    for line in body.lines() {
        if line.starts_with('#') {
            continue;
        }
        if fragments.iter().all(|f| line.contains(f)) {
            let value = line.split_whitespace().last().unwrap_or("0");
            return value.parse::<f64>().unwrap_or(0.0);
        }
    }
    0.0
}

#[tokio::test]
async fn metrics_endpoint_exposes_names_and_zero_gauges() {
    let app = build_app(None).unwrap();
    // One observed request so histogram series exist (empty registries only
    // emit HELP/TYPE lines for histogram families).
    let (status, _, _) = send(&app, Method::GET, "/health", None).await;
    assert_eq!(status, StatusCode::OK);
    let body = scrape(&app).await;
    for name in [
        "rag_http_requests_total",
        "rag_http_request_duration_seconds_bucket",
        "rag_http_request_duration_seconds_sum",
        "rag_http_request_duration_seconds_count",
        "rag_search_requests_total",
        "rag_index_changes_total",
        "rag_chunk_requests_total",
        "rag_documents",
        "rag_chunks",
        "rag_embedding_dim",
    ] {
        assert!(body.contains(name), "missing {name} in:\n{body}");
    }
    assert_eq!(metric_value(&body, &["rag_documents"]), 0.0);
    assert_eq!(metric_value(&body, &["rag_chunks "]), 0.0);
    assert_eq!(metric_value(&body, &["rag_embedding_dim"]), 0.0);
}

#[tokio::test]
async fn search_chunk_index_and_delete_record_domain_and_http_metrics() {
    let app = build_app(None).unwrap();

    // Chunk counts the domain request.
    let (status, _, _) = send(
        &app,
        Method::POST,
        "/chunk",
        Some(json!({
            "doc_id": "doc-1",
            "text": "Rust vector search with BM25 ranking for documents.",
            "chunk_size": 100,
            "chunk_overlap": 20
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    // Index records an upsert change and drives the gauges. The document id
    // is deliberately secret-looking so the no-leak assertion below is real.
    let (status, _, _) = send(
        &app,
        Method::POST,
        "/index",
        Some(json!({
            "doc_id": "secret-id-123",
            "filename": "rust.md",
            "dim": 2,
            "chunks": [
                {"chunk_id": "secret-id-123#chunk-0", "index": 0, "text": "Rust vector engine", "vector": [1.0, 0.0]}
            ]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    // Search records success.
    let (status, _, _) = send(
        &app,
        Method::POST,
        "/search",
        Some(json!({
            "query_text": "Rust",
            "query_vector": [1.0, 0.0],
            "top_k": 5,
            "mode": "hybrid"
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    // Delete with a secret-looking id records the route template only.
    let (status, _, _) = send(
        &app,
        Method::DELETE,
        "/documents/secret-id-123?tenant_id=default",
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    let body = scrape(&app).await;
    assert_eq!(
        metric_value(&body, &["rag_chunk_requests_total"]),
        1.0,
        "{body}"
    );
    assert_eq!(
        metric_value(&body, &["rag_index_changes_total", "operation=\"upsert\""]),
        1.0,
        "{body}"
    );
    assert_eq!(
        metric_value(&body, &["rag_index_changes_total", "operation=\"delete\""]),
        1.0,
        "{body}"
    );
    assert_eq!(
        metric_value(&body, &["rag_search_requests_total", "status=\"success\""]),
        1.0,
        "{body}"
    );
    assert_eq!(
        metric_value(
            &body,
            &[
                "rag_http_requests_total",
                "method=\"POST\"",
                "route=\"/search\"",
                "status=\"200\""
            ]
        ),
        1.0,
        "{body}"
    );
    assert_eq!(
        metric_value(
            &body,
            &[
                "rag_http_requests_total",
                "method=\"DELETE\"",
                "route=\"/documents/{doc_id}\"",
                "status=\"200\""
            ]
        ),
        1.0,
        "{body}"
    );
    // Histogram series exist for the search route with a le=+Inf bucket.
    assert!(body.contains("rag_http_request_duration_seconds_bucket"));
    assert!(body.contains("route=\"/search\""));
    assert!(body.contains("+Inf"));
    // Gauges reflect the (now deleted) index state: 0 docs after delete.
    assert_eq!(metric_value(&body, &["rag_documents"]), 0.0);
    // The raw document id never appears as a label value.
    assert!(!body.contains("secret-id-123"), "{body}");
}

#[tokio::test]
async fn gauges_reflect_index_counts_and_dim() {
    let app = build_app(None).unwrap();
    let (status, _, _) = send(
        &app,
        Method::POST,
        "/index",
        Some(json!({
            "doc_id": "doc-gauge",
            "filename": "g.md",
            "dim": 3,
            "chunks": [
                {"chunk_id": "doc-gauge#chunk-0", "index": 0, "text": "alpha text", "vector": [1.0, 0.0, 0.0]},
                {"chunk_id": "doc-gauge#chunk-1", "index": 1, "text": "beta text", "vector": [0.0, 1.0, 0.0]}
            ]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    let body = scrape(&app).await;
    assert_eq!(metric_value(&body, &["rag_documents ", ""]), 1.0, "{body}");
    assert_eq!(metric_value(&body, &["rag_chunks "]), 2.0, "{body}");
    assert_eq!(metric_value(&body, &["rag_embedding_dim"]), 3.0, "{body}");

    // Health agrees with the gauges.
    let (status, _, health_body) = send(&app, Method::GET, "/health", None).await;
    assert_eq!(status, StatusCode::OK);
    let health: serde_json::Value = serde_json::from_str(&health_body).unwrap();
    assert_eq!(health["document_count"], 1);
    assert_eq!(health["chunk_count"], 2);
    assert_eq!(health["embedding_dim"], 3);
}

#[tokio::test]
async fn metrics_requests_themselves_are_not_counted() {
    let app = build_app(None).unwrap();
    let _ = scrape(&app).await;
    let _ = scrape(&app).await;
    let body = scrape(&app).await;
    assert_eq!(
        metric_value(&body, &["rag_http_requests_total", "route=\"/metrics\""]),
        0.0,
        "{body}"
    );
}

#[tokio::test]
async fn search_error_records_error_status() {
    let app = build_app(None).unwrap();
    // Index a 2-dim document, then search with a 3-dim vector: the handler
    // runs and returns a dimension-mismatch error -> error counter.
    let (status, _, _) = send(
        &app,
        Method::POST,
        "/index",
        Some(json!({
            "doc_id": "doc-err",
            "filename": "e.md",
            "dim": 2,
            "chunks": [
                {"chunk_id": "doc-err#chunk-0", "index": 0, "text": "alpha", "vector": [1.0, 0.0]}
            ]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let (status, _, _) = send(
        &app,
        Method::POST,
        "/search",
        Some(json!({
            "query_text": "Rust",
            "query_vector": [1.0, 0.0, 0.0],
            "top_k": 5,
            "mode": "hybrid"
        })),
    )
    .await;
    assert_ne!(status, StatusCode::OK);

    let body = scrape(&app).await;
    assert_eq!(
        metric_value(&body, &["rag_search_requests_total", "status=\"error\""]),
        1.0,
        "{body}"
    );
}
