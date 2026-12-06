package com.debugproxy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * HTTP header filtering, framing validation, loop-header checks, Location and Set-Cookie rewrites.
 */
public final class HeaderFilter {

    public static final String LOOP_HEADER = "X-Debug-Proxy-Loop";

    public static final Set<String> HOP_BY_HOP_HEADERS = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList(
                    "connection",
                    "keep-alive",
                    "proxy-authenticate",
                    "proxy-authorization",
                    "te",
                    "trailers",
                    "transfer-encoding",
                    "upgrade",
                    "proxy-connection")));

    public static final Set<String> REQUEST_ONLY_STRIP_HEADERS = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList("host", "content-length", "expect")));

    public static final Set<String> RESPONSE_ONLY_STRIP_HEADERS = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList("content-length")));

    public static final Set<Integer> REDIRECT_STATUS_CODES = Collections.unmodifiableSet(new HashSet<Integer>(
            Arrays.asList(301, 302, 303, 307, 308)));

    public static final Set<Integer> BODYLESS_STATUS_CODES = Collections.unmodifiableSet(new HashSet<Integer>(
            Arrays.asList(204, 304)));

    public static final Set<String> SUPPORTED_METHODS = Collections.unmodifiableSet(new HashSet<String>(
            Arrays.asList("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS", "HEAD")));

    private static final Pattern DIGITS_PATTERN = Pattern.compile("^[0-9]+$");

    private HeaderFilter() {
    }

    public static final class HeaderEntry {
        private final String name;
        private final String value;

        public HeaderEntry(String name, String value) {
            this.name = name;
            this.value = value;
        }

        public String getName() {
            return name;
        }

        public String getValue() {
            return value;
        }
    }

    public enum BodyMode {
        NONE,
        FIXED,
        CHUNKED
    }

    public static final class FramingInfo {
        private final BodyMode mode;
        private final long contentLength;

        public FramingInfo(BodyMode mode, long contentLength) {
            this.mode = mode;
            this.contentLength = contentLength;
        }

        public BodyMode getMode() {
            return mode;
        }

        public long getContentLength() {
            return contentLength;
        }
    }

    public static class ProxyHttpException extends Exception {
        private static final long serialVersionUID = 1L;
        private final int statusCode;
        private final String reason;

        public ProxyHttpException(int statusCode, String reason, String message) {
            super(message);
            this.statusCode = statusCode;
            this.reason = reason;
        }

        public int getStatusCode() {
            return statusCode;
        }

        public String getReason() {
            return reason;
        }
    }

    public static final class PayloadTooLargeException extends ProxyHttpException {
        private static final long serialVersionUID = 1L;

        public PayloadTooLargeException(long maxBytes) {
            super(413, "Payload Too Large", "Request body exceeds max.body.bytes (" + maxBytes + " bytes)");
        }
    }

    public static final class ResponseTooLargeException extends ProxyHttpException {
        private static final long serialVersionUID = 1L;

        public ResponseTooLargeException(long maxBytes) {
            super(502, "Bad Gateway", "Upstream response body exceeds max.response.body.bytes (" + maxBytes + " bytes)");
        }
    }

    public static Set<String> extractConnectionTokens(List<HeaderEntry> headers) {
        Set<String> tokens = new HashSet<String>();
        for (HeaderEntry entry : headers) {
            if ("connection".equalsIgnoreCase(entry.getName()) && entry.getValue() != null) {
                for (String part : entry.getValue().split(",")) {
                    String tok = part.trim().toLowerCase(Locale.ROOT);
                    if (!tok.isEmpty()) {
                        tokens.add(tok);
                    }
                }
            }
        }
        return tokens;
    }

    public static FramingInfo validateRequestFraming(List<HeaderEntry> headers) throws ProxyHttpException {
        List<String> teValues = new ArrayList<String>();
        List<String> clValues = new ArrayList<String>();
        for (HeaderEntry entry : headers) {
            String low = entry.getName().toLowerCase(Locale.ROOT);
            if ("transfer-encoding".equals(low)) {
                teValues.add(entry.getValue());
            } else if ("content-length".equals(low)) {
                clValues.add(entry.getValue());
            }
        }

        if (!teValues.isEmpty() && !clValues.isEmpty()) {
            throw new ProxyHttpException(400, "Bad Request",
                    "Conflicting Transfer-Encoding and Content-Length headers");
        }

        if (!teValues.isEmpty()) {
            List<String> codings = new ArrayList<String>();
            int chunkedCount = 0;
            for (String rawVal : teValues) {
                if (rawVal == null) {
                    continue;
                }
                for (String item : rawVal.split(",")) {
                    String tok = item.trim().toLowerCase(Locale.ROOT);
                    if (!tok.isEmpty()) {
                        codings.add(tok);
                        if ("chunked".equals(tok)) {
                            chunkedCount++;
                        }
                    }
                }
            }
            if (codings.isEmpty() || !"chunked".equals(codings.get(codings.size() - 1)) || chunkedCount > 1) {
                throw new ProxyHttpException(400, "Bad Request", "Unsupported Transfer-Encoding value");
            }
            return new FramingInfo(BodyMode.CHUNKED, -1L);
        }

        if (!clValues.isEmpty()) {
            List<Long> parsed = new ArrayList<Long>();
            for (String rawVal : clValues) {
                if (rawVal == null) {
                    throw new ProxyHttpException(400, "Bad Request", "Invalid Content-Length header");
                }
                for (String item : rawVal.split(",")) {
                    String s = item.trim();
                    if (s.isEmpty() || !DIGITS_PATTERN.matcher(s).matches()) {
                        throw new ProxyHttpException(400, "Bad Request", "Invalid Content-Length header");
                    }
                    try {
                        parsed.add(Long.parseLong(s));
                    } catch (NumberFormatException e) {
                        throw new ProxyHttpException(400, "Bad Request", "Content-Length exceeds integer range");
                    }
                }
            }
            if (parsed.isEmpty()) {
                throw new ProxyHttpException(400, "Bad Request", "Empty Content-Length header");
            }
            long first = parsed.get(0).longValue();
            for (int i = 1; i < parsed.size(); i++) {
                if (parsed.get(i).longValue() != first) {
                    throw new ProxyHttpException(400, "Bad Request", "Conflicting duplicate Content-Length headers");
                }
            }
            return new FramingInfo(BodyMode.FIXED, first);
        }

        return new FramingInfo(BodyMode.NONE, 0L);
    }

    public static void checkWebSocketUpgrade(List<HeaderEntry> headers) throws ProxyHttpException {
        for (HeaderEntry entry : headers) {
            if ("upgrade".equalsIgnoreCase(entry.getName()) && entry.getValue() != null) {
                if (entry.getValue().toLowerCase(Locale.ROOT).contains("websocket")) {
                    throw new ProxyHttpException(
                            501,
                            "Not Implemented",
                            "WebSocket upgrades are not supported by this HTTP debug proxy");
                }
            }
        }
    }

    public static String checkAndBuildLoopHeader(List<HeaderEntry> headers, String instanceId, int maxHops)
            throws ProxyHttpException {
        List<String> hops = new ArrayList<String>();
        for (HeaderEntry entry : headers) {
            if (LOOP_HEADER.equalsIgnoreCase(entry.getName()) && entry.getValue() != null) {
                for (String part : entry.getValue().split(",")) {
                    String tok = part.trim();
                    if (!tok.isEmpty()) {
                        hops.add(tok);
                    }
                }
            }
        }
        if (hops.contains(instanceId) || hops.size() >= maxHops) {
            throw new ProxyHttpException(
                    508, "Loop Detected", "Proxy forwarding loop detected via X-Debug-Proxy-Loop");
        }
        hops.add(instanceId);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hops.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(hops.get(i));
        }
        return sb.toString();
    }

    public static boolean isDigits(String val) {
        return val != null && DIGITS_PATTERN.matcher(val.trim()).matches();
    }

    private static boolean originMatchesBase(String authority, ProxyConfig.ParsedBaseUrl baseUrl) {
        String authLow = authority.trim().toLowerCase(Locale.ROOT);
        String withPort = baseUrl.getNetloc().toLowerCase(Locale.ROOT);
        String defaultHdr = baseUrl.getDefaultHostHeader().toLowerCase(Locale.ROOT);
        return authLow.equals(withPort) || authLow.equals(defaultHdr);
    }

    public static String rewriteLocationValue(
            String location,
            String publicHost,
            ProxyConfig.RouteConfig route,
            ProxyConfig.LocalRule localRule) {
        if (location == null || location.isEmpty() || publicHost == null || publicHost.isEmpty()) {
            return location;
        }
        if (!location.regionMatches(true, 0, "http://", 0, 7)) {
            return location;
        }
        String rest = location.substring(7);
        int splitIdx = rest.length();
        for (char sep : new char[]{'/', '?', '#'}) {
            int idx = rest.indexOf(sep);
            if (idx >= 0 && idx < splitIdx) {
                splitIdx = idx;
            }
        }
        String authority = rest.substring(0, splitIdx);
        String tail = rest.substring(splitIdx);

        boolean matchesInternal = originMatchesBase(authority, route.getUpstreamBase());
        if (!matchesInternal && localRule != null) {
            matchesInternal = originMatchesBase(authority, localRule.getLocalBase());
        }
        if (!matchesInternal) {
            return location;
        }
        return "http://" + publicHost + (tail.isEmpty() ? "/" : tail);
    }

    public static String rewriteLocalSetCookieValue(String cookieVal) {
        if (cookieVal == null) {
            return null;
        }
        String[] parts = cookieVal.split(";", -1);
        if (parts.length <= 1) {
            return cookieVal;
        }
        StringBuilder sb = new StringBuilder(parts[0]);
        for (int i = 1; i < parts.length; i++) {
            String stripped = parts[i].trim();
            if (stripped.isEmpty()) {
                continue;
            }
            if (stripped.regionMatches(true, 0, "domain=", 0, 7)) {
                String dom = stripped.substring(7).trim();
                if (dom.length() >= 2 && dom.startsWith("\"") && dom.endsWith("\"")) {
                    dom = dom.substring(1, dom.length() - 1).trim();
                }
                while (dom.startsWith(".")) {
                    dom = dom.substring(1);
                }
                dom = dom.toLowerCase(Locale.ROOT);
                if ("127.0.0.1".equals(dom) || "localhost".equals(dom) || "::1".equals(dom)) {
                    continue;
                }
            }
            sb.append("; ").append(stripped);
        }
        return sb.toString();
    }
}
