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
ENV_EXAMPLE = REPO_ROOT / ".env.example"
ENV_REFERENCE_MD = REPO_ROOT / "docs" / "ENV_REFERENCE.md"
NIGHTLY_YML = REPO_ROOT / ".github" / "workflows" / "nightly.yml"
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

    EXPECTED_SEVERITY = {
        "RagServiceDown": "critical",
        "RagGatewayHigh5xxRate": "warning",
        "RagGatewayHighLatencyP95": "warning",
        "RagIngestQueueBacklog": "warning",
        "RagIngestJobFailures": "warning",
        "RagUpstreamFailures": "warning",
    }

    def alert_blocks(self) -> dict:
        # Split alerts.yml into one block per `- alert:` rule so every
        # assertion below is per-rule, never vacuous global text counts.
        matches = list(re.finditer(r"(?m)^\s*- alert:\s*(\w+)\s*$", self.alerts))
        blocks = {}
        for i, match in enumerate(matches):
            end = matches[i + 1].start() if i + 1 < len(matches) else len(self.alerts)
            blocks[match.group(1)] = self.alerts[match.start() : end]
        return blocks

    def test_alert_names_group_and_labels(self) -> None:
        self.assertIn("groups:", self.alerts)
        self.assertIn("name: ragv2", self.alerts)
        blocks = self.alert_blocks()
        self.assertEqual(set(blocks), set(REQUIRED_ALERTS))
        for name, block in blocks.items():
            self.assertIn(f"alert: {name}", block, name)
            self.assertIn(f"severity: {self.EXPECTED_SEVERITY[name]}", block, name)
            self.assertIn("summary:", block, name)
            self.assertIn("description:", block, name)
            self.assertIn(f"expr: {EXPECTED_EXPRESSIONS[name]}", block, name)

    def test_alert_expressions_exact(self) -> None:
        for name, expr in EXPECTED_EXPRESSIONS.items():
            self.assertIn(f"expr: {expr}", self.alerts, name)

    def test_alert_metric_whitelist_and_labels(self) -> None:
        expr_lines = [
            line.strip()
            for line in self.alerts.splitlines()
            if line.strip().startswith("expr:")
        ]
        self.assertEqual(len(expr_lines), len(REQUIRED_ALERTS))
        exprs_text = "\n".join(expr_lines)
        # Structural label checks (exact PromQL fragments, not substrings
        # that could match unrelated prose).
        for fragment in (
            'status=~"5.."',
            "sum by (le)",
            'uri!~"/metrics.*"',
            'outcome="failed"',
        ):
            self.assertIn(fragment, exprs_text, fragment)
        self.assertIn("up == 0", exprs_text)
        # Every rag_*/http_* metric referenced in expressions must be in
        # the exported whitelist, and every whitelisted service metric
        # must actually be referenced (exact set equality in both
        # directions, so stray or missing names both fail).
        referenced = set(re.findall(r"\b(?:rag|http)_[a-z0-9_]*", exprs_text))
        self.assertEqual(referenced, METRIC_WHITELIST - {"up"})
        # Any other underscored identifier in an expression must be a
        # known PromQL function, never an unexported metric.
        underscored = set(re.findall(r"\b[a-z][a-z0-9]*_[a-z0-9_]+\b", exprs_text))
        allowed_functions = {"histogram_quantile", "clamp_min"}
        self.assertEqual(underscored - METRIC_WHITELIST - allowed_functions, set())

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

    def test_metrics_config_and_public_exposure_guidance_documented(self) -> None:
        readme = read_required(README_MD)
        usage = read_required(USAGE_MD)
        env_example = read_required(ENV_EXAMPLE)
        env_reference = read_required(ENV_REFERENCE_MD)
        for name, text in (("README.md", readme), ("docs/USAGE.md", usage)):
            self.assertIn("RAG_METRICS_TOKEN=$(openssl rand -hex 32)", text, name)
            self.assertIn("RAG_METRICS_ENABLED=false", text, name)
        readme_expose = readme.split("## Expose and protect", 1)[1].split("\n## ", 1)[0]
        self.assertIn("RAG_API_KEY=$(openssl rand -hex 32)", readme_expose)
        self.assertIn("RAG_METRICS_TOKEN=$(openssl rand -hex 32)", readme_expose)
        self.assertIn("RAG_METRICS_ENABLED=false", readme_expose)
        self.assertIn("loopback", readme_expose.lower())
        usage_expose = usage.split("## 9. Authentication and exposure", 1)[1].split("\n## 10.", 1)[0]
        self.assertIn("RAG_API_KEY=$(openssl rand -hex 32)", usage_expose)
        self.assertIn("RAG_METRICS_TOKEN=$(openssl rand -hex 32)", usage_expose)
        self.assertIn("RAG_METRICS_ENABLED=false", usage_expose)
        self.assertIn("PowerShell", usage_expose)
        self.assertIn("RAG_METRICS_TOKEN", usage_expose)
        self.assertIn("docs/ENV_REFERENCE.md", env_example)
        self.assertIn("RAG_METRICS_ENABLED", env_reference)
        self.assertIn("RAG_METRICS_TOKEN", env_reference)
        self.assertIn("fails at startup", env_reference)
        config_ref = usage.split("## 11. Configuration reference", 1)[1].split("\n## 12.", 1)[0]
        for needle in (
            "RAG_METRICS_ENABLED",
            "RAG_METRICS_TOKEN",
            "default `true`",
            "16–256",
            "fails closed",
            "RAG_METRICS_ENABLED=false",
            "404",
        ):
            self.assertIn(needle, config_ref, needle)
        operations = self.operations
        for needle in (
            "RAG_METRICS_TOKEN",
            "RAG_METRICS_ENABLED=false",
            "RAG_API_KEY",
            "fails",
        ):
            self.assertIn(needle, operations, needle)

    def test_soak_ingest_concurrency_matches_nightly_and_docs(self) -> None:
        nightly = read_required(NIGHTLY_YML)
        concurrency_match = re.search(
            r"soak_test\.py[^\n]*--concurrency\s+(\d+)", nightly
        )
        self.assertIsNotNone(concurrency_match, "nightly soak --concurrency missing")
        concurrency = int(concurrency_match.group(1))
        self.assertGreaterEqual(concurrency, 2)
        stack_step = nightly.split("Start dev demo stack", 1)[1].split(
            "- name:", 1
        )[0]
        ingest_concurrency = re.search(
            r'(?m)^\s+RAG_MAX_CONCURRENT_INGESTS:\s*["\']?(\d+)["\']?\s*$', stack_step
        )
        self.assertIsNotNone(
            ingest_concurrency, "nightly start step lacks RAG_MAX_CONCURRENT_INGESTS"
        )
        self.assertGreaterEqual(int(ingest_concurrency.group(1)), concurrency)
        for var in (
            "RAG_RATE_LIMIT_QUERY_PER_MINUTE",
            "RAG_RATE_LIMIT_INGEST_PER_MINUTE",
            "RAG_RATE_LIMIT_AUTH_FAILURES_PER_MINUTE",
        ):
            self.assertRegex(stack_step, rf"(?m)^\s+{var}:\s*")

        soak_section = self.operations.split("## 4. Soak tests", 1)[1].split(
            "\n## 5.", 1
        )[0]
        recipe_match = re.search(
            r"RAG_MAX_CONCURRENT_INGESTS=(\d+)[ \t]*\\", soak_section
        )
        self.assertIsNotNone(
            recipe_match, "OPERATIONS soak recipe lacks RAG_MAX_CONCURRENT_INGESTS"
        )
        self.assertGreaterEqual(int(recipe_match.group(1)), concurrency)
        self.assertIn("--no-ingest", soak_section)
        usage_soak = read_required(USAGE_MD).split(
            "Soak-test the running stack", 1
        )[1].split("### Testing matrix", 1)[0]
        self.assertIn("RAG_MAX_CONCURRENT_INGESTS=4", usage_soak)
        self.assertIn("--no-ingest", usage_soak)


if __name__ == "__main__":
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(MonitoringAssetsTest)
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    sys.exit(0 if result.wasSuccessful() else 1)
