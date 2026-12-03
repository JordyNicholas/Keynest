#!/usr/bin/env bash
# Disposable CI fixture helper: wait for the loopback Compose API readiness probe after a restart.
set -euo pipefail
for _ in $(seq 1 90); do
  if curl -fsS -o /dev/null http://127.0.0.1:8080/actuator/health/readiness; then exit 0; fi
  sleep 2
done
echo "KEYNEST_FIXTURE_API_NOT_READY" >&2
exit 1
