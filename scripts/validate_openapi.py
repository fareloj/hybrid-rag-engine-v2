#!/usr/bin/env python3
"""Validate the static OpenAPI 3.1.1 contract with the pinned validator."""

from __future__ import annotations

import sys
from pathlib import Path

import yaml
from openapi_spec_validator import validate

REPO_ROOT = Path(__file__).resolve().parent.parent
SPEC_PATH = REPO_ROOT / "gateway-java" / "src" / "main" / "resources" / "static" / "v1" / "openapi.yaml"


def main() -> int:
    spec = yaml.safe_load(SPEC_PATH.read_text(encoding="utf-8"))
    validate(spec)
    print(f"OpenAPI contract valid: {SPEC_PATH}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"OpenAPI contract invalid: {exc}", file=sys.stderr)
        raise SystemExit(1)
