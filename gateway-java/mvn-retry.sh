#!/bin/sh
# Runs Maven with retries and exponential backoff for transient network/registry errors.
# Retries any non-zero Maven exit so genuine build/test failures are still reported
# after the configured attempts; the last Maven exit status is returned.
set -u

attempts="${MVN_RETRY_ATTEMPTS:-5}"
base_delay="${MVN_RETRY_BASE_DELAY:-2}"

case "$attempts" in
  ''|0*|*[!0-9]*)
    printf 'mvn-retry: MVN_RETRY_ATTEMPTS must be a positive integer (got %s).\n' "$attempts" >&2
    exit 2
    ;;
esac
case "$base_delay" in
  ''|*[!0-9]*|0[0-9]*)
    printf 'mvn-retry: MVN_RETRY_BASE_DELAY must be a non-negative integer (got %s).\n' "$base_delay" >&2
    exit 2
    ;;
esac

delay="$base_delay"
attempt=1
while [ "$attempt" -le "$attempts" ]; do
  printf 'mvn-retry: attempt %s/%s: mvn -B' "$attempt" "$attempts" >&2
  for arg in "$@"; do
    printf ' %s' "$arg" >&2
  done
  printf '\n' >&2

  status=0
  mvn -B "$@" || status=$?
  if [ "$status" -eq 0 ]; then
    printf 'mvn-retry: attempt %s/%s succeeded.\n' "$attempt" "$attempts" >&2
    exit 0
  fi

  printf 'mvn-retry: attempt %s/%s failed with exit code %s.\n' "$attempt" "$attempts" "$status" >&2
  if [ "$attempt" -ge "$attempts" ]; then
    printf 'mvn-retry: giving up after %s attempt(s).\n' "$attempts" >&2
    exit "$status"
  fi

  if [ "$delay" -gt 0 ]; then
    printf 'mvn-retry: retrying in %ss.\n' "$delay" >&2
    sleep "$delay"
    delay=$((delay * 2))
  fi
  attempt=$((attempt + 1))
done
