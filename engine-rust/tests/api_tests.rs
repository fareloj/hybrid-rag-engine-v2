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
        builder.body(Body::from(json_body.to_string())).unwrap()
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

#[tokio::test]
async fn tenant_routes_isolate_tenants_and_reject_invalid_tenant() {
    let app = build_app(None).unwrap();

    // Same doc_id indexed in the default tenant and tenant-a.
    for (tenant, filename, text, vector) in [
        (
            None,
            "default.md",
            "default tenant apples",
            json!([1.0, 0.0]),
        ),
        (
            Some("tenant-a"),
            "a.md",
            "tenant a oranges",
            json!([0.0, 1.0]),
        ),
    ] {
        let mut body = json!({
            "doc_id": "shared",
            "filename": filename,
            "dim": 2,
            "chunks": [
                {"chunk_id": "c0", "index": 0, "text": text, "vector": vector}
            ]
        });
        if let Some(tenant) = tenant {
            body["tenant_id"] = json!(tenant);
        }
        let (status, _) = send_json(&app, Method::POST, "/index", Some(body)).await;
        assert_eq!(status, StatusCode::OK, "index tenant={tenant:?}");
    }

    // Search in tenant-a returns only tenant-a's chunk.
    let (status, search_val) = send_json(
        &app,
        Method::POST,
        "/search",
        Some(json!({
            "tenant_id": "tenant-a",
            "query_text": "oranges",
            "query_vector": [0.0, 1.0],
            "top_k": 5,
            "mode": "hybrid"
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let hits: SearchResponse = serde_json::from_value(search_val).unwrap();
    assert_eq!(hits.results.len(), 1);
    assert_eq!(hits.results[0].filename, "a.md");

    // Search without tenant_id uses the default tenant.
    let (status, search_val) = send_json(
        &app,
        Method::POST,
        "/search",
        Some(json!({
            "query_text": "apples",
            "query_vector": [1.0, 0.0],
            "top_k": 5,
            "mode": "hybrid"
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let hits: SearchResponse = serde_json::from_value(search_val).unwrap();
    assert_eq!(hits.results.len(), 1);
    assert_eq!(hits.results[0].filename, "default.md");

    // Invalid tenant is rejected with 400 on index, search, and delete.
    let (status, err) = send_json(
        &app,
        Method::POST,
        "/index",
        Some(json!({
            "tenant_id": "Bad Tenant",
            "doc_id": "x",
            "filename": "x.md",
            "dim": 2,
            "chunks": [{"chunk_id": "c0", "index": 0, "text": "x", "vector": [1.0, 0.0]}]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(err["detail"], "Invalid tenant_id.");

    let (status, err) = send_json(
        &app,
        Method::POST,
        "/search",
        Some(json!({
            "tenant_id": "Bad Tenant",
            "query_text": "x",
            "mode": "bm25"
        })),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(err["detail"], "Invalid tenant_id.");

    let (status, err) = send_json(
        &app,
        Method::DELETE,
        "/documents/shared?tenant_id=Bad%20Tenant",
        None,
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(err["detail"], "Invalid tenant_id.");

    // Deleting tenant-a's copy leaves the default tenant untouched.
    let (status, del_val) = send_json(
        &app,
        Method::DELETE,
        "/documents/shared?tenant_id=tenant-a",
        None,
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(del_val["removed_chunks"], 1);

    let (status, health_val) = send_json(&app, Method::GET, "/health", None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(health_val["document_count"], 1);
}

#[tokio::test]
async fn metadata_routes_filter_and_reject_invalid_metadata() {
    let app = build_app(None).unwrap();

    let (status, _) = send_json(
        &app,
        Method::POST,
        "/index",
        Some(json!({
            "doc_id": "meta-1",
            "filename": "meta.md",
            "dim": 2,
            "metadata": {"dept": "legal", "tier": "gold"},
            "chunks": [
                {"chunk_id": "c1", "index": 0, "text": "alpha legal", "vector": [1.0, 0.0]}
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
            "doc_id": "plain-1",
            "filename": "plain.md",
            "dim": 2,
            "chunks": [
                {"chunk_id": "c2", "index": 0, "text": "alpha plain", "vector": [0.0, 1.0]}
            ]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::OK);

    let search = |filters: serde_json::Value| {
        let app = app.clone();
        async move {
            let mut body = json!({
                "query_text": "alpha",
                "query_vector": [1.0, 0.0],
                "top_k": 5,
                "mode": "vector"
            });
            if !filters.is_null() {
                body["metadata_filters"] = filters;
            }
            send_json(&app, Method::POST, "/search", Some(body)).await
        }
    };

    let (status, val) = search(json!({"dept": "legal"})).await;
    assert_eq!(status, StatusCode::OK);
    let hits: SearchResponse = serde_json::from_value(val).unwrap();
    assert_eq!(hits.results.len(), 1);
    assert_eq!(hits.results[0].doc_id, "meta-1");

    let (status, val) = search(json!({"dept": "legal", "tier": "silver"})).await;
    assert_eq!(status, StatusCode::OK);
    let hits: SearchResponse = serde_json::from_value(val).unwrap();
    assert!(hits.results.is_empty());

    let (status, val) = search(json!(null)).await;
    assert_eq!(status, StatusCode::OK);
    let hits: SearchResponse = serde_json::from_value(val).unwrap();
    assert_eq!(hits.results.len(), 2);

    let (status, err) = send_json(
        &app,
        Method::POST,
        "/search",
        Some(json!({
            "query_text": "alpha",
            "query_vector": [1.0, 0.0],
            "top_k": 5,
            "mode": "vector",
            "metadata_filters": {"bad key": "v"}
        })),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert!(err["detail"]
        .as_str()
        .unwrap_or("")
        .contains("metadata_filters"));

    let (status, err) = send_json(
        &app,
        Method::POST,
        "/index",
        Some(json!({
            "doc_id": "bad-meta",
            "filename": "bad.md",
            "dim": 2,
            "metadata": {"bad key": "v"},
            "chunks": [
                {"chunk_id": "c3", "index": 0, "text": "alpha", "vector": [1.0, 0.0]}
            ]
        })),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert!(err["detail"].as_str().unwrap_or("").contains("metadata"));

    let (status, health_val) = send_json(&app, Method::GET, "/health", None).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(health_val["chunk_count"], 2);
}

#[tokio::test]
async fn search_rejects_invalid_weights_with_400_and_accepts_boundaries() {
    let app = build_app(None).unwrap();

    for (vector_weight, bm25_weight) in [
        (json!(-0.1), json!(null)),
        (json!(null), json!(-0.1)),
        (json!(100.01), json!(null)),
        (json!(0), json!(0)),
        (json!(0), json!(-0.0)),
    ] {
        let mut body = json!({
            "query_text": "x",
            "query_vector": [1.0],
            "mode": "hybrid"
        });
        if !vector_weight.is_null() {
            body["vector_weight"] = vector_weight;
        }
        if !bm25_weight.is_null() {
            body["bm25_weight"] = bm25_weight;
        }
        let (status, err) = send_json(&app, Method::POST, "/search", Some(body)).await;
        assert_eq!(status, StatusCode::BAD_REQUEST);
        assert!(err["detail"]
            .as_str()
            .unwrap_or("")
            .contains("vector_weight"));
    }

    for (vector_weight, bm25_weight) in [
        (json!(0.0), json!(null)),
        (json!(0.0), json!(100.0)),
        (json!(100.0), json!(100.0)),
        (json!(100.0), json!(null)),
    ] {
        let mut body = json!({
            "query_text": "x",
            "mode": "hybrid"
        });
        if !vector_weight.is_null() {
            body["vector_weight"] = vector_weight;
        }
        if !bm25_weight.is_null() {
            body["bm25_weight"] = bm25_weight;
        }
        let (status, _) = send_json(&app, Method::POST, "/search", Some(body)).await;
        assert_eq!(status, StatusCode::OK);
    }

    let (status, _) = send_json(
        &app,
        Method::POST,
        "/search",
        Some(json!({
            "query_text": "x",
            "mode": "hybrid",
            "vector_weight": "1"
        })),
    )
    .await;
    assert!(status.is_client_error());
    assert_ne!(status, StatusCode::INTERNAL_SERVER_ERROR);
}

#[tokio::test]
async fn search_rerank_routes_accept_null_and_reject_invalid_combinations() {
    let app = build_app(None).unwrap();

    for body in [
        json!({"query_text": "x", "query_vector": [1.0], "mode": "hybrid", "rerank": null}),
        json!({"query_text": "x", "query_vector": [1.0], "mode": "hybrid", "rerank": "none"}),
        json!({"query_text": "x", "query_vector": [1.0], "mode": "vector", "rerank": "mmr"}),
        json!({"query_text": "x", "query_vector": [1.0], "mode": "hybrid", "rerank": "mmr", "rerank_lambda": 0.5}),
    ] {
        let (status, _) = send_json(&app, Method::POST, "/search", Some(body)).await;
        assert_eq!(status, StatusCode::OK);
    }

    let (status, err) = send_json(
        &app,
        Method::POST,
        "/search",
        Some(json!({"query_text": "x", "mode": "bm25", "rerank": "mmr"})),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(err["detail"], "rerank=mmr requires vector or hybrid mode");

    let (status, err) = send_json(
        &app,
        Method::POST,
        "/search",
        Some(json!({"query_text": "x", "mode": "bm25", "rerank_lambda": 0.5})),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(err["detail"], "rerank_lambda requires rerank=mmr");

    let (status, err) = send_json(
        &app,
        Method::POST,
        "/search",
        Some(json!({"query_text": "x", "mode": "vector", "query_vector": [1.0], "rerank": "mmr", "rerank_lambda": 1.5})),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert!(err["detail"]
        .as_str()
        .unwrap_or("")
        .contains("rerank_lambda"));

    for invalid_rerank in [json!("bogus"), json!(123), json!(["mmr"])] {
        let (status, _) = send_json(
            &app,
            Method::POST,
            "/search",
            Some(json!({"query_text": "x", "mode": "bm25", "rerank": invalid_rerank})),
        )
        .await;
        assert!(status.is_client_error());
        assert_ne!(status, StatusCode::INTERNAL_SERVER_ERROR);
    }
}
