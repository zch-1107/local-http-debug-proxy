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
    *proxy.py*) ;;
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
if [ -f "$CONFIG_FILE" ] && command -v python3 >/dev/null 2>&1; then
    LISTEN_INFO="$(python3 -c '
import json, sys
try:
    with open(sys.argv[1], "r", encoding="utf-8") as f:
        d = json.load(f)
    print("http://{0}:{1}".format(d.get("listen_host", "127.0.0.1"), d.get("listen_port", 80)))
except Exception:
    print("unknown")
' "$CONFIG_FILE" 2>/dev/null || echo "unknown")"
fi

UPTIME="$(ps -p "$PID" -o etime= 2>/dev/null | tr -d '[:space:]' || echo "unknown")"

echo "Status: RUNNING"
echo "PID: $PID"
echo "Uptime: $UPTIME"
echo "Listen: $LISTEN_INFO"
echo "Config: $CONFIG_FILE"
echo "Log: $LOG_FILE"
exit 0
