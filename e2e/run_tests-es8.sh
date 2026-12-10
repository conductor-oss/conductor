#!/bin/bash
set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# docker compose reads COMPOSE_FILE; the e2e overlay turns on the features the tests need.
export COMPOSE_FILE="$SCRIPT_DIR/../docker/docker-compose-es8.yaml:$SCRIPT_DIR/../docker/docker-compose-e2e.yaml"
STORAGE_DIR="/tmp/conductor-file-storage-e2e"
export SERVER_ROOT_URI="${SERVER_ROOT_URI:-http://localhost:8000}"

cleanup() {
    docker compose down -v || true
}

# Register cleanup before compose operations so partial startup, health failures,
# interrupted runs, and test failures all remove containers and volumes.
trap cleanup EXIT

echo "Preparing shared storage dir at $STORAGE_DIR ..."
rm -rf "$STORAGE_DIR"
mkdir -p "$STORAGE_DIR"

echo "Starting Conductor (Redis + Elasticsearch 8)..."
# CI builds the server image once (build-server-image job) and pre-loads it;
# SKIP_SERVER_BUILD=1 skips the per-flavor rebuild of the identical image.
if [ "${SKIP_SERVER_BUILD:-0}" != "1" ]; then
    docker compose build conductor-server
fi
docker compose up -d

echo "Waiting for Conductor server at $SERVER_ROOT_URI/health ..."
for i in $(seq 1 300); do
    if curl -sf "$SERVER_ROOT_URI/health" > /dev/null 2>&1; then
        echo "Conductor is up after ${i} attempt(s)!"
        break
    fi
    if [ "$i" -eq 300 ]; then
        echo "ERROR: Conductor did not start in time"
        docker compose logs conductor-server 2>/dev/null || docker compose logs
        exit 1
    fi
    echo "  Attempt $i/300 — waiting 1s..."
    sleep 1
done

cd "$SCRIPT_DIR/.."
set +e

# Run the MCP conformance suite CONCURRENTLY with the gradle e2e tests - both
# target the same server and are independent; serializing them wasted ~25s.
CONFORMANCE_PID=""
if [ "${RUN_MCP_CONFORMANCE:-0}" = "1" ]; then
    CONDUCTOR_URL="$SERVER_ROOT_URI" ./e2e/mcp-conformance/run_conformance.sh > /tmp/mcp-conformance.log 2>&1 &
    CONFORMANCE_PID=$!
fi

./gradlew :conductor-e2e:test -PrunE2E -DSERVER_ROOT_URI="$SERVER_ROOT_URI" "$@"
EXIT_CODE=$?

if [ -n "$CONFORMANCE_PID" ]; then
    if ! wait "$CONFORMANCE_PID"; then
        echo "MCP conformance suite FAILED:"
        cat /tmp/mcp-conformance.log
        EXIT_CODE=1
    else
        tail -5 /tmp/mcp-conformance.log
    fi
fi
exit $EXIT_CODE
