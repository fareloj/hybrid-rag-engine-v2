#!/usr/bin/env python3
"""Text-based checks for onboarding and integration documentation.

Run: python scripts/test_docs.py
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
README_MD = REPO_ROOT / "README.md"
USAGE_MD = REPO_ROOT / "docs" / "USAGE.md"
INTEGRATION_MD = REPO_ROOT / "docs" / "INTEGRATION.md"


def read_required(path: Path) -> str:
    if not path.is_file():
        raise AssertionError(f"required file missing: {path}")
    return path.read_text(encoding="utf-8")


class OnboardingDocsTests(unittest.TestCase):
    def test_download_step_before_quick_start(self) -> None:
        for path in (README_MD, USAGE_MD):
            text = read_required(path)
            clone = "git clone https://github.com/fareloj/hybrid-rag-engine-v2.git"
            self.assertIn(clone, text, path)
            self.assertIn("cd hybrid-rag-engine-v2", text, path)
            self.assertIn("Download ZIP", text, path)
            self.assertLess(text.index(clone), text.index("docker compose up -d --wait"), path)

    def test_prerequisites_and_platform_commands(self) -> None:
        for path in (README_MD, USAGE_MD):
            text = read_required(path)
            for needle in (
                "Docker Desktop",
                "Docker Engine",
                "Docker Compose v2",
                "daemon",
                "linux/amd64",
                "linux/arm64",
                "curl.exe",
                "Invoke-RestMethod",
                "powershell -NoProfile -ExecutionPolicy Bypass -File scripts\\smoke.ps1",
                "System.Security.Cryptography.RandomNumberGenerator",
            ):
                self.assertIn(needle, text, f"{needle!r} missing from {path}")

    def test_pull_size_per_architecture(self) -> None:
        for path in (README_MD, USAGE_MD):
            text = read_required(path)
            section = text[: text.index("docker compose up -d --wait")]
            self.assertIn("linux/amd64", section, path)
            self.assertIn("linux/arm64", section, path)
            self.assertRegex(section, r"\b\d+(?:\.\d+)?\s*(?:MiB|MB|GiB|GB)\b", str(path))
            self.assertRegex(section.lower(), r"estimated|manifest|inspect", str(path))
            self.assertIn("docker buildx imagetools inspect", section, path)

    def test_stop_reset_commands_consistent(self) -> None:
        readme = read_required(README_MD)
        usage = read_required(USAGE_MD)
        for text, path in ((readme, README_MD), (usage, USAGE_MD)):
            self.assertIn("docker compose down", text, path)
            self.assertIn("docker compose -f compose.yaml -f compose.dev.yaml down", text, path)
            self.assertIn("-v", text, path)
            self.assertRegex(text.lower(), r"deletes? (?:the )?(?:data )?volumes|destructive", str(path))

    def test_setup_demo_docs(self) -> None:
        usage = read_required(USAGE_MD)
        readme = read_required(README_MD)
        for needle in (
            "-Mode demo",
            "--mode demo",
            "Quick start demo",
            "never reads, creates, backs up, or modifies `.env`",
            "Dry run: update the env file (cloud/local)",
        ):
            self.assertIn(needle, usage, needle)
        self.assertIn("Quick start demo (no keys, no .env changes)", readme)

    def test_setup_happy_path_examples(self) -> None:
        usage = read_required(USAGE_MD)
        examples = usage.split("**Non-interactive examples**", 1)[1].split(
            "**Optional local build", 1
        )[0]
        self.assertNotIn("--dev", examples)
        self.assertNotIn("-Dev", examples)
        self.assertIn("-Mode demo", examples)
        self.assertIn("--mode demo", examples)
        local_build = usage.split("**Optional local build", 1)[1].split(
            "PowerShell parameters:", 1
        )[0]
        self.assertIn("build local images", local_build.lower())
        self.assertIn("-Dev", local_build)
        self.assertIn("--dev", local_build)
        self.assertIn("Dry run: update the env file (cloud/local)", usage)

    def test_credential_pairing_docs(self) -> None:
        usage = read_required(USAGE_MD)
        integration = read_required(INTEGRATION_MD)
        env_example = read_required(REPO_ROOT / ".env.example")
        for needle in (
            "Credential and endpoint pairing",
            "OPENCODE_GO_KEY",
            "same-origin",
            "different-origin",
            "EMBEDDING_URL",
            "LLM_CHAT_URL",
            "fail startup",
        ):
            self.assertIn(needle, usage, needle)
        for needle in (
            "same-origin",
            "OPENCODE_GO_KEY",
            "EMBEDDING_URL",
            "LLM_CHAT_URL",
        ):
            self.assertIn(needle, env_example, needle)
        self.assertIn("OPENCODE_GO_KEY", integration)
        self.assertIn("same-origin", integration)

    def test_openapi_docs_drift(self) -> None:
        usage = read_required(USAGE_MD)
        self.assertIn("`/v1` rejects path separators", usage)
        self.assertIn("legacy `/api` sanitizes", usage)
        self.assertIn("403", usage)
        self.assertIn("`forbidden`", usage)
        self.assertIn("406", usage)
        self.assertIn("`not_acceptable`", usage)
        self.assertIn("sources expose only `score`", usage)
        self.assertIn("vector_score", usage)
        self.assertIn("legacy `/api`", usage)

    def test_readiness_docs(self) -> None:
        usage = read_required(USAGE_MD)
        integration = read_required(INTEGRATION_MD)
        for needle in (
            "/readyz",
            "ai_python_unreachable",
            "engine_rust_unreachable",
            "embedding_provider_config_missing",
            "generation_provider_config_missing",
            "provider_config_unknown",
            "RAG_HEALTH_PROBE_TIMEOUT_MS",
            "Compose healthchecks continue to use `/api/health`",
        ):
            self.assertIn(needle, usage, needle)
        self.assertIn("/readyz", integration)

    def test_limits_config_docs(self) -> None:
        usage = read_required(USAGE_MD)
        env_example = read_required(REPO_ROOT / ".env.example")
        for needle in (
            "`0` = unlimited",
            "must be >= 1",
            "Validation and upgrade note",
            "backend tuning profile",
            "EMBED_BATCH_SIZE",
            "1..256",
        ):
            self.assertIn(needle, usage, needle)
        for needle in (
            "0 = disabled/unlimited",
            "must be >= 1",
            "Backend tuning profile",
            "RAG_RATE_LIMIT_QUERY_PER_MINUTE=600",
            "EMBED_BATCH_SIZE=32",
        ):
            self.assertIn(needle, env_example, needle)

    def test_timeout_config_docs(self) -> None:
        usage = read_required(USAGE_MD)
        env_example = read_required(REPO_ROOT / ".env.example")
        for needle in (
            "AI_PYTHON_TIMEOUT_MS",
            "ENGINE_RUST_TIMEOUT_MS",
            "RAG_HEALTH_PROBE_TIMEOUT_MS",
            "LLM_TIMEOUT_SECONDS",
            "EMBEDDING_TIMEOUT_SECONDS",
            "RAG_STREAM_TIMEOUT_MS",
        ):
            self.assertIn(needle, usage, needle)
            self.assertIn(needle, env_example, needle)

    def test_integration_guide(self) -> None:
        readme = read_required(README_MD)
        usage = read_required(USAGE_MD)
        self.assertIn("INTEGRATION.md", readme)
        self.assertIn("INTEGRATION.md", usage)
        text = read_required(INTEGRATION_MD)
        for needle in (
            "Authorization: Bearer",
            "X-API-Key",
            "/v1/ingest",
            "/v1/ingest/jobs",
            "Idempotency-Key",
            "409 idempotency_conflict",
            "Retry-After",
            "/v1/query",
            "rerank",
            "rerank_lambda",
            "mode: \"bm25\"",
            "event: sources",
            "event: delta",
            "event: done",
            "event: error",
            "enqueue.mjs",
            "ESM",
            "Retry only `429` and `503`",
            "/v1/embeddings",
            "/v1/chat/completions",
            "/v1/models",
            "429",
            "503",
            "409",
            "502",
            "X-Request-Id",
            "RAG_API_KEY",
            "RAG_API_KEYS_FILE",
            "RAG_ALLOWED_HOSTS",
            "metrics token",
            "single gateway",
            "20 MiB",
            "1000",
            "RAG_MAX_CHUNKS_PER_DOC",
            "curl",
            "python3",
            "fetch",
        ):
            self.assertIn(needle, text, needle)
        for forbidden in ("import requests", "from requests", "npm install", "require("):
            self.assertNotIn(forbidden, text, forbidden)


if __name__ == "__main__":
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(OnboardingDocsTests)
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    raise SystemExit(0 if result.wasSuccessful() else 1)
