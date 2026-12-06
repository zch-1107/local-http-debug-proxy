package com.debugproxy;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Strict route matching, URI target parsing, path traversal checks, and prefix rewriting.
 */
public final class RouteMatcher {

    private RouteMatcher() {
    }

    public static final class ParsedRequestTarget {
        private final String rawPath;
        private final String rawQuery;
        private final String authorityHost;

        public ParsedRequestTarget(String rawPath, String rawQuery, String authorityHost) {
            this.rawPath = rawPath;
            this.rawQuery = rawQuery;
            this.authorityHost = authorityHost;
        }

        public String getRawPath() {
            return rawPath;
        }

        public String getRawQuery() {
            return rawQuery;
        }

        public String getAuthorityHost() {
            return authorityHost;
        }
    }

    public static final class MatchResult {
        private final ProxyConfig.RouteConfig route;
        private final ProxyConfig.LocalRule localRule;
        private final String routeKind;
        private final ProxyConfig.ParsedBaseUrl targetBase;
        private final String finalTargetPath;
        private final String outgoingHost;
        private final String publicHost;

        public MatchResult(
                ProxyConfig.RouteConfig route,
                ProxyConfig.LocalRule localRule,
                String routeKind,
                ProxyConfig.ParsedBaseUrl targetBase,
                String finalTargetPath,
                String outgoingHost,
                String publicHost) {
            this.route = route;
            this.localRule = localRule;
            this.routeKind = routeKind;
            this.targetBase = targetBase;
            this.finalTargetPath = finalTargetPath;
            this.outgoingHost = outgoingHost;
            this.publicHost = publicHost;
        }

        public ProxyConfig.RouteConfig getRoute() {
            return route;
        }

        public ProxyConfig.LocalRule getLocalRule() {
            return localRule;
        }

        public String getRouteKind() {
            return routeKind;
        }

        public ProxyConfig.ParsedBaseUrl getTargetBase() {
            return targetBase;
        }

        public String getFinalTargetPath() {
            return finalTargetPath;
        }

        public String getOutgoingHost() {
            return outgoingHost;
        }

        public String getPublicHost() {
            return publicHost;
        }
    }

    public static String splitHostWithoutPort(String hostHeader) {
        if (hostHeader == null) {
            return "";
        }
        String h = hostHeader.trim().toLowerCase(Locale.ROOT);
        if (h.isEmpty()) {
            return "";
        }
        if (h.startsWith("[")) {
            int endIdx = h.indexOf(']');
            if (endIdx != -1) {
                return h.substring(0, endIdx + 1);
            }
            return h;
        }
        int colonIdx = h.indexOf(':');
        if (colonIdx >= 0) {
            return h.substring(0, colonIdx);
        }
        return h;
    }

    public static ProxyConfig.RouteConfig matchRoute(ProxyConfig config, String incomingHost)
            throws HeaderFilter.ProxyHttpException {
        if (incomingHost == null || incomingHost.trim().isEmpty()) {
            if (config.isStrictHostCheck()) {
                throw new HeaderFilter.ProxyHttpException(421, "Misdirected Request", "Missing Host header");
            }
            return config.getRoutes().get(0);
        }

        String normalizedFull = incomingHost.trim().toLowerCase(Locale.ROOT);
        for (ProxyConfig.RouteConfig route : config.getRoutes()) {
            if (route.getHost().equals(normalizedFull)) {
                return route;
            }
        }

        String hostOnly = splitHostWithoutPort(normalizedFull);
        for (ProxyConfig.RouteConfig route : config.getRoutes()) {
            if (route.getHost().indexOf(':') < 0 && route.getHost().equals(hostOnly)) {
                return route;
            }
        }

        if (config.isStrictHostCheck()) {
            throw new HeaderFilter.ProxyHttpException(
                    421,
                    "Misdirected Request",
                    "Unknown Host header: " + ProxyLogger.sanitizeLogValue(incomingHost));
        }
        return config.getRoutes().get(0);
    }

    public static ParsedRequestTarget parseRequestTarget(URI requestUri, String hostHeader)
            throws HeaderFilter.ProxyHttpException {
        String rawUriStr = requestUri.toString();
        if ("*".equals(rawUriStr)) {
            return new ParsedRequestTarget("*", null, null);
        }

        String scheme = requestUri.getScheme();
        String authorityHost = null;
        if (scheme != null) {
            if ("https".equalsIgnoreCase(scheme)) {
                throw new HeaderFilter.ProxyHttpException(
                        400, "Bad Request", "HTTPS absolute-form proxy requests are not supported");
            }
            if (!"http".equalsIgnoreCase(scheme)) {
                throw new HeaderFilter.ProxyHttpException(400, "Bad Request", "Unsupported URI scheme: " + scheme);
            }
            String rawAuthority = requestUri.getRawAuthority();
            if (rawAuthority == null || rawAuthority.isEmpty() || rawAuthority.indexOf('@') >= 0) {
                throw new HeaderFilter.ProxyHttpException(
                        400, "Bad Request", "Invalid authority in absolute-form request URI");
            }
            authorityHost = rawAuthority;
            if (hostHeader != null && !hostHeader.trim().isEmpty()) {
                String trimmedHost = hostHeader.trim();
                if (!rawAuthority.equalsIgnoreCase(trimmedHost)
                        && !splitHostWithoutPort(rawAuthority).equals(splitHostWithoutPort(trimmedHost))) {
                    throw new HeaderFilter.ProxyHttpException(
                            400, "Bad Request", "Host header does not match request URI authority");
                }
            }
        }

        String rawPath = requestUri.getRawPath();
        if (rawPath == null || rawPath.isEmpty()) {
            rawPath = "/";
        } else if (!rawPath.startsWith("/")) {
            throw new HeaderFilter.ProxyHttpException(400, "Bad Request", "Unsupported request-target form");
        }

        String rawQuery = requestUri.getRawQuery();

        // Reject path traversal segments (both raw and percent-decoded)
        String[] segments = rawPath.split("/", -1);
        for (String seg : segments) {
            if ("..".equals(seg) || "..".equals(percentDecodePathSegment(seg))) {
                throw new HeaderFilter.ProxyHttpException(
                        400, "Bad Request", "Path traversal segment '..' is not allowed");
            }
        }

        return new ParsedRequestTarget(rawPath, rawQuery, authorityHost);
    }

    private static String percentDecodePathSegment(String seg) {
        if (seg.indexOf('%') < 0) {
            return seg;
        }
        byte[] out = new byte[seg.length()];
        int pos = 0;
        for (int i = 0; i < seg.length(); i++) {
            char c = seg.charAt(i);
            if (c == '%' && i + 2 < seg.length()) {
                int hi = Character.digit(seg.charAt(i + 1), 16);
                int lo = Character.digit(seg.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out[pos++] = (byte) ((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            out[pos++] = (byte) c;
        }
        return new String(out, 0, pos, StandardCharsets.UTF_8);
    }

    public static ProxyConfig.LocalRule matchLocalRule(ProxyConfig.RouteConfig route, String rawPath) {
        if ("*".equals(rawPath)) {
            return null;
        }
        for (ProxyConfig.LocalRule rule : route.getLocalRules()) {
            String mp = rule.getMatchPrefix();
            if ("/".equals(mp) || rawPath.equals(mp) || rawPath.startsWith(mp + "/")) {
                return rule;
            }
        }
        return null;
    }

    public static String buildTargetPath(
            String rawPath,
            String rawQuery,
            ProxyConfig.ParsedBaseUrl targetBase,
            ProxyConfig.LocalRule localRule) {
        if ("*".equals(rawPath)) {
            return "/";
        }
        String effectivePath = rawPath;
        if (localRule != null && localRule.isStripPrefix()) {
            String mp = localRule.getMatchPrefix();
            if (!"/".equals(mp)) {
                String remainder = rawPath.substring(mp.length());
                effectivePath = remainder.isEmpty() ? "/" : remainder;
            }
            if (!effectivePath.startsWith("/")) {
                effectivePath = "/" + effectivePath;
            }
        }

        String combined;
        String basePath = targetBase.getBasePath();
        if (!basePath.isEmpty()) {
            if ("/".equals(effectivePath)) {
                combined = basePath + "/";
            } else {
                combined = basePath + effectivePath;
            }
        } else {
            combined = effectivePath;
        }

        if (rawQuery != null) {
            return combined + "?" + rawQuery;
        }
        return combined;
    }

    public static String computeOutgoingHost(
            ProxyConfig.RouteConfig route,
            ProxyConfig.LocalRule localRule,
            String incomingHost) {
        if (localRule == null) {
            return route.getUpstreamHostHeader();
        }
        String mode = localRule.getLocalHostHeaderMode();
        if ("target".equalsIgnoreCase(mode)) {
            return localRule.getLocalBase().getDefaultHostHeader();
        }
        if ("preserve".equalsIgnoreCase(mode)) {
            if (incomingHost != null && !incomingHost.isEmpty()) {
                return incomingHost;
            }
            return localRule.getLocalBase().getDefaultHostHeader();
        }
        return mode;
    }

    public static MatchResult resolve(ProxyConfig config, URI requestUri, String incomingHost)
            throws HeaderFilter.ProxyHttpException {
        ParsedRequestTarget target = parseRequestTarget(requestUri, incomingHost);
        String effectiveHost = (incomingHost != null && !incomingHost.isEmpty())
                ? incomingHost
                : target.getAuthorityHost();
        ProxyConfig.RouteConfig route = matchRoute(config, effectiveHost);
        ProxyConfig.LocalRule localRule = matchLocalRule(route, target.getRawPath());

        String routeKind;
        ProxyConfig.ParsedBaseUrl targetBase;
        if (localRule != null) {
            routeKind = "LOCAL";
            targetBase = localRule.getLocalBase();
        } else {
            routeKind = "UPSTREAM";
            targetBase = route.getUpstreamBase();
        }

        String finalTargetPath = buildTargetPath(
                target.getRawPath(), target.getRawQuery(), targetBase, localRule);
        String outgoingHost = computeOutgoingHost(route, localRule, effectiveHost);
        String publicHost = (effectiveHost != null && !effectiveHost.isEmpty())
                ? effectiveHost
                : route.getUpstreamHostHeader();

        return new MatchResult(
                route, localRule, routeKind, targetBase, finalTargetPath, outgoingHost, publicHost);
    }
}
