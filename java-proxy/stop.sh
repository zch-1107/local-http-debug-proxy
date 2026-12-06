#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RUN_DIR="${PROXY_RUN_DIR:-$SCRIPT_DIR/run}"
PID_FILE="${PROXY_PID_FILE:-$RUN_DIR/proxy.pid}"
CFG_META_FILE="${PROXY_CFG_META_FILE:-$RUN_DIR/proxy.config}"

if [ ! -f "$PID_FILE" ]; then
    echo "[INFO] Java proxy is not running (no PID file at $PID_FILE)."
    exit 0
fi

PID="$(tr -d '[:space:]' < "$PID_FILE" || true)"
if [ -z "$PID" ]; then
    rm -f "$PID_FILE" "$CFG_META_FILE"
    echo "[INFO] Removed empty PID file."
    exit 0
fi

if ! kill -0 "$PID" 2>/dev/null; then
    rm -f "$PID_FILE" "$CFG_META_FILE"
    echo "[INFO] Java proxy process $PID is not running (cleaned up stale PID file)."
    exit 0
fi

ARGS="$(ps -p "$PID" -o args= 2>/dev/null || true)"
case "$ARGS" in
    *com.debugproxy.Main*) ;;
    *)
        echo "[WARN] PID $PID does not look like com.debugproxy.Main ('$ARGS'). Removing stale PID file without killing." >&2
        rm -f "$PID_FILE" "$CFG_META_FILE"
        exit 0
        ;;
esac

echo "[INFO] Stopping Java proxy (PID: $PID)..."
kill -TERM "$PID" 2>/dev/null || true

STOPPED=0
for _ in $(seq 1 50); do
    if ! kill -0 "$PID" 2>/dev/null; then
        STOPPED=1
        break
    fi
    sleep 0.2
done

if [ "$STOPPED" -eq 0 ]; then
    echo "[WARN] Process $PID did not stop gracefully after 10s, sending SIGKILL..."
    kill -KILL "$PID" 2>/dev/null || true
    sleep 0.2
fi

rm -f "$PID_FILE" "$CFG_META_FILE"
echo "[OK] Java proxy stopped."
