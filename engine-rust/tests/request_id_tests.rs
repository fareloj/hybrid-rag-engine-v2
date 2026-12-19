use std::io;
use std::sync::{Arc, Mutex};

use axum::{
    body::Body,
    http::{HeaderMap, Request, StatusCode},
    Router,
};
use engine_rust::build_app;
use engine_rust::request_id::emit_request_completed;
use http_body_util::BodyExt;
use tower::ServiceExt;

#[derive(Clone, Default)]
struct Buffer(Arc<Mutex<Vec<u8>>>);

struct BufferWriter(Arc<Mutex<Vec<u8>>>);

impl io::Write for BufferWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.0.lock().unwrap().extend_from_slice(buf);
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl<'a> tracing_subscriber::fmt::MakeWriter<'a> for Buffer {
    type Writer = BufferWriter;

    fn make_writer(&'a self) -> Self::Writer {
        BufferWriter(self.0.clone())
    }
}

impl Buffer {
    fn contents(&self) -> String {
        String::from_utf8_lossy(&self.0.lock().unwrap()).into_owned()
    }

    fn json_lines(&self) -> Vec<serde_json::Value> {
        self.contents()
            .lines()
            .filter(|line| !line.trim().is_empty())
            .map(|line| serde_json::from_str(line).expect("subscriber output must be JSON"))
            .collect()
    }
}

fn with_buffer<T>(buffer: &Buffer, f: impl FnOnce() -> T) -> T {
    let subscriber = tracing_subscriber::fmt()
        .json()
        .with_ansi(false)
        .with_writer(buffer.clone())
        .finish();
    tracing::subscriber::with_default(subscriber, f)
}

fn send_with_buffer(
    buffer: &Buffer,
    app: &Router,
    request: Request<Body>,
) -> (StatusCode, HeaderMap, String) {
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    let app = app.clone();
    with_buffer(buffer, || {
        runtime.block_on(async move {
            let response = app.oneshot(request).await.unwrap();
            let status = response.status();
            let headers = response.headers().clone();
            let bytes = response.into_body().collect().await.unwrap().to_bytes();
            (status, headers, String::from_utf8_lossy(&bytes).to_string())
        })
    })
}

async fn send(app: &Router, request: Request<Body>) -> (StatusCode, HeaderMap, String) {
    let response = app.clone().oneshot(request).await.unwrap();
    let status = response.status();
    let headers = response.headers().clone();
    let bytes = response.into_body().collect().await.unwrap().to_bytes();
    (status, headers, String::from_utf8_lossy(&bytes).to_string())
}

fn request_id_header(headers: &HeaderMap) -> &str {
    headers
        .get("x-request-id")
        .expect("X-Request-Id response header must be present")
        .to_str()
        .unwrap()
}

fn assert_uuid_v4(value: &str) {
    let parsed = uuid::Uuid::parse_str(value).expect("generated request id must be a UUID");
    assert_eq!(parsed.get_version_num(), 4, "expected UUID v4, got {value}");
    assert_eq!(value, parsed.to_string(), "expected canonical UUID form");
}

fn completion_events(buffer: &Buffer) -> Vec<serde_json::Value> {
    buffer
        .json_lines()
        .into_iter()
        .filter(|value| value["fields"]["message"] == "request completed")
        .collect()
}

#[test]
fn emit_request_completed_writes_pinned_json_fields() {
    let buffer = Buffer::default();
    let subscriber = tracing_subscriber::fmt()
        .json()
        .with_ansi(false)
        .with_writer(buffer.clone())
        .finish();
    tracing::subscriber::with_default(subscriber, || {
        emit_request_completed("req-1", "GET", "/health", 200, 1);
    });

    let lines = buffer.json_lines();
    assert_eq!(lines.len(), 1, "{}", buffer.contents());
    let value = &lines[0];
    assert_eq!(value["level"], "INFO");
    assert_eq!(value["target"], "request");
    assert!(value["timestamp"].is_string());
    assert_eq!(value["fields"]["message"], "request completed");
    assert_eq!(value["fields"]["request_id"], "req-1");
    assert_eq!(value["fields"]["method"], "GET");
    assert_eq!(value["fields"]["path"], "/health");
    assert_eq!(value["fields"]["status"], 200);
    assert_eq!(value["fields"]["duration_ms"], 1);
}

#[test]
fn middleware_echoes_valid_request_id_and_logs_path_without_query() {
    let buffer = Buffer::default();
    let app = build_app(None).unwrap();
    let request = Request::builder()
        .method("GET")
        .uri("/health?token=query-secret-123")
        .header("x-request-id", "req_ABC-123.x")
        .body(Body::empty())
        .unwrap();

    let (status, headers, _) = send_with_buffer(&buffer, &app, request);

    assert_eq!(status, StatusCode::OK);
    assert_eq!(request_id_header(&headers), "req_ABC-123.x");
    let events = completion_events(&buffer);
    assert_eq!(events.len(), 1, "{}", buffer.contents());
    let fields = &events[0]["fields"];
    assert_eq!(fields["message"], "request completed");
    assert_eq!(fields["request_id"], "req_ABC-123.x");
    assert_eq!(fields["method"], "GET");
    assert_eq!(fields["path"], "/health");
    assert_eq!(fields["status"], 200);
    assert!(fields["duration_ms"].is_u64());
    assert!(!buffer.contents().contains("query-secret-123"));
}

#[tokio::test]
async fn middleware_generates_uuid_v4_when_header_missing_or_invalid() {
    let app = build_app(None).unwrap();
    let too_long = "a".repeat(65);
    let cases: Vec<Option<&str>> = vec![
        None,
        Some("bad id!"),
        Some("bad/slash"),
        Some(too_long.as_str()),
    ];
    for incoming in cases {
        let mut builder = Request::builder().method("GET").uri("/health");
        if let Some(value) = incoming {
            builder = builder.header("x-request-id", value);
        }
        let request = builder.body(Body::empty()).unwrap();
        let (status, headers, _) = send(&app, request).await;
        assert_eq!(status, StatusCode::OK, "incoming={incoming:?}");
        let generated = request_id_header(&headers);
        assert_uuid_v4(generated);
    }
}

#[tokio::test]
async fn error_responses_carry_echoed_or_generated_request_id() {
    let app = build_app(None).unwrap();

    let invalid_json = Request::builder()
        .method("POST")
        .uri("/search")
        .header("content-type", "application/json")
        .header("x-request-id", "req-rust-error")
        .body(Body::from("{not-json"))
        .unwrap();
    let (status, headers, _) = send(&app, invalid_json).await;
    assert!(status.is_client_error(), "status was {status}");
    assert_eq!(request_id_header(&headers), "req-rust-error");

    let not_found = Request::builder()
        .method("GET")
        .uri("/does-not-exist")
        .body(Body::empty())
        .unwrap();
    let (status, headers, _) = send(&app, not_found).await;
    assert_eq!(status, StatusCode::NOT_FOUND);
    assert_uuid_v4(request_id_header(&headers));
}

#[test]
fn metrics_requests_get_header_but_skip_completion_log() {
    let buffer = Buffer::default();
    let app = build_app(None).unwrap();

    let metrics_request = Request::builder()
        .method("GET")
        .uri("/metrics")
        .header("x-request-id", "req-metrics-rust")
        .body(Body::empty())
        .unwrap();
    let (status, headers, body) = send_with_buffer(&buffer, &app, metrics_request);
    assert_eq!(status, StatusCode::OK);
    assert_eq!(request_id_header(&headers), "req-metrics-rust");
    assert!(body.contains("rag_http_requests_total"));
    assert!(
        buffer.contents().is_empty(),
        "metrics requests must not emit completion logs: {}",
        buffer.contents()
    );

    let health_request = Request::builder()
        .method("GET")
        .uri("/health")
        .header("x-request-id", "req-after-metrics")
        .body(Body::empty())
        .unwrap();
    let (status, headers, _) = send_with_buffer(&buffer, &app, health_request);
    assert_eq!(status, StatusCode::OK);
    assert_eq!(request_id_header(&headers), "req-after-metrics");
    let events = completion_events(&buffer);
    assert_eq!(events.len(), 1, "{}", buffer.contents());
    assert_eq!(events[0]["fields"]["request_id"], "req-after-metrics");
    assert_eq!(events[0]["fields"]["path"], "/health");
}
