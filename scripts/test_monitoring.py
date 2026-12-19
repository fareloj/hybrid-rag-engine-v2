#!/usr/bin/env python3
"""Stdlib checks for the Prometheus scrape config, alert rules, and ops docs.

Run: python scripts/test_monitoring.py
Reads the monitoring assets as text (no YAML dependency) and verifies:
- scrape jobs/targets/paths for all three services;
- the exact alert names/expressions/labels from the Front 4 design;
- every metric referenced by alerts.yml is actually exported (whitelist,
  cross-checked against the gateway live-exposition test);
- no inline secrets/tokens in the ops assets;
- docs mention /metrics and X-Request-Id.
"""

from __future__ import annotations

import re
import sys
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
PROMETHEUS_YML = REPO_ROOT / "ops" / "monitoring" / "prometheus.yml"
ALERTS_YML = REPO_ROOT / "ops" / "monitoring" / "alerts.yml"
OPERATIONS_MD = REPO_ROOT / "docs" / "OPERATIONS.md"
README_MD = REPO_ROOT / "README.md"
USAGE_MD = REPO_ROOT / "docs" / "USAGE.md"
GATEWAY_EXPOSURE_TEST = (
    REPO_ROOT
    / "gateway-java/src/test/java/com/ragv2/gateway/MetricsExposureTest.java"
)

REQUIRED_ALERTS = [
    "RagServiceDown",
    "RagGatewayHigh5xxRate",
    "RagGatewayHighLatencyP95",
    "RagIngestQueueBacklog",
    "RagIngestJobFailures",
    "RagUpstreamFailures",
]

# Metrics actually exported by the services (gateway live exposition asserted
# in MetricsExposureTest, plus Prometheus-added `up`).
METRIC_WHITELIST = {
    "up",
    "http_server_requests_seconds_count",
    "http_server_requests_seconds_bucket",
    "rag_ingest_jobs_queued",
    "rag_ingest_jobs_total",
    "rag_upstream_failures_total",
}

EXPECTED_EXPRESSIONS = {
    "RagServiceDown": "up == 0",
    "RagGatewayHigh5xxRate": (
        'sum(rate(http_server_requests_seconds_count{status=~"5.."}[5m]))'
        " / clamp_min(sum(rate(http_server_requests_seconds_count[5m])), 1e-9) > 0.05"
    ),
    "RagGatewayHighLatencyP95": (
        'histogram_quantile(0.95, sum by (le) '
        '(rate(http_server_requests_seconds_bucket{uri!~"/metrics.*"}[10m]))) > 2'
    ),
    "RagIngestQueueBacklog": "rag_ingest_jobs_queued > 10",
    "RagIngestJobFailures": 'increase(rag_ingest_jobs_total{outcome="failed"}[15m]) > 3',
    "RagUpstreamFailures": "increase(rag_upstream_failures_total[5m]) > 5",
}


def read_required(path: Path) -> str:
    if not path.is_file():
        raise AssertionError(f"missing required file: {path.relative_to(REPO_ROOT)}")
    return path.read_text(encoding="utf-8")


class MonitoringAssetsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.prometheus = read_required(PROMETHEUS_YML)
        cls.alerts = read_required(ALERTS_YML)
        cls.operations = read_required(OPERATIONS_MD)

    def test_prometheus_scrape_jobs_and_targets(self) -> None:
        text = self.prometheus
        self.assertIn("scrape_interval: 15s", text)
        self.assertIn("job_name: gateway-java", text)
        self.assertIn('"gateway-java:8080"', text)
        self.assertIn("job_name: ai-python", text)
        self.assertIn('"ai-python:8001"', text)
        self.assertIn("job_name: engine-rust", text)
        self.assertIn('"engine-rust:8002"', text)
        # Every job scrapes /metrics.
        self.assertEqual(text.count("metrics_path: /metrics"), 3)

    def test_prometheus_token_via_credentials_file_comment_only(self) -> None:
        # The optional gateway metrics token must be referenced through a
        # credentials file in comments, never as an inline secret value.
        self.assertIn("credentials_file", self.prometheus)
        self.assertIn("RAG_METRICS_TOKEN", self.prometheus)
        for line in self.prometheus.splitlines():
            stripped = line.strip()
            if stripped.startswith("#"):
                continue
            self.assertIsNone(
                re.search(r"\b(token|bearer_token|password)\s*:", stripped),
                f"inline secret in prometheus.yml: {line}",
            )
            self.assertIsNone(
                re.search(r"Authorization\s*:\s*Bearer\s+\S+", stripped),
                f"inline bearer token in prometheus.yml: {line}",
            )

    def test_alert_names_group_and_labels(self) -> None:
        text = self.alerts
        self.assertIn("groups:", text)
        self.assertIn("name: ragv2", text)
        for name in REQUIRED_ALERTS:
            self.assertIn(f"alert: {name}", text, name)
        for label in ("severity:", "summary:", "description:"):
            self.assertGreaterEqual(text.count(label), len(REQUIRED_ALERTS), label)
        self.assertIn("severity: critical", text)

    def test_alert_expressions_exact(self) -> None:
        for name, expr in EXPECTED_EXPRESSIONS.items():
            self.assertIn(f"expr: {expr}", self.alerts, name)

    def test_alert_metric_whitelist_and_labels(self) -> None:
        referenced = set(
            re.findall(r"\b(?:rag|http)_[a-z0-9_]*", self.alerts)
        )
        referenced.add("up")  # Prometheus-added synthetic metric.
        unexpected = referenced - METRIC_WHITELIST
        self.assertEqual(unexpected, set(), "alerts reference non-exported metrics")
        for metric in METRIC_WHITELIST - {"up"}:
            self.assertIn(metric, self.alerts, metric)
        # Label names used must match the gateway export contract.
        for label in ("status", "uri", "le", "outcome"):
            self.assertIn(label, self.alerts, label)

    def test_alert_metrics_match_gateway_exposition_test(self) -> None:
        # The live gateway exposition test asserts the same metric+label
        # names in real /metrics output; keep the two in lock-step. The
        # ai-python exposition uses prometheus-client 1.0 content type,
        # gateway/engine-rust use 0.0.4 (documented in OPERATIONS.md).
        fixture = read_required(GATEWAY_EXPOSURE_TEST)
        # Java string literals escape the exposition quotes (status=\"200\").
        for needle in (
            "http_server_requests_seconds_count",
            'status=\\"200\\"',
            'uri=\\"/v1/health\\"',
            "http_server_requests_seconds_bucket",
            "le=",
            "rag_ingest_jobs_queued",
            "rag_ingest_jobs_total",
            'outcome=\\"failed\\"',
            "rag_upstream_failures_total",
            'service=\\"ai-python\\"',
        ):
            self.assertIn(needle, fixture, needle)
        self.assertIn("version=1.0.0", self.operations)
        self.assertIn("version=0.0.4", self.operations)

    def test_no_inline_secrets_in_alerts(self) -> None:
        for line in self.alerts.splitlines():
            stripped = line.strip()
            if stripped.startswith("#"):
                continue
            self.assertIsNone(
                re.search(r"\b(token|bearer_token|password)\s*:", stripped),
                f"inline secret in alerts.yml: {line}",
            )

    def test_operations_doc_covers_metrics_and_request_id(self) -> None:
        text = self.operations
        for needle in (
            "/metrics",
            "X-Request-Id",
            "request_id",
            "duration_ms",
            "RagServiceDown",
            "backup",
            "restore",
            "soak",
        ):
            self.assertIn(needle, text, needle)

    def test_readme_and_usage_link_operations(self) -> None:
        self.assertIn("OPERATIONS.md", read_required(README_MD))
        self.assertIn("OPERATIONS.md", read_required(USAGE_MD))


if __name__ == "__main__":
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(MonitoringAssetsTest)
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    sys.exit(0 if result.wasSuccessful() else 1)
