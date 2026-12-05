#!/bin/sh
set -eu

REPO_DIR=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
COLLECTOR_BIN=${OTELCOL_BIN:-}
CONFIG_PATH="$REPO_DIR/integrations/longo-opentelemetry/src/test/resources/otel-collector-conformance.yaml"
EVIDENCE_PATH="$REPO_DIR/integrations/longo-opentelemetry/target/otel-collector-conformance.log"
TEMP_DIR=$(mktemp -d /tmp/longo-otel.XXXXXX)
COLLECTOR_LOG="$TEMP_DIR/collector.log"
COLLECTOR_PID=

cleanup() {
    if [ -n "$COLLECTOR_PID" ] && kill -0 "$COLLECTOR_PID" 2>/dev/null; then
        kill "$COLLECTOR_PID" 2>/dev/null || true
        wait "$COLLECTOR_PID" 2>/dev/null || true
    fi
    if [ -f "$COLLECTOR_LOG" ]; then
        mkdir -p "$(dirname -- "$EVIDENCE_PATH")"
        cp "$COLLECTOR_LOG" "$EVIDENCE_PATH"
    fi
    rm -rf "$TEMP_DIR"
}
trap cleanup 0
trap 'exit 130' INT TERM HUP

if [ -z "$COLLECTOR_BIN" ] || [ ! -x "$COLLECTOR_BIN" ]; then
    echo "OTELCOL_BIN must name an executable OpenTelemetry Collector binary" >&2
    exit 2
fi
for command_name in curl rg ruby; do
    if ! command -v "$command_name" >/dev/null 2>&1; then
        echo "Required command is unavailable: $command_name" >&2
        exit 2
    fi
done

free_port() {
    ruby -rsocket -e \
        'server = TCPServer.new("127.0.0.1", 0); puts server.addr[1]; server.close'
}

OTLP_HTTP_PORT=$(free_port)
OTEL_HEALTH_PORT=$(free_port)
export LONGO_OTEL_HTTP_PORT="$OTLP_HTTP_PORT"
export LONGO_OTEL_HEALTH_PORT="$OTEL_HEALTH_PORT"

"$COLLECTOR_BIN" --config="$CONFIG_PATH" >"$COLLECTOR_LOG" 2>&1 &
COLLECTOR_PID=$!

attempt=0
until curl -fsS "http://127.0.0.1:$OTEL_HEALTH_PORT/" >/dev/null 2>&1; do
    if ! kill -0 "$COLLECTOR_PID" 2>/dev/null; then
        echo "OpenTelemetry Collector stopped before becoming healthy" >&2
        sed -n '1,240p' "$COLLECTOR_LOG" >&2
        exit 1
    fi
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 80 ]; then
        echo "OpenTelemetry Collector health check timed out" >&2
        sed -n '1,240p' "$COLLECTOR_LOG" >&2
        exit 1
    fi
    sleep 0.25
done

"$REPO_DIR/mvnw" -B -ntp \
    -f "$REPO_DIR/pom.xml" \
    -pl :longo-opentelemetry -am \
    -Potel-collector verify \
    -Dlongo.otel.endpoint="http://127.0.0.1:$OTLP_HTTP_PORT"

for expected in \
    longo.run \
    longo.model \
    longo.run.duration \
    longo.model.duration
do
    attempt=0
    until rg -F "$expected" "$COLLECTOR_LOG" >/dev/null 2>&1; do
        attempt=$((attempt + 1))
        if [ "$attempt" -ge 40 ]; then
            echo "Collector evidence is missing: $expected" >&2
            sed -n '1,320p' "$COLLECTOR_LOG" >&2
            exit 1
        fi
        sleep 0.25
    done
done

for secret in \
    collector-prompt-secret-64bd \
    collector-instruction-secret-48ac \
    collector-output-secret-15f2
do
    if rg -F "$secret" "$COLLECTOR_LOG" >/dev/null 2>&1; then
        echo "Collector evidence leaked protected content: $secret" >&2
        exit 1
    fi
done

echo "OpenTelemetry Collector conformance verified: OTLP/HTTP traces+metrics, redaction"
