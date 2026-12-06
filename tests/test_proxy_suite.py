#!/usr/bin/env python3
"""
Automated end-to-end verification and dual-implementation parity test suite.

Supports target modes via PROXY_TARGET_MODE env var:
  - python
  - java-auto
  - java-socket
"""

import concurrent.futures
import hashlib
import http.client
import http.server
import json
import os
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import unittest


REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PYTHON_PROXY_PATH = os.path.join(REPO_ROOT, "python-proxy", "proxy.py")
JAVA_SRC_DIR = os.path.join(REPO_ROOT, "java-proxy", "src")


def find_free_port():
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    return port


def wait_for_port(host, port, timeout=10.0, proc=None):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if proc is not None and proc.poll() is not None:
            raise RuntimeError("Proxy process exited prematurely with code {0}".format(proc.returncode))
        try:
            with socket.create_connection((host, port), timeout=0.3):
                return
        except OSError:
            time.sleep(0.05)
    raise TimeoutError("Timed out waiting for {0}:{1}".format(host, port))


def send_raw_http(host, port, raw_bytes, timeout=5.0):
    sock = socket.create_connection((host, port), timeout=timeout)
    sock.settimeout(timeout)
    try:
        sock.sendall(raw_bytes)
        chunks = []
        while True:
            data = sock.recv(65536)
            if not data:
                break
            chunks.append(data)
        return b"".join(chunks)
    finally:
        sock.close()


def parse_raw_http_response(raw_bytes):
    head_end = raw_bytes.find(b"\r\n\r\n")
    if head_end == -1:
        raise AssertionError("Malformed raw HTTP response (missing header separator): {0!r}".format(raw_bytes[:200]))
    header_block = raw_bytes[:head_end].decode("iso-8859-1")
    body = raw_bytes[head_end + 4:]
    lines = header_block.split("\r\n")
    status_line = lines[0]
    parts = status_line.split(" ", 2)
    status_code = int(parts[1])
    headers = []
    te_chunked = False
    for line in lines[1:]:
        if ":" in line:
            k, v = line.split(":", 1)
            k_s = k.strip()
            v_s = v.strip()
            headers.append((k_s, v_s))
            if k_s.lower() == "transfer-encoding" and "chunked" in v_s.lower():
                te_chunked = True
    if te_chunked:
        decoded = bytearray()
        pos = 0
        while True:
            crlf = body.find(b"\r\n", pos)
            if crlf == -1:
                break
            size_hex = body[pos:crlf].split(b";", 1)[0].strip()
            sz = int(size_hex, 16)
            pos = crlf + 2
            if sz == 0:
                break
            decoded.extend(body[pos:pos + sz])
            pos += sz + 2
        body = bytes(decoded)
    return status_code, headers, body


class RecordingBackendHandler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        return

    def _read_request_body(self):
        te = self.headers.get("Transfer-Encoding", "")
        if "chunked" in te.lower():
            out = bytearray()
            while True:
                line = self.rfile.readline(8192)
                if not line:
                    raise EOFError("Incomplete chunked request")
                sz = int(line.strip().split(b";", 1)[0], 16)
                if sz == 0:
                    while True:
                        t = self.rfile.readline(8192)
                        if not t or t in (b"\r\n", b"\n"):
                            break
                    break
                data = self.rfile.read(sz)
                if len(data) < sz:
                    raise EOFError("Incomplete chunk payload")
                out.extend(data)
                self.rfile.readline(4)
            return bytes(out)
        cl_str = self.headers.get("Content-Length")
        if cl_str is not None and cl_str.strip().isdigit():
            n = int(cl_str.strip())
            return self.rfile.read(n) if n > 0 else b""
        return b""

    def _record_and_respond(self, method):
        try:
            body = self._read_request_body()
        except EOFError:
            self.close_connection = True
            return
        rec = {
            "backend": self.server.backend_name,
            "method": method,
            "path": self.path,
            "host": self.headers.get("Host"),
            "headers": list(self.headers.items()),
            "body_sha256": hashlib.sha256(body).hexdigest(),
            "body_len": len(body),
            "body_utf8": body.decode("utf-8", errors="replace") if len(body) <= 4096 else "<binary>",
        }
        with self.server.lock:
            self.server.records.append(rec)

        path_only = self.path.split("?", 1)[0]

        if path_only == "/slow":
            delay = float(self.headers.get("X-Slow-Seconds", "0.4"))
            time.sleep(delay)
            payload = json.dumps({"slow": True, "backend": self.server.backend_name}).encode("utf-8")
            self._send_fixed(200, "OK", [("Content-Type", "application/json")], payload, method == "HEAD")
            return

        if path_only == "/multi-cookie":
            headers = [
                ("Content-Type", "application/json"),
                ("Set-Cookie", "sid=abc123; Path=/; Expires=Sun, 06 Dec 2026 00:00:00 GMT; HttpOnly"),
                ("Set-Cookie", "pref=dark; Path=/; Domain=127.0.0.1; SameSite=Lax"),
                ("Set-Cookie", "upstream_dom=keep; Path=/; Domain=test.example.com"),
                ("X-Custom-Hop", "should-be-stripped"),
                ("Connection", "close, X-Custom-Hop"),
            ]
            payload = json.dumps(rec).encode("utf-8")
            self._send_fixed(200, "OK", headers, payload, method == "HEAD")
            return

        if path_only.startswith("/redirect/"):
            code = int(path_only.split("/")[2])
            loc = self.headers.get("X-Return-Location", "/login")
            self._send_fixed(code, "Redirect", [("Location", loc), ("Content-Type", "text/plain")], b"redir", method == "HEAD")
            return

        if path_only == "/chunked-resp":
            self.send_response_only(200, "OK")
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Transfer-Encoding", "chunked")
            self.send_header("Connection", "close")
            self.end_headers()
            if method != "HEAD":
                for part in [b"hello-", b"chunked-", b"stream!"]:
                    self.wfile.write("{0:x}\r\n".format(len(part)).encode("ascii") + part + b"\r\n")
                    self.wfile.flush()
                self.wfile.write(b"0\r\n\r\n")
                self.wfile.flush()
            self.close_connection = True
            return

        if path_only == "/large-download":
            blob = (b"0123456789ABCDEF" * 131072)  # 2 MiB
            headers = [
                ("Content-Type", "application/octet-stream"),
                ("X-Expected-Sha256", hashlib.sha256(blob).hexdigest()),
            ]
            self._send_fixed(200, "OK", headers, blob, method == "HEAD")
            return

        if path_only == "/empty-body":
            self._send_fixed(200, "OK", [("Content-Type", "text/plain")], b"", method == "HEAD")
            return

        if path_only == "/no-content":
            self.send_response_only(204, "No Content")
            self.send_header("X-No-Content", "yes")
            self.send_header("Connection", "close")
            self.end_headers()
            self.close_connection = True
            return

        if path_only == "/cors":
            headers = [
                ("Access-Control-Allow-Origin", "http://test.example.com"),
                ("Access-Control-Allow-Methods", "GET, POST, PATCH, OPTIONS"),
                ("Access-Control-Allow-Headers", "Authorization, Content-Type"),
                ("Content-Type", "application/json"),
            ]
            payload = json.dumps(rec).encode("utf-8")
            self._send_fixed(200, "OK", headers, payload, method == "HEAD")
            return

        payload = json.dumps(rec).encode("utf-8")
        self._send_fixed(200, "OK", [("Content-Type", "application/json; charset=utf-8")], payload, method == "HEAD")

    def _send_fixed(self, code, reason, headers, payload, head_only):
        self.send_response_only(code, reason)
        has_cl = False
        for k, v in headers:
            if k.lower() == "content-length":
                has_cl = True
            self.send_header(k, v)
        if not has_cl:
            self.send_header("Content-Length", str(len(payload)))
        self.send_header("Connection", "close")
        self.end_headers()
        if not head_only and payload:
            self.wfile.write(payload)
        self.wfile.flush()
        self.close_connection = True

    def do_GET(self):
        self._record_and_respond("GET")

    def do_POST(self):
        self._record_and_respond("POST")

    def do_PUT(self):
        self._record_and_respond("PUT")

    def do_PATCH(self):
        self._record_and_respond("PATCH")

    def do_DELETE(self):
        self._record_and_respond("DELETE")

    def do_OPTIONS(self):
        self._record_and_respond("OPTIONS")

    def do_HEAD(self):
        self._record_and_respond("HEAD")


class ThreadedMockServer(http.server.ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(self, backend_name):
        self.backend_name = backend_name
        self.records = []
        self.lock = threading.Lock()
        super(ThreadedMockServer, self).__init__(("127.0.0.1", 0), RecordingBackendHandler)

    def clear_records(self):
        with self.lock:
            self.records.clear()


class ProxyProcessManager(object):
    java_build_dir = None

    @classmethod
    def ensure_java_compiled(cls):
        if cls.java_build_dir is None:
            cls.java_build_dir = tempfile.mkdtemp(prefix="proxy-test-classes-")
            java_files = [
                os.path.join(JAVA_SRC_DIR, "com", "debugproxy", f)
                for f in os.listdir(os.path.join(JAVA_SRC_DIR, "com", "debugproxy"))
                if f.endswith(".java")
            ]
            subprocess.run(
                ["javac", "--release", "8", "-encoding", "UTF-8", "-d", cls.java_build_dir] + java_files,
                check=True,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )

    @classmethod
    def cleanup_java_compiled(cls):
        if cls.java_build_dir and os.path.isdir(cls.java_build_dir):
            shutil.rmtree(cls.java_build_dir, ignore_errors=True)
            cls.java_build_dir = None

    @staticmethod
    def write_config(mode, cfg_dir, name, cfg_dict):
        if mode == "python":
            path = os.path.join(cfg_dir, name + ".json")
            with open(path, "w", encoding="utf-8") as f:
                json.dump(cfg_dict, f, indent=2)
            return path

        client_mode = "socket" if mode == "java-socket" else "auto"
        lines = [
            "listen.host=" + str(cfg_dict.get("listen_host", "127.0.0.1")),
            "listen.port=" + str(cfg_dict["listen_port"]),
            "timeout.seconds=" + str(int(cfg_dict.get("request_timeout_seconds", 5))),
            "connect.timeout.seconds=" + str(int(cfg_dict.get("connect_timeout_seconds", 3))),
            "max.body.bytes=" + str(int(cfg_dict.get("max_body_bytes", 10485760))),
            "max.response.body.bytes=" + str(int(cfg_dict.get("max_response_body_bytes", 0))),
            "worker.threads=" + str(int(cfg_dict.get("worker_threads", 16))),
            "max.pending.requests=" + str(int(cfg_dict.get("max_pending_requests", 64))),
            "strict.host.check=" + ("true" if cfg_dict.get("strict_host_check", False) else "false"),
            "rewrite.location=" + ("true" if cfg_dict.get("rewrite_location", True) else "false"),
            "rewrite.local.cookie.domain=" + ("true" if cfg_dict.get("rewrite_local_cookie_domain", True) else "false"),
            "add.forwarded.headers=" + ("true" if cfg_dict.get("add_forwarded_headers", True) else "false"),
            "allow.upstream.hostname=" + ("true" if cfg_dict.get("allow_upstream_hostname", False) else "false"),
            "max.proxy.hops=" + str(int(cfg_dict.get("max_proxy_hops", 2))),
            "upstream.client=" + client_mode,
            "log.file=" + str(cfg_dict.get("log_file", "")),
        ]
        if "routes" in cfg_dict:
            route_ids = []
            for idx, r in enumerate(cfg_dict["routes"]):
                rid = "r" + str(idx)
                route_ids.append(rid)
                lines.append("route.{0}.host={1}".format(rid, r["host"]))
                lines.append("route.{0}.upstream.base={1}".format(rid, r["upstream_base"]))
                lines.append("route.{0}.upstream.host={1}".format(rid, r.get("upstream_host_header", r["host"])))
                rule_ids = []
                for j, rule in enumerate(r.get("local_rules", [])):
                    lrid = "l" + str(j)
                    rule_ids.append(lrid)
                    lines.append("route.{0}.rule.{1}.prefix={2}".format(rid, lrid, rule["prefix"]))
                    lines.append("route.{0}.rule.{1}.local.base={2}".format(rid, lrid, rule["local_base"]))
                    lines.append("route.{0}.rule.{1}.strip.prefix={2}".format(
                        rid, lrid, "true" if rule.get("strip_prefix", True) else "false"
                    ))
                    lines.append("route.{0}.rule.{1}.host.mode={2}".format(
                        rid, lrid, rule.get("local_host_header_mode", "target")
                    ))
                lines.append("route.{0}.rules={1}".format(rid, ",".join(rule_ids)))
            lines.append("routes=" + ",".join(route_ids))
        else:
            lines.append("prefix=" + str(cfg_dict.get("prefix", "/_web_argm/")))
            lines.append("local.base=" + str(cfg_dict["local_base"]))
            lines.append("local.strip.prefix=" + ("true" if cfg_dict.get("strip_prefix", True) else "false"))
            lines.append("local.host.mode=" + str(cfg_dict.get("local_host_header_mode", "target")))
            lines.append("upstream.base=" + str(cfg_dict["upstream_base"]))
            lines.append("upstream.host=" + str(cfg_dict["upstream_host_header"]))

        path = os.path.join(cfg_dir, name + ".properties")
        with open(path, "w", encoding="utf-8") as f:
            f.write("\n".join(lines) + "\n")
        return path

    @classmethod
    def start_proxy(cls, mode, config_path):
        if mode == "python":
            cmd = ["python3", PYTHON_PROXY_PATH, "--config", config_path]
        else:
            cls.ensure_java_compiled()
            cmd = [
                "java",
                "-Dsun.net.http.allowRestrictedHeaders=true",
                "-cp",
                cls.java_build_dir,
                "com.debugproxy.Main",
                "--config",
                config_path,
            ]
        return subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)


class ProxyParityTestSuite(unittest.TestCase):

    @classmethod
    def setUpClass(cls):
        cls.mode = os.environ.get("PROXY_TARGET_MODE", "python")
        cls.tmp_dir = tempfile.mkdtemp(prefix="proxy-suite-{0}-".format(cls.mode))
        cls.log_path = os.path.join(cls.tmp_dir, "main_proxy.log")

        cls.local_srv = ThreadedMockServer("local")
        cls.upstream_srv = ThreadedMockServer("upstream")
        cls.local_port = cls.local_srv.server_address[1]
        cls.upstream_port = cls.upstream_srv.server_address[1]

        threading.Thread(target=cls.local_srv.serve_forever, daemon=True).start()
        threading.Thread(target=cls.upstream_srv.serve_forever, daemon=True).start()

        cls.proxy_port = find_free_port()
        cfg = {
            "listen_host": "127.0.0.1",
            "listen_port": cls.proxy_port,
            "prefix": "/_web_argm/",
            "local_base": "http://127.0.0.1:{0}".format(cls.local_port),
            "upstream_base": "http://127.0.0.1:{0}".format(cls.upstream_port),
            "upstream_host_header": "test.example.com",
            "local_host_header_mode": "target",
            "request_timeout_seconds": 2,
            "connect_timeout_seconds": 2,
            "max_body_bytes": 4194304,
            "worker_threads": 16,
            "max_pending_requests": 32,
            "log_file": cls.log_path,
        }
        cfg_path = ProxyProcessManager.write_config(cls.mode, cls.tmp_dir, "main", cfg)
        cls.proxy_proc = ProxyProcessManager.start_proxy(cls.mode, cfg_path)
        wait_for_port("127.0.0.1", cls.proxy_port, timeout=10.0, proc=cls.proxy_proc)

    @classmethod
    def tearDownClass(cls):
        if cls.proxy_proc is not None:
            if cls.proxy_proc.poll() is None:
                cls.proxy_proc.terminate()
            try:
                cls.proxy_proc.communicate(timeout=5)
            except subprocess.TimeoutExpired:
                cls.proxy_proc.kill()
                cls.proxy_proc.communicate(timeout=5)
        cls.local_srv.shutdown()
        cls.local_srv.server_close()
        cls.upstream_srv.shutdown()
        cls.upstream_srv.server_close()
        shutil.rmtree(cls.tmp_dir, ignore_errors=True)
        ProxyProcessManager.cleanup_java_compiled()

    def setUp(self):
        self.local_srv.clear_records()
        self.upstream_srv.clear_records()

    def _request(self, method, path, body=None, headers=None, port=None):
        target_port = port if port is not None else self.proxy_port
        conn = http.client.HTTPConnection("127.0.0.1", target_port, timeout=10)
        hdrs = {"Host": "test.example.com"}
        if headers:
            hdrs.update(headers)
        try:
            conn.request(method, path, body=body, headers=hdrs)
            resp = conn.getresponse()
            data = resp.read()
            return resp.status, list(resp.headers.items()), data
        finally:
            conn.close()

    def test_01_local_prefix_rewrite_and_strict_boundary(self):
        status, _, data = self._request("GET", "/_web_argm/api/user?id=1&tag=a%20b&multi=1&multi=2")
        self.assertEqual(status, 200)
        rec = json.loads(data.decode("utf-8"))
        self.assertEqual(rec["backend"], "local")
        self.assertEqual(rec["path"], "/api/user?id=1&tag=a%20b&multi=1&multi=2")
        self.assertEqual(rec["host"], "127.0.0.1:{0}".format(self.local_port))
        self.assertEqual(len(self.upstream_srv.records), 0)

        # Exact prefix with and without trailing slash
        for p in ("/_web_argm/", "/_web_argm"):
            self.local_srv.clear_records()
            st, _, dt = self._request("GET", p)
            self.assertEqual(st, 200)
            self.assertEqual(json.loads(dt.decode("utf-8"))["path"], "/")

        # Strict boundary: /_web_argm_test/ must NOT match /_web_argm/
        self.local_srv.clear_records()
        self.upstream_srv.clear_records()
        st, _, dt = self._request("GET", "/_web_argm_test/api/user?id=9")
        self.assertEqual(st, 200)
        rec = json.loads(dt.decode("utf-8"))
        self.assertEqual(rec["backend"], "upstream")
        self.assertEqual(rec["path"], "/_web_argm_test/api/user?id=9")
        self.assertEqual(rec["host"], "test.example.com")
        self.assertEqual(len(self.local_srv.records), 0)

    def test_02_upstream_passthrough_and_forwarded_headers(self):
        for p in ("/login", "/api/common/config", "/static/app.js"):
            self.upstream_srv.clear_records()
            st, _, dt = self._request("GET", p)
            self.assertEqual(st, 200)
            rec = json.loads(dt.decode("utf-8"))
            self.assertEqual(rec["backend"], "upstream")
            self.assertEqual(rec["path"], p)
            self.assertEqual(rec["host"], "test.example.com")
            hdr_map = {k.lower(): v for k, v in rec["headers"]}
            self.assertEqual(hdr_map.get("x-forwarded-host"), "test.example.com")
            self.assertEqual(hdr_map.get("x-forwarded-proto"), "http")
            self.assertIn("127.0.0.1", hdr_map.get("x-forwarded-for", ""))

    def test_03_methods_and_json_body_cookie_preservation(self):
        payload = json.dumps({"userId": 100, "name": "测试用户"}, ensure_ascii=False).encode("utf-8")
        headers = {
            "Content-Type": "application/json; charset=utf-8",
            "Cookie": "session=SECRET_COOKIE_VAL; theme=dark",
            "Authorization": "Bearer SECRET_AUTH_TOKEN",
            "X-Custom-Biz": "biz-value-42",
        }

        for method in ("POST", "PUT", "PATCH", "DELETE"):
            self.local_srv.clear_records()
            st, _, dt = self._request(method, "/_web_argm/api/order", body=payload, headers=headers)
            self.assertEqual(st, 200, "Failed on method " + method)
            rec = json.loads(dt.decode("utf-8"))
            self.assertEqual(rec["backend"], "local")
            self.assertEqual(rec["method"], method)
            self.assertEqual(rec["body_sha256"], hashlib.sha256(payload).hexdigest())
            hdr_map = {k.lower(): v for k, v in rec["headers"]}
            self.assertEqual(hdr_map.get("cookie"), "session=SECRET_COOKIE_VAL; theme=dark")
            self.assertEqual(hdr_map.get("authorization"), "Bearer SECRET_AUTH_TOKEN")
            self.assertEqual(hdr_map.get("x-custom-biz"), "biz-value-42")

        # DELETE without body & POST with Content-Length: 0
        st, _, dt = self._request("DELETE", "/_web_argm/api/order/100")
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(dt.decode("utf-8"))["body_len"], 0)

        st, _, dt = self._request("POST", "/_web_argm/api/empty", body=b"")
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(dt.decode("utf-8"))["body_len"], 0)

        # OPTIONS CORS preflight
        st, resp_hdrs, _ = self._request(
            "OPTIONS",
            "/_web_argm/cors",
            headers={
                "Origin": "http://test.example.com",
                "Access-Control-Request-Method": "PATCH",
            },
        )
        self.assertEqual(st, 200)
        resp_map = {k.lower(): v for k, v in resp_hdrs}
        self.assertEqual(resp_map.get("access-control-allow-origin"), "http://test.example.com")

        # HEAD returns headers with 0 body bytes
        st, resp_hdrs, data = self._request("HEAD", "/_web_argm/api/user")
        self.assertEqual(st, 200)
        self.assertEqual(data, b"")
        resp_map = {k.lower(): v for k, v in resp_hdrs}
        self.assertTrue(int(resp_map.get("content-length", "0")) > 0)

        # 204 No Content & 200 empty body
        st, _, data = self._request("GET", "/_web_argm/no-content")
        self.assertEqual(st, 204)
        self.assertEqual(data, b"")

        st, resp_hdrs, data = self._request("GET", "/_web_argm/empty-body")
        self.assertEqual(st, 200)
        self.assertEqual(data, b"")

    def test_04_multi_set_cookie_redirects_and_hop_by_hop(self):
        # Local multi Set-Cookie + Domain=127.0.0.1 stripping + Connection-nominated hop stripping
        st, resp_hdrs, _ = self._request(
            "GET",
            "/_web_argm/multi-cookie",
            headers={
                "Connection": "close, X-Req-Hop",
                "X-Req-Hop": "secret-hop",
                "Proxy-Authorization": "Basic abc",
            },
        )
        self.assertEqual(st, 200)
        set_cookies = [v for k, v in resp_hdrs if k.lower() == "set-cookie"]
        self.assertEqual(len(set_cookies), 3)
        self.assertIn("sid=abc123", set_cookies[0])
        self.assertIn("HttpOnly", set_cookies[0])
        self.assertIn("pref=dark", set_cookies[1])
        self.assertNotIn("127.0.0.1", set_cookies[1])
        self.assertIn("SameSite=Lax", set_cookies[1])
        # Verify hop-by-hop stripped on response and request
        resp_keys = {k.lower() for k, _ in resp_hdrs}
        self.assertNotIn("x-custom-hop", resp_keys)
        req_keys = {k.lower() for k, _ in self.local_srv.records[0]["headers"]}
        self.assertNotIn("x-req-hop", req_keys)
        self.assertNotIn("proxy-authorization", req_keys)

        # Upstream Set-Cookie must preserve Domain untouched
        st, up_hdrs, _ = self._request("GET", "/multi-cookie")
        self.assertEqual(st, 200)
        up_cookies = [v for k, v in up_hdrs if k.lower() == "set-cookie"]
        self.assertEqual(len(up_cookies), 3)
        self.assertIn("Domain=test.example.com", up_cookies[2])

        # Redirects 301, 302, 307, 308 (not followed; internal origin rewritten, relative/external untouched)
        for code in (301, 302, 307, 308):
            st, hdrs, _ = self._request(
                "GET",
                "/redirect/{0}".format(code),
                headers={"X-Return-Location": "http://127.0.0.1:{0}/login?next=1".format(self.upstream_port)},
            )
            self.assertEqual(st, code)
            loc = dict((k.lower(), v) for k, v in hdrs).get("location")
            self.assertEqual(loc, "http://test.example.com/login?next=1")

        st, hdrs, _ = self._request(
            "GET",
            "/_web_argm/redirect/302",
            headers={"X-Return-Location": "http://127.0.0.1:{0}/cb".format(self.local_port)},
        )
        self.assertEqual(st, 302)
        self.assertEqual(dict((k.lower(), v) for k, v in hdrs).get("location"), "http://test.example.com/cb")

        st, hdrs, _ = self._request("GET", "/redirect/302", headers={"X-Return-Location": "/login"})
        self.assertEqual(dict((k.lower(), v) for k, v in hdrs).get("location"), "/login")

        st, hdrs, _ = self._request(
            "GET", "/redirect/302", headers={"X-Return-Location": "https://sso.other.com/auth"}
        )
        self.assertEqual(dict((k.lower(), v) for k, v in hdrs).get("location"), "https://sso.other.com/auth")

    def test_05_chunked_streaming_and_large_payloads(self):
        # Raw chunked request body
        raw_req = (
            b"POST /_web_argm/api/chunked HTTP/1.1\r\n"
            b"Host: test.example.com\r\n"
            b"Transfer-Encoding: chunked\r\n"
            b"Content-Type: text/plain\r\n"
            b"Connection: close\r\n\r\n"
            b"5\r\nhello\r\n"
            b"6\r\n world\r\n"
            b"0\r\n\r\n"
        )
        raw_resp = send_raw_http("127.0.0.1", self.proxy_port, raw_req)
        st, _, body = parse_raw_http_response(raw_resp)
        self.assertEqual(st, 200)
        rec = json.loads(body.decode("utf-8"))
        self.assertEqual(rec["body_utf8"], "hello world")

        # Chunked response streaming
        st, _, data = self._request("GET", "/chunked-resp")
        self.assertEqual(st, 200)
        self.assertEqual(data, b"hello-chunked-stream!")

        # 2 MiB binary upload & 2 MiB download SHA-256 verification
        big_upload = os.urandom(2 * 1024 * 1024)
        st, _, data = self._request(
            "POST",
            "/_web_argm/api/upload",
            body=big_upload,
            headers={"Content-Type": "application/octet-stream"},
        )
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(data.decode("utf-8"))["body_sha256"], hashlib.sha256(big_upload).hexdigest())

        st, hdrs, dl_bytes = self._request("GET", "/large-download")
        self.assertEqual(st, 200)
        expected_sha = dict((k.lower(), v) for k, v in hdrs)["x-expected-sha256"]
        self.assertEqual(hashlib.sha256(dl_bytes).hexdigest(), expected_sha)

    def test_06_errors_concurrency_and_security_controls(self):
        # CONNECT origin-form -> 405 across all targets
        raw_connect_origin = b"CONNECT /test HTTP/1.1\r\nHost: test.example.com\r\nConnection: close\r\n\r\n"
        st, _, _ = parse_raw_http_response(send_raw_http("127.0.0.1", self.proxy_port, raw_connect_origin))
        self.assertEqual(st, 405)

        # CONNECT authority-form: Python returns 405; Java HttpServer rejects opaque URI at connection layer (b"")
        raw_connect_auth = b"CONNECT test.example.com:443 HTTP/1.1\r\nHost: test.example.com:443\r\n\r\n"
        raw_resp_auth = send_raw_http("127.0.0.1", self.proxy_port, raw_connect_auth)
        if self.mode == "python":
            st_auth, _, _ = parse_raw_http_response(raw_resp_auth)
            self.assertEqual(st_auth, 405)
        else:
            if raw_resp_auth:
                st_auth, _, _ = parse_raw_http_response(raw_resp_auth)
                self.assertIn(st_auth, (400, 405))
            else:
                self.assertEqual(raw_resp_auth, b"")

        # WebSocket Upgrade -> 501
        st, _, _ = self._request(
            "GET",
            "/ws",
            headers={"Connection": "Upgrade", "Upgrade": "websocket"},
        )
        self.assertEqual(st, 501)

        # Path traversal -> 400
        for bad_path in ("/_web_argm/../login", "/_web_argm/%2e%2e/login"):
            raw = "GET {0} HTTP/1.1\r\nHost: test.example.com\r\nConnection: close\r\n\r\n".format(bad_path).encode("ascii")
            st, _, _ = parse_raw_http_response(send_raw_http("127.0.0.1", self.proxy_port, raw))
            self.assertEqual(st, 400)

        # Conflicting Content-Length + Transfer-Encoding -> 400
        raw_smuggle = (
            b"POST /_web_argm/api/test HTTP/1.1\r\n"
            b"Host: test.example.com\r\n"
            b"Content-Length: 5\r\n"
            b"Transfer-Encoding: chunked\r\n"
            b"Connection: close\r\n\r\n"
            b"0\r\n\r\n"
        )
        st, _, _ = parse_raw_http_response(send_raw_http("127.0.0.1", self.proxy_port, raw_smuggle))
        self.assertEqual(st, 400)

        # Loop detection header -> 508
        st, _, _ = self._request(
            "GET",
            "/login",
            headers={"X-Debug-Proxy-Loop": "node-a, node-b"},
        )
        self.assertEqual(st, 508)

        # Absolute-form URI SSRF / mismatched host protection
        raw_ssrf = b"GET http://evil.example.com/secret HTTP/1.1\r\nHost: test.example.com\r\nConnection: close\r\n\r\n"
        st, _, _ = parse_raw_http_response(send_raw_http("127.0.0.1", self.proxy_port, raw_ssrf))
        self.assertEqual(st, 400)

        raw_abs = b"GET http://test.example.com/_web_argm/api/abs HTTP/1.1\r\nHost: test.example.com\r\nConnection: close\r\n\r\n"
        st, _, body = parse_raw_http_response(send_raw_http("127.0.0.1", self.proxy_port, raw_abs))
        self.assertEqual(st, 200)
        self.assertEqual(json.loads(body.decode("utf-8"))["path"], "/api/abs")

        # Slow upstream timeout -> 504 (timeout is 2s, sleep 3s)
        st, _, _ = self._request("GET", "/slow", headers={"X-Slow-Seconds": "3.0"})
        self.assertEqual(st, 504)

        # Concurrent non-blocking execution: 8 slow (0.5s) + 8 fast must finish in < 1.5s
        t0 = time.monotonic()
        with concurrent.futures.ThreadPoolExecutor(max_workers=16) as pool:
            futs = []
            for i in range(8):
                futs.append(pool.submit(self._request, "GET", "/_web_argm/slow", None, {"X-Slow-Seconds": "0.5"}))
                futs.append(pool.submit(self._request, "GET", "/fast/{0}".format(i)))
            results = [f.result() for f in futs]
        elapsed = time.monotonic() - t0
        self.assertLess(elapsed, 1.5)
        for st_code, _, _ in results:
            self.assertEqual(st_code, 200)

        # Log security check: send sensitive query params and ensure NO secrets are logged
        st, _, _ = self._request(
            "GET",
            "/_web_argm/api/auth?token=SECRET_QUERY_TOKEN&password=SECRET_PASS&id=42",
            headers={"Cookie": "sid=SECRET_COOKIE_2", "Authorization": "Bearer SECRET_BEARER_2"},
        )
        self.assertEqual(st, 200)
        time.sleep(0.1)
        with open(self.log_path, "r", encoding="utf-8") as lf:
            log_text = lf.read()
        for secret in ("SECRET_COOKIE_VAL", "SECRET_AUTH_TOKEN", "SECRET_QUERY_TOKEN", "SECRET_PASS", "SECRET_COOKIE_2", "SECRET_BEARER_2"):
            self.assertNotIn(secret, log_text)
        self.assertIn("token=***", log_text)
        self.assertIn("password=***", log_text)

    def test_07_down_backend_max_body_and_multi_route_and_startup_validation(self):
        # Separate small-limit / closed-local / multi-route instance
        sub_dir = tempfile.mkdtemp(prefix="proxy-sub-", dir=self.tmp_dir)
        dead_port = find_free_port()
        proxy_port2 = find_free_port()
        cfg2 = {
            "listen_host": "127.0.0.1",
            "listen_port": proxy_port2,
            "request_timeout_seconds": 3,
            "connect_timeout_seconds": 2,
            "max_body_bytes": 512,
            "strict_host_check": True,
            "routes": [
                {
                    "host": "test.example.com",
                    "upstream_base": "http://127.0.0.1:{0}".format(self.upstream_port),
                    "upstream_host_header": "test.example.com",
                    "local_rules": [
                        {
                            "prefix": "/_web_argm/v2/",
                            "local_base": "http://127.0.0.1:{0}".format(self.local_port),
                            "strip_prefix": True,
                            "local_host_header_mode": "preserve",
                        },
                        {
                            "prefix": "/_web_argm/",
                            "local_base": "http://127.0.0.1:{0}".format(dead_port),
                            "strip_prefix": True,
                            "local_host_header_mode": "target",
                        },
                    ],
                },
                {
                    "host": "admin.example.com",
                    "upstream_base": "http://127.0.0.1:{0}".format(self.upstream_port),
                    "upstream_host_header": "admin.example.com",
                    "local_rules": [
                        {
                            "prefix": "/_admin/",
                            "local_base": "http://127.0.0.1:{0}".format(self.local_port),
                            "strip_prefix": True,
                            "local_host_header_mode": "target",
                        }
                    ],
                },
            ],
        }
        cfg2_path = ProxyProcessManager.write_config(self.mode, sub_dir, "multi", cfg2)
        proc2 = ProxyProcessManager.start_proxy(self.mode, cfg2_path)
        try:
            wait_for_port("127.0.0.1", proxy_port2, timeout=10.0, proc=proc2)

            # Longest prefix match: /_web_argm/v2/ping -> live local_port with preserve Host
            st, _, dt = self._request("GET", "/_web_argm/v2/ping", port=proxy_port2)
            self.assertEqual(st, 200)
            rec = json.loads(dt.decode("utf-8"))
            self.assertEqual(rec["path"], "/ping")
            self.assertEqual(rec["host"], "test.example.com")

            # Dead local backend -> 502 Bad Gateway, proxy survives
            st, _, _ = self._request("GET", "/_web_argm/dead", port=proxy_port2)
            self.assertEqual(st, 502)

            # Second domain route
            st, _, dt = self._request(
                "GET", "/_admin/users", headers={"Host": "admin.example.com"}, port=proxy_port2
            )
            self.assertEqual(st, 200)
            self.assertEqual(json.loads(dt.decode("utf-8"))["path"], "/users")

            # Unknown Host with strict_host_check=true -> 421 Misdirected Request
            st, _, _ = self._request(
                "GET", "/login", headers={"Host": "unknown.example.com"}, port=proxy_port2
            )
            self.assertEqual(st, 421)

            # Max body exceeded (fixed Content-Length) -> 413
            st, _, _ = self._request(
                "POST", "/_web_argm/v2/big", body=b"x" * 1024, port=proxy_port2
            )
            self.assertEqual(st, 413)

            # Max body exceeded (chunked) -> 413, and local backend did NOT record it
            self.local_srv.clear_records()
            chunk_over = (
                b"POST /_web_argm/v2/bigchunk HTTP/1.1\r\n"
                b"Host: test.example.com\r\n"
                b"Transfer-Encoding: chunked\r\n"
                b"Connection: close\r\n\r\n"
                b"400\r\n" + (b"a" * 1024) + b"\r\n0\r\n\r\n"
            )
            st, _, _ = parse_raw_http_response(send_raw_http("127.0.0.1", proxy_port2, chunk_over))
            self.assertEqual(st, 413)
            self.assertEqual(len(self.local_srv.records), 0)
        finally:
            if proc2.poll() is None:
                proc2.terminate()
            try:
                proc2.communicate(timeout=5)
            except subprocess.TimeoutExpired:
                proc2.kill()
                proc2.communicate(timeout=5)

        # Startup validation tests: hostname in upstream_base & self-loop must fail non-zero
        bad_hostname_cfg = ProxyProcessManager.write_config(
            self.mode,
            sub_dir,
            "bad_hostname",
            {
                "listen_host": "127.0.0.1",
                "listen_port": find_free_port(),
                "prefix": "/_web_argm/",
                "local_base": "http://127.0.0.1:{0}".format(self.local_port),
                "upstream_base": "http://test.example.com:80",
                "upstream_host_header": "test.example.com",
            },
        )
        p_bad1 = ProxyProcessManager.start_proxy(self.mode, bad_hostname_cfg)
        p_bad1.communicate(timeout=5)
        self.assertNotEqual(p_bad1.returncode, 0)

        loop_port = find_free_port()
        bad_loop_cfg = ProxyProcessManager.write_config(
            self.mode,
            sub_dir,
            "bad_loop",
            {
                "listen_host": "127.0.0.1",
                "listen_port": loop_port,
                "prefix": "/_web_argm/",
                "local_base": "http://localhost:{0}".format(loop_port),
                "upstream_base": "http://127.0.0.1:{0}".format(self.upstream_port),
                "upstream_host_header": "test.example.com",
            },
        )
        p_bad2 = ProxyProcessManager.start_proxy(self.mode, bad_loop_cfg)
        p_bad2.communicate(timeout=5)
        self.assertNotEqual(p_bad2.returncode, 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
