#!/usr/bin/env python3
"""
Linux Local HTTP Transparent Reverse Proxy (Python 3 Standard Library Only).

Routes requests by URL path prefix:
- Requests matching a configured local prefix have that prefix stripped (configurable)
  and are forwarded to the local service (e.g. http://127.0.0.1:8080).
- All other requests are forwarded transparently to the configured real upstream IP
  with the original test Host header preserved, avoiding /etc/hosts proxy loops.

Compatible with Python 3.6+ using only the Python standard library.
"""

import argparse
import concurrent.futures
import datetime
import http.client
import http.server
import ipaddress
import json
import os
import re
import signal
import socket
import sys
import threading
import time
import urllib.parse
import uuid

HOP_BY_HOP_HEADERS = frozenset([
    "connection",
    "keep-alive",
    "proxy-authenticate",
    "proxy-authorization",
    "te",
    "trailers",
    "transfer-encoding",
    "upgrade",
    "proxy-connection",
])

REQUEST_ONLY_STRIP_HEADERS = frozenset([
    "host",
    "content-length",
    "expect",
])

RESPONSE_ONLY_STRIP_HEADERS = frozenset([
    "content-length",
])

REDIRECT_STATUS_CODES = frozenset([301, 302, 303, 307, 308])
BODYLESS_STATUS_CODES = frozenset([204, 304])
SUPPORTED_METHODS = frozenset(["GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD"])

SENSITIVE_QUERY_KEYS = frozenset([
    "token",
    "access_token",
    "refresh_token",
    "auth",
    "authorization",
    "password",
    "passwd",
    "pwd",
    "secret",
    "session",
    "sessionid",
    "jsessionid",
    "ticket",
    "key",
    "api_key",
    "apikey",
    "jwt",
    "sid",
])

DIGITS_RE = re.compile(r"^[0-9]+$")
LOOP_HEADER = "X-Debug-Proxy-Loop"
STREAM_CHUNK_SIZE = 65536


class ConfigError(ValueError):
    """Raised when configuration loading or validation fails."""


class ProxyHttpError(Exception):
    """Structured HTTP error returned directly to the client."""

    def __init__(self, status_code, reason, message):
        super(ProxyHttpError, self).__init__(message)
        self.status_code = status_code
        self.reason = reason
        self.message = message


class PayloadTooLargeError(ProxyHttpError):
    """Raised when request payload exceeds max_body_bytes."""

    def __init__(self, max_bytes):
        super(PayloadTooLargeError, self).__init__(
            413,
            "Payload Too Large",
            "Request body exceeds max_body_bytes ({0} bytes)".format(max_bytes),
        )


class ResponseTooLargeError(ProxyHttpError):
    """Raised when upstream response payload exceeds max_response_body_bytes."""

    def __init__(self, max_bytes):
        super(ResponseTooLargeError, self).__init__(
            502,
            "Bad Gateway",
            "Upstream response body exceeds max_response_body_bytes ({0} bytes)".format(max_bytes),
        )


class ParsedBaseUrl(object):
    """Validated HTTP base URL target."""

    def __init__(self, raw_url):
        self.raw_url = raw_url
        parsed = urllib.parse.urlsplit(raw_url.strip())
        if parsed.scheme.lower() != "http":
            raise ConfigError("Only 'http://' base URLs are supported, got: {0}".format(raw_url))
        if not parsed.hostname:
            raise ConfigError("Base URL is missing host: {0}".format(raw_url))
        if parsed.username is not None or parsed.password is not None:
            raise ConfigError("Base URL must not contain credentials: {0}".format(raw_url))
        if parsed.query or parsed.fragment:
            raise ConfigError("Base URL must not contain query or fragment: {0}".format(raw_url))
        try:
            port = parsed.port if parsed.port is not None else 80
        except ValueError as exc:
            raise ConfigError("Invalid port in base URL '{0}': {1}".format(raw_url, exc))
        if port < 1 or port > 65535:
            raise ConfigError("Port out of range in base URL: {0}".format(raw_url))

        self.host = parsed.hostname
        self.port = port
        self.base_path = parsed.path.rstrip("/")
        host_fmt = "[{0}]".format(self.host) if ":" in self.host else self.host
        self.netloc = "{0}:{1}".format(host_fmt, self.port)
        self.default_host_header = host_fmt if self.port == 80 else self.netloc
        self.origin = "http://{0}".format(self.default_host_header)


class LocalRule(object):
    """Prefix-matching rule forwarding requests to a local service."""

    def __init__(self, prefix, local_base, strip_prefix=True, local_host_header_mode="target"):
        if not isinstance(prefix, str) or not prefix.strip():
            raise ConfigError("Local rule prefix must be a non-empty string")
        clean = prefix.strip()
        if not clean.startswith("/"):
            clean = "/" + clean
        self.raw_prefix = clean
        normalized = clean.rstrip("/")
        self.match_prefix = normalized if normalized else "/"
        self.local_base = ParsedBaseUrl(local_base)
        self.strip_prefix = bool(strip_prefix)
        if not isinstance(local_host_header_mode, str) or not local_host_header_mode.strip():
            raise ConfigError("local_host_header_mode must be a non-empty string")
        self.local_host_header_mode = local_host_header_mode.strip()


class RouteConfig(object):
    """Per-domain routing entry containing upstream target and ordered local rules."""

    def __init__(self, host, upstream_base, upstream_host_header, local_rules):
        if not isinstance(host, str) or not host.strip():
            raise ConfigError("Route host must be a non-empty string")
        self.host = host.strip().lower()
        self.upstream_base = ParsedBaseUrl(upstream_base)
        uh = upstream_host_header.strip() if isinstance(upstream_host_header, str) else ""
        self.upstream_host_header = uh if uh else host.strip()
        # Sort longest prefix first for deterministic longest-prefix matching
        seen_prefixes = set()
        for rule in local_rules:
            if rule.match_prefix in seen_prefixes:
                raise ConfigError(
                    "Duplicate normalized prefix '{0}' in route '{1}'".format(rule.match_prefix, self.host)
                )
            seen_prefixes.add(rule.match_prefix)
        self.local_rules = sorted(local_rules, key=lambda r: len(r.match_prefix), reverse=True)


class ProxyConfig(object):
    """Complete validated proxy configuration."""

    def __init__(
        self,
        listen_host,
        listen_port,
        routes,
        request_timeout_seconds,
        connect_timeout_seconds,
        max_body_bytes,
        max_response_body_bytes,
        worker_threads,
        max_pending_requests,
        strict_host_check,
        rewrite_location,
        rewrite_local_cookie_domain,
        add_forwarded_headers,
        allow_upstream_hostname,
        max_proxy_hops,
        log_file,
    ):
        self.listen_host = listen_host
        self.listen_port = listen_port
        self.routes = routes
        self.request_timeout_seconds = request_timeout_seconds
        self.connect_timeout_seconds = connect_timeout_seconds
        self.max_body_bytes = max_body_bytes
        self.max_response_body_bytes = max_response_body_bytes
        self.worker_threads = worker_threads
        self.max_pending_requests = max_pending_requests
        self.strict_host_check = strict_host_check
        self.rewrite_location = rewrite_location
        self.rewrite_local_cookie_domain = rewrite_local_cookie_domain
        self.add_forwarded_headers = add_forwarded_headers
        self.allow_upstream_hostname = allow_upstream_hostname
        self.max_proxy_hops = max_proxy_hops
        self.log_file = log_file


def is_ip_literal(host):
    """Return True if host is an IPv4 or IPv6 literal (with or without brackets)."""
    h = host.strip()
    if h.startswith("[") and h.endswith("]"):
        h = h[1:-1]
    try:
        ipaddress.ip_address(h)
        return True
    except ValueError:
        return False


def normalize_ip_or_host(host):
    """Normalize IP literals or lowercase hostname."""
    h = host.strip().lower()
    if h.startswith("[") and h.endswith("]"):
        h = h[1:-1]
    try:
        return str(ipaddress.ip_address(h))
    except ValueError:
        return h


def is_loopback_host(host):
    """Return True if host refers to loopback (localhost, 127.0.0.0/8, ::1)."""
    h = normalize_ip_or_host(host)
    if h == "localhost":
        return True
    try:
        return ipaddress.ip_address(h).is_loopback
    except ValueError:
        return False


def is_wildcard_host(host):
    """Return True if host is a wildcard bind address."""
    h = normalize_ip_or_host(host)
    return h in ("0.0.0.0", "::")


def check_not_self_target(listen_host, listen_port, target_base, label):
    """Prevent static configuration self-looping back onto the proxy itself."""
    if target_base.port != listen_port:
        return
    lh = normalize_ip_or_host(listen_host)
    th = normalize_ip_or_host(target_base.host)
    if lh == th:
        raise ConfigError(
            "Self-loop detected: {0} ({1}) points to the proxy's own listen address {2}:{3}".format(
                label, target_base.raw_url, listen_host, listen_port
            )
        )
    if (is_loopback_host(lh) or is_wildcard_host(lh)) and (is_loopback_host(th) or is_wildcard_host(th)):
        raise ConfigError(
            "Self-loop detected: {0} ({1}) targets loopback on the same port as proxy {2}:{3}".format(
                label, target_base.raw_url, listen_host, listen_port
            )
        )


def load_config(config_path):
    """Load and validate JSON configuration from disk."""
    if not os.path.isfile(config_path):
        raise ConfigError("Config file does not exist: {0}".format(config_path))
    with open(config_path, "r", encoding="utf-8") as fh:
        try:
            raw = json.load(fh)
        except ValueError as exc:
            raise ConfigError("Invalid JSON in config file '{0}': {1}".format(config_path, exc))

    if not isinstance(raw, dict):
        raise ConfigError("Top-level config JSON must be an object")

    listen_host = str(raw.get("listen_host", "127.0.0.1")).strip()
    if not listen_host:
        raise ConfigError("listen_host must not be empty")

    listen_port = int(raw.get("listen_port", 80))
    if listen_port < 1 or listen_port > 65535:
        raise ConfigError("listen_port must be between 1 and 65535")

    request_timeout_seconds = float(raw.get("request_timeout_seconds", 30))
    connect_timeout_seconds = float(raw.get("connect_timeout_seconds", 10))
    if request_timeout_seconds <= 0 or connect_timeout_seconds <= 0:
        raise ConfigError("Timeouts must be > 0")

    max_body_bytes = int(raw.get("max_body_bytes", 10485760))
    max_response_body_bytes = int(raw.get("max_response_body_bytes", 0))
    if max_body_bytes < 0 or max_response_body_bytes < 0:
        raise ConfigError("max_body_bytes and max_response_body_bytes must be >= 0")

    worker_threads = int(raw.get("worker_threads", 32))
    max_pending_requests = int(raw.get("max_pending_requests", 128))
    if worker_threads < 1 or max_pending_requests < 0:
        raise ConfigError("worker_threads must be >= 1 and max_pending_requests >= 0")

    max_proxy_hops = int(raw.get("max_proxy_hops", 2))
    if max_proxy_hops < 1:
        raise ConfigError("max_proxy_hops must be >= 1")

    rewrite_location = bool(raw.get("rewrite_location", True))
    rewrite_local_cookie_domain = bool(raw.get("rewrite_local_cookie_domain", True))
    add_forwarded_headers = bool(raw.get("add_forwarded_headers", True))
    allow_upstream_hostname = bool(raw.get("allow_upstream_hostname", False))
    log_file = str(raw.get("log_file", "")).strip()

    has_routes_array = "routes" in raw and raw["routes"] is not None
    if has_routes_array:
        strict_default = True
        raw_routes = raw["routes"]
        if not isinstance(raw_routes, list) or not raw_routes:
            raise ConfigError("'routes' must be a non-empty list")
        routes = []
        seen_hosts = set()
        for entry in raw_routes:
            if not isinstance(entry, dict):
                raise ConfigError("Each entry in 'routes' must be an object")
            host = entry.get("host", "")
            upstream_base = entry.get("upstream_base", "")
            upstream_host_header = entry.get("upstream_host_header", host)
            raw_rules = entry.get("local_rules", [])
            if not isinstance(raw_rules, list):
                raise ConfigError("'local_rules' must be a list")
            rules = []
            for r in raw_rules:
                if not isinstance(r, dict):
                    raise ConfigError("Each entry in 'local_rules' must be an object")
                rules.append(
                    LocalRule(
                        prefix=r.get("prefix", ""),
                        local_base=r.get("local_base", ""),
                        strip_prefix=r.get("strip_prefix", True),
                        local_host_header_mode=r.get("local_host_header_mode", "target"),
                    )
                )
            route = RouteConfig(
                host=host,
                upstream_base=upstream_base,
                upstream_host_header=upstream_host_header,
                local_rules=rules,
            )
            if route.host in seen_hosts:
                raise ConfigError("Duplicate route host: {0}".format(route.host))
            seen_hosts.add(route.host)
            routes.append(route)
    else:
        strict_default = False
        prefix = raw.get("prefix", "/_web_argm/")
        local_base = raw.get("local_base", "")
        upstream_base = raw.get("upstream_base", "")
        upstream_host_header = raw.get("upstream_host_header", "")
        if not upstream_host_header:
            raise ConfigError("upstream_host_header is required in single-route config")
        strip_prefix = raw.get("strip_prefix", True)
        local_host_header_mode = raw.get("local_host_header_mode", "target")
        rule = LocalRule(
            prefix=prefix,
            local_base=local_base,
            strip_prefix=strip_prefix,
            local_host_header_mode=local_host_header_mode,
        )
        routes = [
            RouteConfig(
                host=upstream_host_header,
                upstream_base=upstream_base,
                upstream_host_header=upstream_host_header,
                local_rules=[rule],
            )
        ]

    strict_host_check = bool(raw.get("strict_host_check", strict_default))

    config = ProxyConfig(
        listen_host=listen_host,
        listen_port=listen_port,
        routes=routes,
        request_timeout_seconds=request_timeout_seconds,
        connect_timeout_seconds=connect_timeout_seconds,
        max_body_bytes=max_body_bytes,
        max_response_body_bytes=max_response_body_bytes,
        worker_threads=worker_threads,
        max_pending_requests=max_pending_requests,
        strict_host_check=strict_host_check,
        rewrite_location=rewrite_location,
        rewrite_local_cookie_domain=rewrite_local_cookie_domain,
        add_forwarded_headers=add_forwarded_headers,
        allow_upstream_hostname=allow_upstream_hostname,
        max_proxy_hops=max_proxy_hops,
        log_file=log_file,
    )
    validate_config(config)
    return config


def validate_config(config):
    """Validate security invariants and loop-prevention rules."""
    for route in config.routes:
        if not config.allow_upstream_hostname and not is_ip_literal(route.upstream_base.host):
            raise ConfigError(
                "upstream_base '{0}' uses a hostname instead of an IP literal. "
                "To prevent /etc/hosts DNS proxy loops, configure the real upstream IP literal "
                "(or set allow_upstream_hostname=true explicitly if you use an unmapped internal domain).".format(
                    route.upstream_base.raw_url
                )
            )
        check_not_self_target(
            config.listen_host,
            config.listen_port,
            route.upstream_base,
            "upstream_base (route {0})".format(route.host),
        )
        for rule in route.local_rules:
            check_not_self_target(
                config.listen_host,
                config.listen_port,
                rule.local_base,
                "local_base (prefix {0})".format(rule.raw_prefix),
            )


def sanitize_log_value(val):
    """Strip CR/LF/control chars to prevent log injection."""
    if val is None:
        return ""
    return str(val).replace("\r", " ").replace("\n", " ")


def sanitize_path_for_log(raw_target):
    """Redact sensitive query parameters from logged request/target paths."""
    if not raw_target:
        return "/"
    if "?" not in raw_target:
        return sanitize_log_value(raw_target)
    path_part, query_part = raw_target.split("?", 1)
    redacted_pairs = []
    for pair in query_part.split("&"):
        if "=" in pair:
            k, v = pair.split("=", 1)
            decoded_k = urllib.parse.unquote_plus(k).strip().lower()
            if decoded_k in SENSITIVE_QUERY_KEYS:
                redacted_pairs.append("{0}=***".format(k))
            else:
                redacted_pairs.append("{0}={1}".format(k, v))
        else:
            redacted_pairs.append(pair)
    return sanitize_log_value("{0}?{1}".format(path_part, "&".join(redacted_pairs)))


class ProxyLogger(object):
    """Thread-safe sanitized access and error logger."""

    def __init__(self, log_file=""):
        self._lock = threading.Lock()
        self._file = None
        if log_file:
            parent = os.path.dirname(os.path.abspath(log_file))
            if parent and not os.path.isdir(parent):
                os.makedirs(parent)
            self._file = open(log_file, "a", encoding="utf-8")

    def log(self, level, message):
        ts = datetime.datetime.now().strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3]
        line = "{0} [{1}] {2}".format(ts, level, sanitize_log_value(message))
        with self._lock:
            sys.stdout.write(line + "\n")
            sys.stdout.flush()
            if self._file is not None:
                self._file.write(line + "\n")
                self._file.flush()

    def info(self, message):
        self.log("INFO", message)

    def warn(self, message):
        self.log("WARN", message)

    def error(self, message):
        self.log("ERROR", message)

    def log_access(self, level, method, raw_path, route_kind, target_url, status, latency_ms, error_msg=None):
        parts = [
            "method={0}".format(sanitize_log_value(method)),
            "path={0}".format(sanitize_path_for_log(raw_path)),
            "route={0}".format(route_kind),
            "target={0}".format(sanitize_path_for_log(target_url) if target_url else "-"),
            "status={0}".format(status if status is not None else "-"),
            "latency_ms={0}".format(int(latency_ms)),
        ]
        if error_msg:
            parts.append("error={0}".format(sanitize_log_value(error_msg)))
        self.log(level, " ".join(parts))

    def close(self):
        with self._lock:
            if self._file is not None:
                try:
                    self._file.close()
                except OSError:
                    pass
                self._file = None


def split_host_without_port(host_header):
    """Extract lowercase hostname without port from Host header value."""
    h = host_header.strip().lower()
    if not h:
        return ""
    if h.startswith("["):
        end_idx = h.find("]")
        if end_idx != -1:
            return h[: end_idx + 1]
        return h
    if ":" in h:
        return h.split(":", 1)[0]
    return h


def match_route(config, incoming_host):
    """Select matching RouteConfig based on Host header."""
    if not incoming_host:
        if config.strict_host_check:
            raise ProxyHttpError(421, "Misdirected Request", "Missing Host header")
        return config.routes[0]

    normalized_full = incoming_host.strip().lower()
    for route in config.routes:
        if route.host == normalized_full:
            return route

    host_only = split_host_without_port(normalized_full)
    for route in config.routes:
        if ":" not in route.host and route.host == host_only:
            return route
        if split_host_without_port(route.host) == host_only and ":" not in route.host:
            return route

    if config.strict_host_check:
        raise ProxyHttpError(
            421,
            "Misdirected Request",
            "Unknown Host header: {0}".format(sanitize_log_value(incoming_host)),
        )
    return config.routes[0]


def parse_request_target(raw_target, host_header):
    """
    Parse origin-form or absolute-form HTTP request target.

    Returns (raw_path, raw_query_or_none, authority_host_or_none).
    Rejects https://, userinfo, mismatched Host/authority, and path traversal '..'.
    """
    lower_target = raw_target.lower()
    authority_host = None
    path_and_query = raw_target

    if lower_target.startswith("https://"):
        raise ProxyHttpError(400, "Bad Request", "HTTPS absolute-form proxy requests are not supported")
    if lower_target.startswith("http://"):
        rest = raw_target[7:]
        slash_idx = rest.find("/")
        q_idx = rest.find("?")
        split_idx = len(rest)
        if slash_idx != -1:
            split_idx = min(split_idx, slash_idx)
        if q_idx != -1:
            split_idx = min(split_idx, q_idx)
        authority = rest[:split_idx]
        tail = rest[split_idx:]
        if not authority or "@" in authority:
            raise ProxyHttpError(400, "Bad Request", "Invalid authority in absolute-form request URI")
        authority_host = authority
        if host_header:
            if authority.lower() != host_header.strip().lower() and (
                split_host_without_port(authority) != split_host_without_port(host_header)
            ):
                raise ProxyHttpError(400, "Bad Request", "Host header does not match request URI authority")
        if not tail:
            path_and_query = "/"
        elif tail.startswith("?"):
            path_and_query = "/" + tail
        else:
            path_and_query = tail
    elif raw_target == "*":
        return "*", None, None
    elif not raw_target.startswith("/"):
        raise ProxyHttpError(400, "Bad Request", "Unsupported request-target form")

    if "?" in path_and_query:
        raw_path, raw_query = path_and_query.split("?", 1)
    else:
        raw_path, raw_query = path_and_query, None

    # Reject path traversal segments (both raw and percent-decoded)
    for seg in raw_path.split("/"):
        if seg == ".." or urllib.parse.unquote(seg) == "..":
            raise ProxyHttpError(400, "Bad Request", "Path traversal segment '..' is not allowed")

    return raw_path, raw_query, authority_host


def match_local_rule(route, raw_path):
    """Strictly match longest prefix rule on path segment boundary."""
    if raw_path == "*":
        return None
    for rule in route.local_rules:
        mp = rule.match_prefix
        if mp == "/" or raw_path == mp or raw_path.startswith(mp + "/"):
            return rule
    return None


def build_target_path(raw_path, raw_query, target_base, local_rule):
    """Rewrite prefix (if local rule with strip_prefix=True) and prepend target base_path."""
    if raw_path == "*":
        return "/"
    effective_path = raw_path
    if local_rule is not None and local_rule.strip_prefix:
        mp = local_rule.match_prefix
        if mp == "/":
            effective_path = raw_path
        else:
            remainder = raw_path[len(mp):]
            effective_path = remainder if remainder else "/"
        if not effective_path.startswith("/"):
            effective_path = "/" + effective_path

    if target_base.base_path:
        if effective_path == "/":
            combined = target_base.base_path + "/"
        else:
            combined = target_base.base_path + effective_path
    else:
        combined = effective_path

    if raw_query is not None:
        return "{0}?{1}".format(combined, raw_query)
    return combined


def extract_connection_tokens(header_items):
    """Collect custom hop-by-hop header names nominated in Connection headers."""
    tokens = set()
    for name, val in header_items:
        if name.lower() == "connection":
            for part in val.split(","):
                tok = part.strip().lower()
                if tok:
                    tokens.add(tok)
    return tokens


def validate_request_framing(header_items):
    """
    Validate Transfer-Encoding and Content-Length headers.

    Returns ("chunked", None) or ("fixed", int_length) or ("none", 0).
    """
    te_values = []
    cl_values = []
    for name, val in header_items:
        low = name.lower()
        if low == "transfer-encoding":
            te_values.append(val)
        elif low == "content-length":
            cl_values.append(val)

    if te_values and cl_values:
        raise ProxyHttpError(400, "Bad Request", "Conflicting Transfer-Encoding and Content-Length headers")

    if te_values:
        codings = []
        for raw_val in te_values:
            for item in raw_val.split(","):
                tok = item.strip().lower()
                if tok:
                    codings.append(tok)
        if not codings or codings[-1] != "chunked" or codings.count("chunked") > 1:
            raise ProxyHttpError(400, "Bad Request", "Unsupported Transfer-Encoding value")
        return "chunked", None

    if cl_values:
        parsed_lengths = []
        for raw_val in cl_values:
            for item in raw_val.split(","):
                s = item.strip()
                if not s or not DIGITS_RE.match(s):
                    raise ProxyHttpError(400, "Bad Request", "Invalid Content-Length header")
                parsed_lengths.append(int(s))
        if not parsed_lengths:
            raise ProxyHttpError(400, "Bad Request", "Empty Content-Length header")
        first = parsed_lengths[0]
        for length in parsed_lengths[1:]:
            if length != first:
                raise ProxyHttpError(400, "Bad Request", "Conflicting duplicate Content-Length headers")
        return "fixed", first

    return "none", 0


def check_websocket_upgrade(header_items):
    """Explicitly reject WebSocket upgrade requests with 501 Not Implemented."""
    for name, val in header_items:
        if name.lower() == "upgrade" and "websocket" in val.lower():
            raise ProxyHttpError(
                501,
                "Not Implemented",
                "WebSocket upgrades are not supported by this HTTP debug proxy",
            )


def check_and_build_loop_header(header_items, instance_id, max_hops):
    """Detect proxy forwarding loops using X-Debug-Proxy-Loop."""
    hops = []
    for name, val in header_items:
        if name.lower() == LOOP_HEADER.lower():
            for part in val.split(","):
                tok = part.strip()
                if tok:
                    hops.append(tok)

    if instance_id in hops or len(hops) >= max_hops:
        raise ProxyHttpError(508, "Loop Detected", "Proxy forwarding loop detected via X-Debug-Proxy-Loop")

    hops.append(instance_id)
    return ", ".join(hops)


def compute_outgoing_host(route, local_rule, incoming_host):
    """Compute outgoing Host header for local vs upstream target."""
    if local_rule is None:
        return route.upstream_host_header
    mode = local_rule.local_host_header_mode
    low = mode.lower()
    if low == "target":
        return local_rule.local_base.default_host_header
    if low == "preserve":
        return incoming_host if incoming_host else local_rule.local_base.default_host_header
    return mode


def _origin_matches_base(authority, base_url):
    """Compare HTTP authority against a ParsedBaseUrl accounting for default port 80."""
    auth_low = authority.strip().lower()
    cand_with_port = base_url.netloc.lower()
    cand_default = base_url.default_host_header.lower()
    return auth_low == cand_with_port or auth_low == cand_default


def rewrite_location_value(location, public_host, route, local_rule):
    """Rewrite internal IP/local Location redirects back to the browser's public Host."""
    if not location or not public_host:
        return location
    if not location.lower().startswith("http://"):
        return location

    rest = location[7:]
    split_idx = len(rest)
    for sep in ("/", "?", "#"):
        idx = rest.find(sep)
        if idx != -1:
            split_idx = min(split_idx, idx)
    authority = rest[:split_idx]
    tail = rest[split_idx:]

    matches_internal = _origin_matches_base(authority, route.upstream_base)
    if not matches_internal and local_rule is not None:
        matches_internal = _origin_matches_base(authority, local_rule.local_base)
    if not matches_internal:
        return location

    return "http://{0}{1}".format(public_host, tail if tail else "/")


def rewrite_local_set_cookie_value(cookie_val):
    """Remove Domain=127.0.0.1 / localhost attributes from local Set-Cookie headers."""
    parts = cookie_val.split(";")
    if len(parts) <= 1:
        return cookie_val
    kept = [parts[0]]
    for attr in parts[1:]:
        stripped = attr.strip()
        if not stripped:
            continue
        if stripped.lower().startswith("domain="):
            dom = stripped[7:].strip().strip('"').lstrip(".").lower()
            if dom in ("127.0.0.1", "localhost", "::1"):
                continue
        kept.append(stripped)
    return "; ".join(kept)


def iter_chunked_request_body(rfile, max_body_bytes):
    """
    Generator yielding decoded chunks from an HTTP/1.1 Transfer-Encoding: chunked stream.

    Streams slices up to STREAM_CHUNK_SIZE without buffering the entire chunk in memory.
    Enforces max_body_bytes on decoded payload size.
    """
    total_read = 0
    while True:
        line = rfile.readline(8192)
        if not line:
            raise ProxyHttpError(400, "Bad Request", "Unexpected EOF reading chunk size")
        if not line.endswith(b"\n"):
            raise ProxyHttpError(400, "Bad Request", "Chunk size line too long")
        size_str = line.rstrip(b"\r\n").split(b";", 1)[0].strip()
        if not size_str:
            raise ProxyHttpError(400, "Bad Request", "Empty chunk size line")
        try:
            chunk_size = int(size_str, 16)
        except ValueError:
            raise ProxyHttpError(400, "Bad Request", "Invalid hex chunk size")
        if chunk_size < 0:
            raise ProxyHttpError(400, "Bad Request", "Negative chunk size")

        if chunk_size == 0:
            # Consume optional trailers until empty line
            while True:
                trailer = rfile.readline(8192)
                if not trailer or trailer in (b"\r\n", b"\n"):
                    break
            break

        remaining = chunk_size
        while remaining > 0:
            to_read = min(remaining, STREAM_CHUNK_SIZE)
            data = rfile.read(to_read)
            if not data:
                raise ProxyHttpError(400, "Bad Request", "Unexpected EOF inside chunk payload")
            total_read += len(data)
            if max_body_bytes > 0 and total_read > max_body_bytes:
                raise PayloadTooLargeError(max_body_bytes)
            remaining -= len(data)
            yield data

        crlf = rfile.readline(4)
        if crlf not in (b"\r\n", b"\n"):
            raise ProxyHttpError(400, "Bad Request", "Missing CRLF after chunk payload")


def is_client_disconnect(exc):
    """Return True for normal client socket disconnection errors."""
    return isinstance(exc, (BrokenPipeError, ConnectionResetError, ConnectionAbortedError))


class BoundedPooledHTTPServer(http.server.HTTPServer):
    """Multi-threaded HTTPServer backed by a bounded thread pool and queue."""

    allow_reuse_address = True
    request_queue_size = 128

    def __init__(self, server_address, RequestHandlerClass, config, logger, instance_id):
        self.config = config
        self.logger = logger
        self.instance_id = instance_id
        self._executor = concurrent.futures.ThreadPoolExecutor(
            max_workers=config.worker_threads,
            thread_name_prefix="proxy-worker",
        )
        capacity = config.worker_threads + config.max_pending_requests
        self._semaphore = threading.BoundedSemaphore(capacity)
        super(BoundedPooledHTTPServer, self).__init__(server_address, RequestHandlerClass)

    def process_request(self, request, client_address):
        if not self._semaphore.acquire(blocking=False):
            self._send_503_and_close(request)
            return
        try:
            self._executor.submit(self._worker_entry, request, client_address)
        except Exception:
            self._semaphore.release()
            self.shutdown_request(request)

    def _worker_entry(self, request, client_address):
        try:
            self.finish_request(request, client_address)
        except Exception as exc:
            if not is_client_disconnect(exc):
                self.logger.error("Unhandled worker exception: {0}".format(exc))
        finally:
            self.shutdown_request(request)
            self._semaphore.release()

    def _send_503_and_close(self, request):
        body = json.dumps({
            "error": "Service Unavailable",
            "code": 503,
            "message": "Proxy worker queue is full",
        }).encode("utf-8")
        headers = (
            "HTTP/1.1 503 Service Unavailable\r\n"
            "Content-Type: application/json; charset=utf-8\r\n"
            "Content-Length: {0}\r\n"
            "Connection: close\r\n\r\n"
        ).format(len(body)).encode("ascii")
        try:
            request.settimeout(2.0)
            request.sendall(headers + body)
        except OSError:
            pass
        finally:
            self.shutdown_request(request)
        self.logger.warn("Rejected request with 503 because worker queue is saturated")

    def handle_error(self, request, client_address):
        _, exc, _ = sys.exc_info()
        if is_client_disconnect(exc):
            return
        self.logger.error("Server error for {0}: {1}".format(client_address[0], exc))

    def shutdown_and_wait(self):
        self.shutdown()
        self.server_close()
        self._executor.shutdown(wait=True)


class ProxyRequestHandler(http.server.BaseHTTPRequestHandler):
    """HTTP/1.1 transparent reverse proxy request handler."""

    protocol_version = "HTTP/1.1"

    def log_message(self, format, *args):
        # Silence BaseHTTPRequestHandler default stderr logging (which would risk leaking paths/info)
        return

    def do_GET(self):
        self._handle_proxy()

    def do_POST(self):
        self._handle_proxy()

    def do_PUT(self):
        self._handle_proxy()

    def do_PATCH(self):
        self._handle_proxy()

    def do_DELETE(self):
        self._handle_proxy()

    def do_OPTIONS(self):
        self._handle_proxy()

    def do_HEAD(self):
        self._handle_proxy()

    def do_CONNECT(self):
        start = time.monotonic()
        self._send_json_error(
            405,
            "Method Not Allowed",
            "CONNECT tunneling is not supported by this HTTP debug proxy",
            head_only=False,
        )
        self.server.logger.log_access(
            "WARN",
            "CONNECT",
            self.path,
            "PROXY",
            None,
            405,
            (time.monotonic() - start) * 1000.0,
            "CONNECT method not allowed",
        )

    def _send_json_error(self, status_code, reason, message, head_only=False):
        payload = json.dumps({
            "error": reason,
            "code": status_code,
            "message": message,
        }).encode("utf-8")
        try:
            self.send_response_only(status_code, reason)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(payload)))
            self.send_header("Connection", "close")
            self.end_headers()
            if not head_only:
                self.wfile.write(payload)
            self.wfile.flush()
        except OSError:
            pass
        finally:
            self.close_connection = True

    def _handle_proxy(self):
        start_time = time.monotonic()
        config = self.server.config
        logger = self.server.logger
        method = self.command.upper()
        head_only = (method == "HEAD")

        route_kind = "PROXY"
        target_display = None

        # Ensure client connection closes cleanly after each proxied transaction
        self.close_connection = True
        try:
            self.connection.settimeout(config.request_timeout_seconds)
        except OSError:
            pass

        response_state = {"started": False, "status": None}

        try:
            if method not in SUPPORTED_METHODS:
                raise ProxyHttpError(405, "Method Not Allowed", "Unsupported HTTP method: {0}".format(method))

            header_items = list(self.headers.items())
            check_websocket_upgrade(header_items)

            incoming_host = None
            for name, val in header_items:
                if name.lower() == "host":
                    incoming_host = val.strip()
                    break

            raw_path, raw_query, authority_host = parse_request_target(self.path, incoming_host)
            effective_host = incoming_host if incoming_host else authority_host

            route = match_route(config, effective_host)
            local_rule = match_local_rule(route, raw_path)

            if local_rule is not None:
                route_kind = "LOCAL"
                target_base = local_rule.local_base
            else:
                route_kind = "UPSTREAM"
                target_base = route.upstream_base

            final_target_path = build_target_path(raw_path, raw_query, target_base, local_rule)
            target_display = "{0}{1}".format(target_base.origin, final_target_path)

            body_mode, content_length = validate_request_framing(header_items)
            if body_mode == "fixed" and config.max_body_bytes > 0 and content_length > config.max_body_bytes:
                raise PayloadTooLargeError(config.max_body_bytes)

            next_loop_header = check_and_build_loop_header(
                header_items, self.server.instance_id, config.max_proxy_hops
            )

            outgoing_host = compute_outgoing_host(route, local_rule, effective_host)
            public_host = effective_host if effective_host else route.upstream_host_header

            # Filter hop-by-hop + Connection-nominated headers
            conn_tokens = extract_connection_tokens(header_items)
            strip_set = set(HOP_BY_HOP_HEADERS) | set(REQUEST_ONLY_STRIP_HEADERS) | conn_tokens | {LOOP_HEADER.lower()}

            forwarded_headers = []
            has_xff = False
            has_xfh = False
            has_xfp = False
            for name, val in header_items:
                low = name.lower()
                if low in strip_set:
                    continue
                if low == "x-forwarded-for":
                    has_xff = True
                    if config.add_forwarded_headers:
                        forwarded_headers.append((name, "{0}, {1}".format(val, self.client_address[0])))
                    else:
                        forwarded_headers.append((name, val))
                    continue
                if low == "x-forwarded-host":
                    has_xfh = True
                elif low == "x-forwarded-proto":
                    has_xfp = True
                forwarded_headers.append((name, val))

            if config.add_forwarded_headers:
                if not has_xff:
                    forwarded_headers.append(("X-Forwarded-For", self.client_address[0]))
                if not has_xfh and public_host:
                    forwarded_headers.append(("X-Forwarded-Host", public_host))
                if not has_xfp:
                    forwarded_headers.append(("X-Forwarded-Proto", "http"))

            status_code = self._forward_to_target(
                config=config,
                method=method,
                target_base=target_base,
                final_target_path=final_target_path,
                outgoing_host=outgoing_host,
                next_loop_header=next_loop_header,
                forwarded_headers=forwarded_headers,
                body_mode=body_mode,
                content_length=content_length,
                route=route,
                local_rule=local_rule,
                public_host=public_host,
                response_state=response_state,
            )

            latency_ms = (time.monotonic() - start_time) * 1000.0
            logger.log_access("INFO", method, self.path, route_kind, target_display, status_code, latency_ms)

        except ProxyHttpError as exc:
            latency_ms = (time.monotonic() - start_time) * 1000.0
            if not response_state["started"]:
                self._send_json_error(exc.status_code, exc.reason, exc.message, head_only=head_only)
                status_out = exc.status_code
            else:
                status_out = response_state["status"]
            logger.log_access(
                "WARN", method, self.path, route_kind, target_display, status_out, latency_ms, exc.message
            )
        except (socket.timeout, TimeoutError) as exc:
            latency_ms = (time.monotonic() - start_time) * 1000.0
            msg = "Target request timed out: {0}".format(exc)
            if not response_state["started"]:
                self._send_json_error(504, "Gateway Timeout", msg, head_only=head_only)
                status_out = 504
            else:
                status_out = response_state["status"]
            logger.log_access("ERROR", method, self.path, route_kind, target_display, status_out, latency_ms, msg)
        except (http.client.HTTPException, OSError) as exc:
            latency_ms = (time.monotonic() - start_time) * 1000.0
            if is_client_disconnect(exc):
                logger.log_access(
                    "WARN", method, self.path, route_kind, target_display, None, latency_ms, "Client disconnected"
                )
                return
            msg = "Failed to communicate with target: {0}".format(exc)
            if not response_state["started"]:
                self._send_json_error(502, "Bad Gateway", msg, head_only=head_only)
                status_out = 502
            else:
                status_out = response_state["status"]
            logger.log_access("ERROR", method, self.path, route_kind, target_display, status_out, latency_ms, msg)
        except Exception as exc:
            latency_ms = (time.monotonic() - start_time) * 1000.0
            msg = "Internal proxy error: {0}".format(exc)
            if not response_state["started"]:
                self._send_json_error(500, "Internal Server Error", msg, head_only=head_only)
                status_out = 500
            else:
                status_out = response_state["status"]
            logger.log_access("ERROR", method, self.path, route_kind, target_display, status_out, latency_ms, msg)

    def _forward_to_target(
        self,
        config,
        method,
        target_base,
        final_target_path,
        outgoing_host,
        next_loop_header,
        forwarded_headers,
        body_mode,
        content_length,
        route,
        local_rule,
        public_host,
        response_state,
    ):
        conn = http.client.HTTPConnection(
            target_base.host,
            target_base.port,
            timeout=config.connect_timeout_seconds,
        )
        try:
            conn.connect()
            if conn.sock is not None:
                conn.sock.settimeout(config.request_timeout_seconds)

            conn.putrequest(method, final_target_path, skip_host=True, skip_accept_encoding=True)
            conn.putheader("Host", outgoing_host)
            conn.putheader("Connection", "close")
            conn.putheader(LOOP_HEADER, next_loop_header)

            for name, val in forwarded_headers:
                conn.putheader(name, val)

            if body_mode == "fixed":
                conn.putheader("Content-Length", str(content_length))
            elif body_mode == "chunked":
                conn.putheader("Transfer-Encoding", "chunked")

            conn.endheaders()

            if body_mode == "fixed" and content_length > 0:
                remaining = content_length
                while remaining > 0:
                    chunk = self.rfile.read(min(remaining, STREAM_CHUNK_SIZE))
                    if not chunk:
                        raise ProxyHttpError(400, "Bad Request", "Unexpected EOF reading request body")
                    conn.send(chunk)
                    remaining -= len(chunk)
            elif body_mode == "chunked":
                for piece in iter_chunked_request_body(self.rfile, config.max_body_bytes):
                    header_bytes = ("{0:x}\r\n".format(len(piece))).encode("ascii")
                    conn.send(header_bytes + piece + b"\r\n")
                conn.send(b"0\r\n\r\n")

            resp = conn.getresponse()
            resp_headers = list(resp.headers.items())
            resp_conn_tokens = extract_connection_tokens(resp_headers)
            resp_strip = HOP_BY_HOP_HEADERS.union(RESPONSE_ONLY_STRIP_HEADERS).union(resp_conn_tokens)

            is_bodyless = (
                method == "HEAD"
                or (100 <= resp.status < 200)
                or (resp.status in BODYLESS_STATUS_CODES)
            )

            # Determine upstream Content-Length if reliable fixed length
            upstream_cl = None
            if not resp.chunked:
                for h_name, h_val in resp_headers:
                    if h_name.lower() == "content-length":
                        stripped_cl = h_val.strip()
                        if DIGITS_RE.match(stripped_cl):
                            upstream_cl = int(stripped_cl)
                        break

            if (
                not is_bodyless
                and config.max_response_body_bytes > 0
                and upstream_cl is not None
                and upstream_cl > config.max_response_body_bytes
            ):
                raise ResponseTooLargeError(config.max_response_body_bytes)

            out_headers = []
            for h_name, h_val in resp_headers:
                low = h_name.lower()
                if low in resp_strip:
                    continue
                if low == "location" and config.rewrite_location and resp.status in REDIRECT_STATUS_CODES:
                    h_val = rewrite_location_value(h_val, public_host, route, local_rule)
                elif low == "set-cookie" and local_rule is not None and config.rewrite_local_cookie_domain:
                    h_val = rewrite_local_set_cookie_value(h_val)
                out_headers.append((h_name, h_val))

            response_state["status"] = resp.status
            response_state["started"] = True
            self.send_response_only(resp.status, resp.reason or "")
            for h_name, h_val in out_headers:
                self.send_header(h_name, h_val)

            if is_bodyless:
                if method == "HEAD" and upstream_cl is not None:
                    self.send_header("Content-Length", str(upstream_cl))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.flush()
                return resp.status

            if upstream_cl is not None:
                self.send_header("Content-Length", str(upstream_cl))
                self.send_header("Connection", "close")
                self.end_headers()
                if upstream_cl > 0:
                    total_resp = 0
                    while True:
                        buf = resp.read1(STREAM_CHUNK_SIZE)
                        if not buf:
                            break
                        total_resp += len(buf)
                        if config.max_response_body_bytes > 0 and total_resp > config.max_response_body_bytes:
                            raise OSError("Upstream response exceeded max_response_body_bytes during streaming")
                        try:
                            self.wfile.write(buf)
                            self.wfile.flush()
                        except OSError as write_exc:
                            if is_client_disconnect(write_exc):
                                return resp.status
                            raise
                else:
                    self.wfile.flush()
                return resp.status

            # Chunked or unknown-length streaming response
            self.send_header("Transfer-Encoding", "chunked")
            self.send_header("Connection", "close")
            self.end_headers()
            total_resp = 0
            while True:
                buf = resp.read1(STREAM_CHUNK_SIZE)
                if not buf:
                    break
                total_resp += len(buf)
                if config.max_response_body_bytes > 0 and total_resp > config.max_response_body_bytes:
                    raise OSError("Upstream response exceeded max_response_body_bytes during chunked streaming")
                frame = ("{0:x}\r\n".format(len(buf))).encode("ascii") + buf + b"\r\n"
                try:
                    self.wfile.write(frame)
                    self.wfile.flush()
                except OSError as write_exc:
                    if is_client_disconnect(write_exc):
                        return resp.status
                    raise
            try:
                self.wfile.write(b"0\r\n\r\n")
                self.wfile.flush()
            except OSError as write_exc:
                if not is_client_disconnect(write_exc):
                    raise
            return resp.status
        finally:
            try:
                conn.close()
            except Exception:
                pass


def parse_args(argv):
    parser = argparse.ArgumentParser(description="Linux Local HTTP Transparent Debug Proxy (Python 3)")
    default_cfg = os.path.join(os.path.dirname(os.path.abspath(__file__)), "config.json")
    parser.add_argument("--config", "-c", default=default_cfg, help="Path to config JSON file")
    return parser.parse_args(argv)


def main(argv=None):
    args = parse_args(argv if argv is not None else sys.argv[1:])
    try:
        config = load_config(args.config)
    except ConfigError as exc:
        sys.stderr.write("[CONFIG ERROR] {0}\n".format(exc))
        return 2

    logger = ProxyLogger(config.log_file)
    instance_id = "{0}:{1}:{2}".format(config.listen_host, config.listen_port, uuid.uuid4().hex[:8])

    if not is_loopback_host(config.listen_host):
        logger.warn(
            "listen_host is '{0}' (non-loopback). Ensure firewall rules restrict access "
            "to prevent unintended network exposure.".format(config.listen_host)
        )

    try:
        server = BoundedPooledHTTPServer(
            (config.listen_host, config.listen_port),
            ProxyRequestHandler,
            config,
            logger,
            instance_id,
        )
    except PermissionError as exc:
        logger.error(
            "Permission denied binding {0}:{1}: {2}. Use sudo, CAP_NET_BIND_SERVICE, "
            "iptables port redirect, or an unprivileged port (>=1024).".format(
                config.listen_host, config.listen_port, exc
            )
        )
        logger.close()
        return 1
    except OSError as exc:
        logger.error("Failed to bind {0}:{1}: {2}".format(config.listen_host, config.listen_port, exc))
        logger.close()
        return 1

    shutdown_started = threading.Event()

    def handle_signal(signum, _frame):
        if shutdown_started.is_set():
            return
        shutdown_started.set()
        logger.info("Received signal {0}, shutting down gracefully...".format(signum))
        t = threading.Thread(target=server.shutdown, daemon=True)
        t.start()

    signal.signal(signal.SIGTERM, handle_signal)
    signal.signal(signal.SIGINT, handle_signal)

    logger.info(
        "Python HTTP debug proxy listening on http://{0}:{1} (routes={2}, strict_host={3})".format(
            config.listen_host, config.listen_port, len(config.routes), config.strict_host_check
        )
    )
    for route in config.routes:
        rules_desc = ", ".join(
            "{0}->{1}".format(r.raw_prefix, r.local_base.origin) for r in route.local_rules
        )
        logger.info(
            "Route host={0} upstream={1} (Host={2}) local_rules=[{3}]".format(
                route.host, route.upstream_base.origin, route.upstream_host_header, rules_desc
            )
        )

    try:
        server.serve_forever()
    finally:
        server.server_close()
        server._executor.shutdown(wait=True)
        logger.info("Python HTTP debug proxy stopped.")
        logger.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
