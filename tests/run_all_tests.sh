#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

echo "============================================================"
echo "1. Syntax & Strict JDK 8 API Compatibility Check"
echo "============================================================"
python3 -m py_compile "$REPO_ROOT/python-proxy/proxy.py"
echo "[PASS] python3 -m py_compile succeeded."

JDK8_TMP="$(mktemp -d -t jdk8-check-XXXXXX)"
trap 'rm -rf "$JDK8_TMP"' EXIT
javac --release 8 -encoding UTF-8 -d "$JDK8_TMP" "$REPO_ROOT"/java-proxy/src/com/debugproxy/*.java
rm -rf "$JDK8_TMP"
echo "[PASS] javac --release 8 compilation succeeded (zero JDK 9+ APIs)."

echo ""
echo "============================================================"
echo "2. End-to-End Parity Suite: Python 3 Proxy"
echo "============================================================"
PROXY_TARGET_MODE=python python3 "$REPO_ROOT/tests/test_proxy_suite.py"

echo ""
echo "============================================================"
echo "3. End-to-End Parity Suite: Java 8 Proxy (auto mode)"
echo "============================================================"
PROXY_TARGET_MODE=java-auto python3 "$REPO_ROOT/tests/test_proxy_suite.py"

echo ""
echo "============================================================"
echo "4. End-to-End Parity Suite: Java 8 Proxy (socket mode)"
echo "============================================================"
PROXY_TARGET_MODE=java-socket python3 "$REPO_ROOT/tests/test_proxy_suite.py"

echo ""
echo "============================================================"
echo "5. Lifecycle Scripts Verification (start / status / stop)"
echo "============================================================"
"$REPO_ROOT/tests/test_lifecycle_scripts.sh"

echo ""
echo "ALL TESTS PASSED!"
