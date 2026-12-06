#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RUN_DIR="${PROXY_RUN_DIR:-$SCRIPT_DIR/run}"
LOG_DIR="${PROXY_LOG_DIR:-$SCRIPT_DIR/logs}"
PID_FILE="${PROXY_PID_FILE:-$RUN_DIR/proxy.pid}"
CFG_META_FILE="${PROXY_CFG_META_FILE:-$RUN_DIR/proxy.config}"
LOG_FILE="${PROXY_LOG_FILE:-$LOG_DIR/proxy.log}"

if [ ! -f "$PID_FILE" ]; then
    echo "Status: STOPPED (no PID file)"
    exit 3
fi

PID="$(tr -d '[:space:]' < "$PID_FILE" || true)"
if [ -z "$PID" ] || ! kill -0 "$PID" 2>/dev/null; then
    echo "Status: STOPPED (stale PID file for PID ${PID:-unknown})"
    exit 3
fi

ARGS="$(ps -p "$PID" -o args= 2>/dev/null || true)"
case "$ARGS" in
    *com.debugproxy.Main*) ;;
    *)
        echo "Status: STOPPED (PID $PID belongs to another process: $ARGS)"
        exit 3
        ;;
esac

CONFIG_FILE="unknown"
if [ -f "$CFG_META_FILE" ]; then
    CONFIG_FILE="$(cat "$CFG_META_FILE" 2>/dev/null || echo unknown)"
fi

LISTEN_INFO="unknown"
if [ -f "$CONFIG_FILE" ]; then
    L_HOST="$(grep -E '^[[:space:]]*listen\.host[[:space:]]*=' "$CONFIG_FILE" | tail -n 1 | sed -E 's/^[^=]*=[[:space:]]*//' | tr -d '\r' | sed -E 's/[[:space:]]+$//' || true)"
    L_PORT="$(grep -E '^[[:space:]]*listen\.port[[:space:]]*=' "$CONFIG_FILE" | tail -n 1 | sed -E 's/^[^=]*=[[:space:]]*//' | tr -d '\r' | sed -E 's/[[:space:]]+$//' || true)"
    LISTEN_INFO="http://${L_HOST:-127.0.0.1}:${L_PORT:-80}"
fi

UPTIME="$(ps -p "$PID" -o etime= 2>/dev/null | tr -d '[:space:]' || echo "unknown")"

echo "Status: RUNNING"
echo "PID: $PID"
echo "Uptime: $UPTIME"
echo "Listen: $LISTEN_INFO"
echo "Config: $CONFIG_FILE"
echo "Log: $LOG_FILE"
exit 0
