//! Hand-rolled Prometheus metrics registry (no external metrics crates).
//!
//! Observations increment the first histogram bucket whose upper bound is
//! greater than or equal to the duration (the last internal slot holds
//! observations above the largest finite bucket); rendering converts the
//! per-bucket counts to cumulative Prometheus `le` series.

use std::collections::BTreeMap;
use std::sync::Mutex;

use axum::http::Method;

pub const BUCKETS: [f64; 10] = [0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0];

/// Map a raw request path to its route template label. Document ids are
/// collapsed to `{doc_id}` so raw ids never become label values.
pub fn route_template(_method: &Method, path: &str) -> &'static str {
    match path {
        "/health" => "/health",
        "/chunk" => "/chunk",
        "/index" => "/index",
        "/search" => "/search",
        "/metrics" => "/metrics",
        _ => match path.strip_prefix("/documents/") {
            Some(id) if !id.is_empty() && !id.contains('/') => "/documents/{doc_id}",
            _ => "unknown",
        },
    }
}

#[derive(Default)]
struct HistogramData {
    /// Per-bucket counts; index `BUCKETS.len()` holds values above 5.0.
    buckets: Vec<u64>,
    count: u64,
    sum: f64,
}

#[derive(Default)]
struct Inner {
    http_requests: BTreeMap<(String, String, String), u64>,
    http_durations: BTreeMap<(String, String), HistogramData>,
    search_requests: BTreeMap<String, u64>,
    index_changes: BTreeMap<String, u64>,
    chunk_requests: u64,
}

pub struct Metrics {
    inner: Mutex<Inner>,
}

impl Metrics {
    pub fn new() -> Self {
        Metrics {
            inner: Mutex::new(Inner::default()),
        }
    }

    pub fn record_http(&self, method: &str, route: &str, status: u16, duration_s: f64) {
        let duration_s = if duration_s.is_finite() && duration_s > 0.0 {
            duration_s
        } else {
            0.0
        };
        let mut inner = self.inner.lock().expect("metrics lock poisoned");
        *inner
            .http_requests
            .entry((
                method.to_string(),
                route.to_string(),
                status.to_string(),
            ))
            .or_insert(0) += 1;
        let hist = inner
            .http_durations
            .entry((method.to_string(), route.to_string()))
            .or_insert_with(|| HistogramData {
                buckets: vec![0; BUCKETS.len() + 1],
                count: 0,
                sum: 0.0,
            });
        let idx = BUCKETS
            .iter()
            .position(|&bound| duration_s <= bound)
            .unwrap_or(BUCKETS.len());
        hist.buckets[idx] += 1;
        hist.count += 1;
        hist.sum += duration_s;
    }

    pub fn record_search(&self, status: &str) {
        let mut inner = self.inner.lock().expect("metrics lock poisoned");
        *inner.search_requests.entry(status.to_string()).or_insert(0) += 1;
    }

    pub fn record_index_change(&self, op: &str) {
        let mut inner = self.inner.lock().expect("metrics lock poisoned");
        *inner.index_changes.entry(op.to_string()).or_insert(0) += 1;
    }

    pub fn record_chunk(&self) {
        let mut inner = self.inner.lock().expect("metrics lock poisoned");
        inner.chunk_requests += 1;
    }

    pub fn render(&self, docs: usize, chunks: usize, embedding_dim: Option<usize>) -> String {
        let inner = self.inner.lock().expect("metrics lock poisoned");
        let mut out = String::new();

        out.push_str("# HELP rag_http_requests_total Total HTTP requests handled by engine-rust\n");
        out.push_str("# TYPE rag_http_requests_total counter\n");
        for ((method, route, status), value) in &inner.http_requests {
            out.push_str(&format!(
                "rag_http_requests_total{{{}}} {}\n",
                labels(&[
                    ("method", method.as_str()),
                    ("route", route.as_str()),
                    ("status", status.as_str()),
                ]),
                value
            ));
        }

        out.push_str("# HELP rag_http_request_duration_seconds HTTP request duration in seconds\n");
        out.push_str("# TYPE rag_http_request_duration_seconds histogram\n");
        for ((method, route), hist) in &inner.http_durations {
            let mut cumulative: u64 = 0;
            for (i, bound) in BUCKETS.iter().enumerate() {
                cumulative += hist.buckets[i];
                out.push_str(&format!(
                    "rag_http_request_duration_seconds_bucket{{{}}} {}\n",
                    labels(&[
                        ("le", &format_bucket(*bound)),
                        ("method", method.as_str()),
                        ("route", route.as_str()),
                    ]),
                    cumulative
                ));
            }
            cumulative += hist.buckets[BUCKETS.len()];
            out.push_str(&format!(
                "rag_http_request_duration_seconds_bucket{{{}}} {}\n",
                labels(&[
                    ("le", "+Inf"),
                    ("method", method.as_str()),
                    ("route", route.as_str()),
                ]),
                cumulative
            ));
            out.push_str(&format!(
                "rag_http_request_duration_seconds_sum{{{}}} {}\n",
                labels(&[("method", method.as_str()), ("route", route.as_str())]),
                hist.sum
            ));
            out.push_str(&format!(
                "rag_http_request_duration_seconds_count{{{}}} {}\n",
                labels(&[("method", method.as_str()), ("route", route.as_str())]),
                hist.count
            ));
        }

        out.push_str("# HELP rag_search_requests_total Total search requests\n");
        out.push_str("# TYPE rag_search_requests_total counter\n");
        for (status, value) in &inner.search_requests {
            out.push_str(&format!(
                "rag_search_requests_total{{{}}} {}\n",
                labels(&[("status", status.as_str())]),
                value
            ));
        }

        out.push_str("# HELP rag_index_changes_total Total index changes\n");
        out.push_str("# TYPE rag_index_changes_total counter\n");
        for (operation, value) in &inner.index_changes {
            out.push_str(&format!(
                "rag_index_changes_total{{{}}} {}\n",
                labels(&[("operation", operation.as_str())]),
                value
            ));
        }

        out.push_str("# HELP rag_chunk_requests_total Total chunk requests\n");
        out.push_str("# TYPE rag_chunk_requests_total counter\n");
        out.push_str(&format!("rag_chunk_requests_total {}\n", inner.chunk_requests));

        out.push_str("# HELP rag_documents Documents currently indexed\n");
        out.push_str("# TYPE rag_documents gauge\n");
        out.push_str(&format!("rag_documents {}\n", docs));

        out.push_str("# HELP rag_chunks Chunks currently indexed\n");
        out.push_str("# TYPE rag_chunks gauge\n");
        out.push_str(&format!("rag_chunks {}\n", chunks));

        out.push_str("# HELP rag_embedding_dim Embedding dimension (0 when unset)\n");
        out.push_str("# TYPE rag_embedding_dim gauge\n");
        out.push_str(&format!("rag_embedding_dim {}\n", embedding_dim.unwrap_or(0)));

        out
    }
}

impl Default for Metrics {
    fn default() -> Self {
        Self::new()
    }
}

fn format_bucket(value: f64) -> String {
    let text = format!("{value}");
    text
}

fn escape_label_value(value: &str) -> String {
    value
        .replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('\n', "\\n")
}

/// Format labels sorted by key for deterministic exposition output.
fn labels(pairs: &[(&str, &str)]) -> String {
    let mut sorted: Vec<(&str, &str)> = pairs.to_vec();
    sorted.sort_by_key(|(key, _)| *key);
    sorted
        .iter()
        .map(|(key, value)| format!("{key}=\"{}\"", escape_label_value(value)))
        .collect::<Vec<_>>()
        .join(",")
}

#[cfg(test)]
mod unit_tests {
    use super::*;

    #[test]
    fn route_template_mapping() {
        assert_eq!(route_template(&Method::GET, "/health"), "/health");
        assert_eq!(route_template(&Method::POST, "/chunk"), "/chunk");
        assert_eq!(route_template(&Method::POST, "/index"), "/index");
        assert_eq!(route_template(&Method::POST, "/search"), "/search");
        assert_eq!(route_template(&Method::GET, "/metrics"), "/metrics");
        assert_eq!(
            route_template(&Method::DELETE, "/documents/abc-123"),
            "/documents/{doc_id}"
        );
        assert_eq!(route_template(&Method::DELETE, "/documents/"), "unknown");
        assert_eq!(route_template(&Method::DELETE, "/documents/a/b"), "unknown");
        assert_eq!(route_template(&Method::GET, "/nope"), "unknown");
        assert_eq!(route_template(&Method::GET, ""), "unknown");
    }

    #[test]
    fn render_escapes_label_values() {
        let metrics = Metrics::new();
        metrics.record_http("GE\"T", "ro\\ute\nx", 200, 0.001);
        let body = metrics.render(0, 0, None);
        // Backslash, quote and newline are escaped inside label values.
        assert!(body.contains("method=\"GE\\\"T\""), "{body}");
        assert!(body.contains("route=\"ro\\\\ute\\nx\""), "{body}");
        // No raw newline appears inside a sample line.
        for line in body.lines() {
            if line.starts_with("rag_http_requests_total{") {
                assert!(line.contains("} "), "{line}");
            }
        }
    }

    #[test]
    fn histogram_buckets_are_cumulative() {
        let metrics = Metrics::new();
        metrics.record_http("GET", "/health", 200, 0.003);
        metrics.record_http("GET", "/health", 200, 0.007);
        metrics.record_http("GET", "/health", 200, 42.0);
        let body = metrics.render(1, 2, Some(4));
        // le=0.005 catches only the first; le=0.01 catches two; +Inf catches all.
        assert!(body.contains("le=\"0.005\"") && body.contains("} 1\n"), "{body}");
        assert!(body.contains("le=\"0.01\"") && body.contains("} 2\n"), "{body}");
        assert!(body.contains("le=\"+Inf\"") && body.contains("} 3\n"), "{body}");
        assert!(body.contains("rag_http_request_duration_seconds_count"));
        assert!(body.contains("rag_documents 1"));
        assert!(body.contains("rag_chunks 2"));
        assert!(body.contains("rag_embedding_dim 4"));
    }

    #[test]
    fn gauges_default_dim_zero_and_domain_counters() {
        let metrics = Metrics::new();
        metrics.record_search("success");
        metrics.record_search("error");
        metrics.record_search("success");
        metrics.record_index_change("upsert");
        metrics.record_index_change("delete");
        metrics.record_chunk();
        let body = metrics.render(0, 0, None);
        assert!(body.contains("rag_search_requests_total{status=\"success\"} 2"));
        assert!(body.contains("rag_search_requests_total{status=\"error\"} 1"));
        assert!(body.contains("rag_index_changes_total{operation=\"upsert\"} 1"));
        assert!(body.contains("rag_index_changes_total{operation=\"delete\"} 1"));
        assert!(body.contains("rag_chunk_requests_total 1"));
        assert!(body.contains("rag_embedding_dim 0"));
    }
}
