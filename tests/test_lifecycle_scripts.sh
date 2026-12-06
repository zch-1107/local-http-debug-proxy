#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TMP_DIR="$(mktemp -d -t proxy-lifecycle-XXXXXX)"

cleanup() {
    # Ensure no background test servers remain running
    if [ -n "${PY_RUN_DIR:-}" ] && [ -f "$PY_RUN_DIR/proxy.pid" ]; then
        PROXY_RUN_DIR="$PY_RUN_DIR" PROXY_LOG_DIR="$PY_LOG_DIR" "$REPO_ROOT/python-proxy/stop.sh" >/dev/null 2>&1 || true
    fi
    if [ -n "${JAVA_RUN_DIR:-}" ] && [ -f "$JAVA_RUN_DIR/proxy.pid" ]; then
        PROXY_RUN_DIR="$JAVA_RUN_DIR" PROXY_LOG_DIR="$JAVA_LOG_DIR" "$REPO_ROOT/java-proxy/stop.sh" >/dev/null 2>&1 || true
    fi
    if [ -n "${MOCK_PID:-}" ] && kill -0 "$MOCK_PID" 2>/dev/null; then
        kill "$MOCK_PID" 2>/dev/null || true
        wait "$MOCK_PID" 2>/dev/null || true
    fi
    rm -rf "$TMP_DIR"
}
trap cleanup EXIT

# Start a single lightweight mock HTTP server for live lifecycle verification
MOCK_PORT_FILE="$TMP_DIR/mock.port"
python3 - "$MOCK_PORT_FILE" <<'EOF' &
import http.server, json, sys
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        b = json.dumps({"path": self.path, "host": self.headers.get("Host")}).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)
    def log_message(self, *a): pass
srv = http.server.HTTPServer(("127.0.0.1", 0), H)
with open(sys.argv[1], "w") as f:
    f.write(str(srv.server_address[1]))
srv.serve_forever()
EOF
MOCK_PID=$!

for _ in $(seq 1 40); do
    if [ -s "$MOCK_PORT_FILE" ]; then break; fi
    sleep 0.1
done
MOCK_PORT="$(cat "$MOCK_PORT_FILE")"

get_free_port() {
    python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()'
}

verify_http() {
    local port="$1"
    python3 - "$port" <<'EOF'
import http.client, json, sys
c = http.client.HTTPConnection("127.0.0.1", int(sys.argv[1]), timeout=5)
c.request("GET", "/_web_argm/api/ping?x=1", headers={"Host": "test.example.com"})
r = c.getresponse()
assert r.status == 200, f"Unexpected status {r.status}"
d = json.loads(r.read().decode("utf-8"))
assert d["path"] == "/api/ping?x=1", f"Unexpected path {d}"
c.close()
EOF
}

echo "=== Testing Python lifecycle scripts ==="
PY_PORT="$(get_free_port)"
PY_RUN_DIR="$TMP_DIR/py_run"
PY_LOG_DIR="$TMP_DIR/py_logs"
PY_CFG="$TMP_DIR/py_config.json"
cat > "$PY_CFG" <<EOF
{
  "listen_host": "127.0.0.1",
  "listen_port": $PY_PORT,
  "prefix": "/_web_argm/",
  "local_base": "http://127.0.0.1:$MOCK_PORT",
  "upstream_base": "http://127.0.0.1:$MOCK_PORT",
  "upstream_host_header": "test.example.com"
}
EOF

set +e
PROXY_RUN_DIR="$PY_RUN_DIR" PROXY_LOG_DIR="$PY_LOG_DIR" "$REPO_ROOT/python-proxy/status.sh"
RC_STOPPED=$?
set -e
[ "$RC_STOPPED" -eq 3 ]

PROXY_RUN_DIR="$PY_RUN_DIR" PROXY_LOG_DIR="$PY_LOG_DIR" "$REPO_ROOT/python-proxy/start.sh" "$PY_CFG"
PID1="$(cat "$PY_RUN_DIR/proxy.pid")"
PROXY_RUN_DIR="$PY_RUN_DIR" PROXY_LOG_DIR="$PY_LOG_DIR" "$REPO_ROOT/python-proxy/status.sh"
verify_http "$PY_PORT"

# Duplicate start guard must keep same PID
PROXY_RUN_DIR="$PY_RUN_DIR" PROXY_LOG_DIR="$PY_LOG_DIR" "$REPO_ROOT/python-proxy/start.sh" "$PY_CFG"
PID2="$(cat "$PY_RUN_DIR/proxy.pid")"
[ "$PID1" = "$PID2" ]

PROXY_RUN_DIR="$PY_RUN_DIR" PROXY_LOG_DIR="$PY_LOG_DIR" "$REPO_ROOT/python-proxy/stop.sh"
set +e
PROXY_RUN_DIR="$PY_RUN_DIR" PROXY_LOG_DIR="$PY_LOG_DIR" "$REPO_ROOT/python-proxy/status.sh"
RC_AFTER_STOP=$?
set -e
[ "$RC_AFTER_STOP" -eq 3 ]
echo "[PASS] Python lifecycle scripts verified."

echo "=== Testing Java 8 lifecycle scripts ==="
JAVA_PORT="$(get_free_port)"
JAVA_RUN_DIR="$TMP_DIR/java_run"
JAVA_LOG_DIR="$TMP_DIR/java_logs"
JAVA_CFG="$TMP_DIR/java_proxy.properties"
cat > "$JAVA_CFG" <<EOF
listen.host=127.0.0.1
listen.port=$JAVA_PORT
prefix=/_web_argm/
local.base=http://127.0.0.1:$MOCK_PORT
upstream.base=http://127.0.0.1:$MOCK_PORT
upstream.host=test.example.com
timeout.seconds=10
max.body.bytes=10485760
EOF

set +e
PROXY_RUN_DIR="$JAVA_RUN_DIR" PROXY_LOG_DIR="$JAVA_LOG_DIR" "$REPO_ROOT/java-proxy/status.sh"
RC_J_STOPPED=$?
set -e
[ "$RC_J_STOPPED" -eq 3 ]

PROXY_RUN_DIR="$JAVA_RUN_DIR" PROXY_LOG_DIR="$JAVA_LOG_DIR" "$REPO_ROOT/java-proxy/start.sh" "$JAVA_CFG"
JPID1="$(cat "$JAVA_RUN_DIR/proxy.pid")"
PROXY_RUN_DIR="$JAVA_RUN_DIR" PROXY_LOG_DIR="$JAVA_LOG_DIR" "$REPO_ROOT/java-proxy/status.sh"
verify_http "$JAVA_PORT"

# Duplicate start guard must keep same PID
PROXY_RUN_DIR="$JAVA_RUN_DIR" PROXY_LOG_DIR="$JAVA_LOG_DIR" "$REPO_ROOT/java-proxy/start.sh" "$JAVA_CFG"
JPID2="$(cat "$JAVA_RUN_DIR/proxy.pid")"
[ "$JPID1" = "$JPID2" ]

PROXY_RUN_DIR="$JAVA_RUN_DIR" PROXY_LOG_DIR="$JAVA_LOG_DIR" "$REPO_ROOT/java-proxy/stop.sh"
set +e
PROXY_RUN_DIR="$JAVA_RUN_DIR" PROXY_LOG_DIR="$JAVA_LOG_DIR" "$REPO_ROOT/java-proxy/status.sh"
RC_J_AFTER_STOP=$?
set -e
[ "$RC_J_AFTER_STOP" -eq 3 ]
echo "[PASS] Java 8 lifecycle scripts verified."
