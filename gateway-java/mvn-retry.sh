#!/bin/sh
# Runs Maven with retries and exponential backoff for transient network/registry errors.
# Retries any non-zero Maven exit so genuine build/test failures are still reported
# after the configured attempts; the last Maven exit status is returned.
# Settings are bounded before any arithmetic so absurd values fail closed with exit 2.
set -u

max_attempts=100
max_delay=3600

attempts="${MVN_RETRY_ATTEMPTS:-5}"
base_delay="${MVN_RETRY_BASE_DELAY:-2}"

case "$attempts" in
  ''|0*|*[!0-9]*)
    printf 'mvn-retry: MVN_RETRY_ATTEMPTS must be an integer between 1 and %s (got %s).\n' "$max_attempts" "$attempts" >&2
    exit 2
    ;;
esac
if [ "${#attempts}" -gt 3 ] || [ "$attempts" -gt "$max_attempts" ]; then
  printf 'mvn-retry: MVN_RETRY_ATTEMPTS must be an integer between 1 and %s (got %s).\n' "$max_attempts" "$attempts" >&2
  exit 2
fi

case "$base_delay" in
  ''|*[!0-9]*|0[0-9]*)
    printf 'mvn-retry: MVN_RETRY_BASE_DELAY must be an integer between 0 and %s (got %s).\n' "$max_delay" "$base_delay" >&2
    exit 2
    ;;
esac
if [ "${#base_delay}" -gt 4 ] || [ "$base_delay" -gt "$max_delay" ]; then
  printf 'mvn-retry: MVN_RETRY_BASE_DELAY must be an integer between 0 and %s (got %s).\n' "$max_delay" "$base_delay" >&2
  exit 2
fi

delay="$base_delay"
attempt=1
while [ "$attempt" -le "$attempts" ]; do
  printf 'mvn-retry: attempt %s/%s\n' "$attempt" "$attempts" >&2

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
    if [ "$delay" -lt "$max_delay" ]; then
      delay=$((delay * 2))
      if [ "$delay" -gt "$max_delay" ]; then
        delay="$max_delay"
      fi
    fi
  fi
  attempt=$((attempt + 1))
done

printf 'mvn-retry: internal error: retry loop exited without a result.\n' >&2
exit 2
