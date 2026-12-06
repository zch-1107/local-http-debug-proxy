#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CONFIG_FILE="${1:-${PROXY_CONFIG:-$SCRIPT_DIR/proxy.properties}}"
SRC_DIR="$SCRIPT_DIR/src"
BUILD_DIR="$SCRIPT_DIR/build"
RUN_DIR="${PROXY_RUN_DIR:-$SCRIPT_DIR/run}"
LOG_DIR="${PROXY_LOG_DIR:-$SCRIPT_DIR/logs}"
PID_FILE="${PROXY_PID_FILE:-$RUN_DIR/proxy.pid}"
CFG_META_FILE="${PROXY_CFG_META_FILE:-$RUN_DIR/proxy.config}"
LOG_FILE="${PROXY_LOG_FILE:-$LOG_DIR/proxy.log}"

if ! command -v java >/dev/null 2>&1 || ! command -v javac >/dev/null 2>&1; then
    echo "[ERROR] JDK (java and javac) is required and must be in PATH." >&2
    exit 1
fi

if [ ! -f "$CONFIG_FILE" ]; then
    echo "[ERROR] Config file not found: $CONFIG_FILE" >&2
    exit 1
fi

mkdir -p "$RUN_DIR" "$LOG_DIR" "$BUILD_DIR"

is_running_proxy() {
    local pid="$1"
    if ! kill -0 "$pid" 2>/dev/null; then
        return 1
    fi
    local args
    args="$(ps -p "$pid" -o args= 2>/dev/null || true)"
    case "$args" in
        *com.debugproxy.Main*) return 0 ;;
        *) return 1 ;;
    esac
}

if [ -f "$PID_FILE" ]; then
    OLD_PID="$(tr -d '[:space:]' < "$PID_FILE" || true)"
    if [ -n "$OLD_PID" ] && is_running_proxy "$OLD_PID"; then
        echo "[INFO] Java proxy is already running (PID: $OLD_PID)."
        exit 0
    else
        echo "[WARN] Removing stale PID file: $PID_FILE"
        rm -f "$PID_FILE" "$CFG_META_FILE"
    fi
fi

MARKER_FILE="$BUILD_DIR/.compiled"
NEEDS_COMPILE=0
if [ ! -f "$BUILD_DIR/com/debugproxy/Main.class" ] || [ ! -f "$MARKER_FILE" ]; then
    NEEDS_COMPILE=1
elif [ -n "$(find "$SRC_DIR" -name '*.java' -newer "$MARKER_FILE" 2>/dev/null)" ]; then
    NEEDS_COMPILE=1
fi

if [ "$NEEDS_COMPILE" -eq 1 ]; then
    echo "[INFO] Compiling Java sources..."
    javac -encoding UTF-8 -d "$BUILD_DIR" "$SRC_DIR"/com/debugproxy/*.java
    touch "$MARKER_FILE"
fi

get_prop() {
    local key="$1"
    local def="$2"
    local val
    val="$(grep -E "^[[:space:]]*${key}[[:space:]]*=" "$CONFIG_FILE" | tail -n 1 | sed -E 's/^[^=]*=[[:space:]]*//' | tr -d '\r' | sed -E 's/[[:space:]]+$//' || true)"
    if [ -z "$val" ]; then
        echo "$def"
    else
        echo "$val"
    fi
}

LISTEN_HOST="$(get_prop "listen.host" "127.0.0.1")"
LISTEN_PORT="$(get_prop "listen.port" "80")"

LOG_START_LINE=0
if [ -f "$LOG_FILE" ]; then
    LOG_START_LINE="$(wc -l < "$LOG_FILE" 2>/dev/null || echo 0)"
fi

nohup java \
    -Dsun.net.http.allowRestrictedHeaders=true \
    -cp "$BUILD_DIR" \
    com.debugproxy.Main --config "$CONFIG_FILE" >> "$LOG_FILE" 2>&1 &
NEW_PID=$!
echo "$NEW_PID" > "$PID_FILE"
echo "$CONFIG_FILE" > "$CFG_META_FILE"

READY=0
for _ in $(seq 1 15); do
    if ! kill -0 "$NEW_PID" 2>/dev/null; then
        break
    fi
    if command -v ss >/dev/null 2>&1; then
        if ss -lnt 2>/dev/null | grep -qE "[:.]${LISTEN_PORT}[[:space:]]"; then
            READY=1
            break
        fi
    else
        sleep 0.2
        if kill -0 "$NEW_PID" 2>/dev/null; then
            READY=1
            break
        fi
    fi
    sleep 0.2
done

if ! kill -0 "$NEW_PID" 2>/dev/null; then
    echo "[ERROR] Java proxy exited unexpectedly during startup." >&2
    rm -f "$PID_FILE" "$CFG_META_FILE"
    if [ -f "$LOG_FILE" ]; then
        echo "--- Recent Log Output ---" >&2
        tail -n +$((LOG_START_LINE + 1)) "$LOG_FILE" | tail -n 30 >&2 || true
        if tail -n +$((LOG_START_LINE + 1)) "$LOG_FILE" | grep -qiE "Permission denied|Failed to bind"; then
            echo "[HINT] Binding port $LISTEN_PORT requires elevated privileges. Run with sudo, grant CAP_NET_BIND_SERVICE, or use a port >= 1024." >&2
        fi
    fi
    exit 1
fi

if [ "$READY" -eq 0 ]; then
    echo "[WARN] Process started (PID: $NEW_PID) but port $LISTEN_PORT not confirmed listening yet. Check log: $LOG_FILE" >&2
fi

echo "[OK] Java proxy started (PID: $NEW_PID, listen: http://$LISTEN_HOST:$LISTEN_PORT, config: $CONFIG_FILE, log: $LOG_FILE)"
